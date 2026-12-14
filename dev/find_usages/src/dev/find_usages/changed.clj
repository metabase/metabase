(ns dev.find-usages.changed
  "Names what a diff changes, for [[dev.find-usages]] to take."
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
  "The lines that the output of `git diff -U0` changes, as a map from a file to its `[first last]` ranges under `:old`
  and `:new`."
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
  "Whether the lines of a form that has a `:row` and an `:end-row` overlap one of `ranges`."
  [ranges {:keys [row end-row]}]
  (boolean (some (fn [[start end]] (and (<= (long start) (long (or end-row row))) (<= (long row) (long end)))) ranges)))

(defn- changing-form
  "The form that says what the item does with the name in it, or nil when it only uses what is there."
  [{:keys [kind by calls] :as item}]
  (case kind
    (:define :derive :handle :hook :method) (last calls)
    (:publish :write)                       by
    :other                                  item
    nil))

(defn- item-names
  "The names that a change to what the item does is a change of. A handler stands for the events that it handles, whose
  topics may be `derived` ones."
  [derived {:keys [kind kw] v :var}]
  (cond
    (= kind :handle) (filter #(str/starts-with? % ":event/") (index/closure derived kw))
    v                (when-not (index/publish? v) [v])
    (= kind :define) [kw]
    :else            (when (re-find #"^:(model|event)/" kw) [kw])))

(defn- names-in
  "The names that `ranges` of one analyzed file change."
  [{:keys [var-definitions var-usages keywords protocol-impls]} ranges]
  (let [items   (index/items #{} (concat var-usages keywords))
        derived (index/multimap (index/derivations items))]
    (concat (map index/var-name (filter #(touched? ranges %) var-definitions))
            (for [{:keys [protocol-ns method-name] :as implementation} protocol-impls
                  :when (touched? ranges implementation)]
              (str protocol-ns "/" method-name))
            (for [{:keys [reg kw] [call] :calls :as item} items
                  :when (and reg (str/ends-with? reg "/defsetting") (touched? ranges call))]
              (str (:ns item) "/" (subs kw 1)))
            (for [item      items
                  :let      [form (changing-form item)]
                  :when     (and form (touched? ranges form))
                  full-name (item-names derived item)]
              full-name))))

(defn- ours?
  "Whether the name is a keyword or a var of this repository."
  [full-name]
  (boolean (re-find #"^(:|metabase)" full-name)))

(defn- delete-tree! [^File root]
  (run! io/delete-file (reverse (file-seq root))))

(defn- write-sources!
  "Writes what `files` are at the commits `before` and `after` under `old` and `new` in `root`."
  [dir root files before after]
  (doseq [file          files
          [side commit] {"old" before, "new" after}
          :let          [text (git dir "show" (str commit ":" file))
                         copy (io/file root side file)]
          :when         text]
    (io/make-parents copy)
    (spit copy text)))

(defn- analysis-by-file
  "A function from a file to the analysis of what it has in `root`."
  [dir root]
  (let [found (update-vals (index/analysis root (io/file dir ".clj-kondo") ["."])
                           (fn [part] (group-by #(str/replace (:filename %) #"^\./" "") part)))]
    (fn [file]
      (update-vals found #(get % file)))))

(defn changed-names
  "The names that the diff from the commit `before` to the commit `after` changes, sorted: the vars, schemas and
  hydration keys that it adds, changes or removes, the multimethods and protocol methods that it implements, the models
  that it writes or hooks into, and the events that it publishes, handles or derives. Tests are left out."
  [{:keys [dir before after], :or {dir "."}}]
  (let [diff  (or (git dir "diff" "--no-renames" "--no-ext-diff" "-U0" before after "--")
                  (throw (ex-info (str "git cannot compare " before " with " after) {})))
        lines (into {} (filter (comp source? key)) (changed-lines diff))
        root  (.toFile (Files/createTempDirectory "changed-names" (make-array FileAttribute 0)))]
    (try
      (write-sources! dir root (keys lines) before after)
      (into (sorted-set)
            (comp cat (filter ours?))
            (for [side          [:old :new]
                  :let          [by-file (analysis-by-file dir (io/file root (name side)))]
                  [file ranges] lines]
              (names-in (by-file file) (side ranges))))
      (finally
        (delete-tree! root)))))

(defn print-names
  "Prints the [[changed-names]], one on each line."
  [options]
  (run! println (changed-names options))
  (flush))
