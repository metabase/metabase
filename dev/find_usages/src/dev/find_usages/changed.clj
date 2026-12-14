(ns dev.find-usages.changed
  "Five commands that name what a diff changes, one for each of the [[dev.find-usages]] commands to take:

  - [[vars!]], the vars that it adds, changes or removes, and the multimethods and protocol methods that it implements
  - [[models!]], the models that it reads, writes or hooks into
  - [[events!]], the events that it publishes, handles or derives
  - [[schemas!]], the registered schemas that it adds, changes or removes
  - [[hydrations!]], the hydration keys whose methods it adds, changes or removes

  Each takes two commits, the one before the change and the one after it, and prints a name on each line. Uncommitted
  changes are not seen, and tests are left out."
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [dev.find-usages.index :as index])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

;;;; Diff

(defn- git
  "What git prints for `args` in `dir`, or nil when it fails, as `git show` does for a file that the commit lacks."
  [dir & args]
  (let [{:keys [exit out]} (apply sh/sh "git" "-C" (str dir) args)]
    (when (zero? exit)
      out)))

(defn- source? [file]
  (boolean (re-find #"^(src|enterprise/backend/src|modules/drivers/[^/]+/src)/.*\.clj[cs]?$" file)))

(defn- changed-lines
  "The lines that the output of `git diff -U0` changes, as a map from a file to its `[first last]` ranges under `:old` and
  `:new`."
  [diff]
  (loop [[line & more] (str/split-lines diff), file nil, acc {}]
    (cond
      (nil? line)
      acc

      (str/starts-with? line "diff --git ")
      (recur more (second (re-find #" b/(.+)$" line)) acc)

      :else
      (if-let [[_ & numbers] (re-find #"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@" line)]
        (let [[old old-count new new-count] (map #(some-> % parse-long) numbers)
              range-of                      (fn [start length]
                                              (let [length (or length 1)]
                                                (when (pos? length) [start (+ start length -1)])))]
          (recur more file (-> acc
                               (update-in [file :old] concat (some-> (range-of old old-count) list))
                               (update-in [file :new] concat (some-> (range-of new new-count) list)))))
        (recur more file acc)))))

;;;; Names

(defn- touched?
  "Whether the line `from` to the line `to` overlap one of `ranges`."
  [ranges from to]
  (boolean (some (fn [[start end]] (and (<= (long start) (long to)) (<= (long from) (long end)))) ranges)))

(defn- item-touched? [ranges {:keys [start end]}]
  (touched? ranges (quot (long start) 1000000) (quot (long end) 1000000)))

(def ^:private linking-call
  "A call whose direct arguments are the names that it changes something of."
  #"/(def(ault-fields|method)|derive!?|doto|define-[\w\-]+|deftransforms)$")

(defn- handled-events
  "The events that the `methods`, the `publish-event!` ones among the `items` of one file, handle under their own topic
  or under one that the file derives for them."
  [items methods]
  (let [starts   (into #{} (map (comp :start first :calls)) methods)
        children (index/multimap (index/derivations items))]
    (loop [todo (keep #(when (starts (:start (first (:calls %)))) (:kw %)) items), seen #{}]
      (if-let [topics (seq (remove seen todo))]
        (recur (mapcat children topics) (into seen topics))
        (filter #(str/starts-with? % "event/") seen)))))

(defn- names-in
  "The names of each type that `ranges` of one analyzed file change."
  [{:keys [var-definitions var-usages keywords protocol-impls]} ranges]
  (let [items     (index/nest (map index/item (concat var-usages keywords)))
        call      (comp first :calls)
        touched   #(item-touched? ranges %)
        starting  (fn [prefix] #(some-> (:kw %) (str/starts-with? prefix)))
        metabase? #(str/starts-with? % "metabase")
        of-span   (fn [found] (touched? ranges (:row found) (or (:end-row found) (:row found))))
        ;; the methods in a changed top-level form, which can be around several, as a `doseq` is
        methods   (filter #(and (:var %)
                                (or (:method? %) (and (:first? %) (index/method-macros (:var (call %)))))
                                (touched (last (:calls %))))
                          items)
        hydrates  (index/hydration-method-starts items)]
    {:vars       (filter metabase?
                         (concat (for [definition var-definitions :when (of-span definition)]
                                   (str (:ns definition) "/" (:name definition)))
                                 (map :var (remove index/publish? methods))
                                 (for [{:keys [reg] :as item} items
                                       :when (and reg (str/ends-with? reg "/defsetting") (touched (call item)))]
                                   (str (:ns item) "/" (:kw item)))
                                 (for [impl protocol-impls :when (of-span impl)]
                                   (str (:protocol-ns impl) "/" (:method-name impl)))))
     :models     (for [item  (filter (starting "model/") items)
                       :when (or (touched item)
                                 (and (call item) (re-find linking-call (:var (call item))) (touched (call item))))]
                   (str ":" (:kw item)))
     :events     (concat (for [item  (filter (starting "event/") items)
                               :when (or (touched item)
                                         (and (call item) (index/publish? (call item)) (touched (call item))))]
                           (str ":" (:kw item)))
                         (map #(str ":" %) (handled-events items (filter index/publish? methods))))
     :schemas    (for [{:keys [reg] :as item} items
                       :when (and (index/schema-macros reg) (touched (call item)))]
                   (str ":" (:kw item)))
     :hydrations (for [item  items
                       :let  [hydration (index/hydration-key hydrates item)]
                       :when (and hydration
                                  (not (str/ends-with? (:var (call item)) "/hydrate"))
                                  (touched (call item)))]
                   (str/replace hydration "hydrate/" ":"))}))

(defn- delete-tree! [^File root]
  (run! io/delete-file (reverse (file-seq root))))

(defn changed-names
  "The names that the diff from the commit `before` to the commit `after` changes, as sorted `:vars`, `:models`, `:events`,
  `:schemas` and `:hydrations`."
  [{:keys [dir before after], :or {dir "."}}]
  (let [diff  (or (git dir "diff" "--no-renames" "--no-ext-diff" "-U0" before after "--")
                  (throw (ex-info (str "git cannot compare " before " with " after) {})))
        lines (into {} (filter (comp source? key)) (changed-lines diff))
        root  (.toFile (Files/createTempDirectory "changed-names" (make-array FileAttribute 0)))]
    (try
      (doseq [file          (keys lines)
              [side commit] {"old" before, "new" after}
              :let          [text (git dir "show" (str commit ":" file))
                             copy (io/file root side file)]
              :when         text]
        (io/make-parents copy)
        (spit copy text))
      (let [found (for [side ["old" "new"]
                        :let [analysis (index/analyze (io/file root side) (io/file dir ".clj-kondo") ["."])
                              by-file  (update-vals analysis (partial group-by #(str/replace (:filename %) #"^\./" "")))]
                        [file ranges] lines]
                    (names-in (update-vals by-file #(get % file)) (get ranges (keyword side))))]
        (into {}
              (for [type [:vars :models :events :schemas :hydrations]]
                [type (into (sorted-set) (mapcat type) found)])))
      (finally
        (delete-tree! root)))))

;;;; Commands

(defn- print-names! [type options]
  (run! println (type (changed-names options)))
  (flush)
  (shutdown-agents))

(defn vars!
  "Prints the vars that the diff from `:before` to `:after` changes."
  [options]
  (print-names! :vars options))

(defn models!
  "Prints the models that the diff from `:before` to `:after` touches."
  [options]
  (print-names! :models options))

(defn events!
  "Prints the events that the diff from `:before` to `:after` touches."
  [options]
  (print-names! :events options))

(defn schemas!
  "Prints the registered schemas that the diff from `:before` to `:after` changes."
  [options]
  (print-names! :schemas options))

(defn hydrations!
  "Prints the hydration keys that the diff from `:before` to `:after` changes."
  [options]
  (print-names! :hydrations options))
