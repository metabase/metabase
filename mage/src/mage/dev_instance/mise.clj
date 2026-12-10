(ns mage.dev-instance.mise
  "The mise component of a dev instance, off by default: writes the instance's environment into the `[env]`
  table of `mise.local.toml` in the worktree, as one block between two marker comments, so that mise gives the
  instance's variables to every shell there. The block holds a licence token while the instance has one."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [mage.dev-instance.process :as process]))

(def ^:private component-name "mise")

(def ^:private begin-marker
  (str "# >>> dev-instance: `./bin/mage dev-instance` wrote the lines from here to the `<<< dev-instance` line,"
       " and removes them."))

(def ^:private end-marker "# <<< dev-instance")

;; A line of the block in a file that the component created. Only such a file is deleted with its block.
(def ^:private created-marker
  "# dev-instance created this file, and deletes it when no other line is left in it.")

(defn- mise-file [settings]
  (str (fs/path (:root settings) "mise.local.toml")))

(defn- table-header
  [line]
  (second (re-matches #"\s*\[\[?\s*([^\[\]]+?)\s*\]\]?\s*(?:#.*)?" line)))

(defn- split-block
  [file lines]
  (let [[before from-begin] (split-with #(not= begin-marker %) lines)
        [block from-end]    (split-with #(not= end-marker %) from-begin)]
    (cond
      (empty? from-begin) {:others lines}
      (empty? from-end)   (throw (ex-info (str file " has the line that begins the dev-instance block and not the"
                                               " line \"" end-marker "\" that ends it. Remove what is left of the"
                                               " block by hand.")
                                          {:file file}))
      :else               {:block block :others (concat before (rest from-end))})))

(defn- literal
  "A mise template that yields `value`. mise reads each value of `[env]` as a template, in which `{{`, `{%`
  and `{#` begin a tag."
  [value]
  (str/replace value #"\{[{%#]" #(str "{{ '" % "' }}")))

(defn- toml-string [value]
  (str "\""
       (str/replace (literal value) #"[\\\"\p{Cntrl}]"
                    (fn [character]
                      (case character
                        "\\" "\\\\"
                        "\"" "\\\""
                        (format "\\u%04X" (int (first character))))))
       "\""))

(defn- key-of
  [line]
  (when-let [[_ bare quoted] (re-matches #"\s*(?:([A-Za-z0-9_-]+)|[\"']([^\"']*)[\"'])\s*=.*" line)]
    (or bare quoted)))

(defn- with-block
  [file lines env created?]
  (let [[before from-env] (split-with #(not= "env" (table-header %)) lines)
        env-lines         (take-while #(nil? (table-header %)) (rest from-env))
        top-level-lines   (take-while #(nil? (table-header %)) lines)
        taken             (sort (filter (set (keep key-of env-lines)) (keys env)))
        entries           (for [[variable value] (sort env)]
                            (str variable " = " (toml-string value)))
        begin             (cond-> [begin-marker] created? (conj created-marker))]
    (when (seq taken)
      (throw (ex-info (str file " already sets " (str/join ", " taken) " in [env], outside the block that"
                           " dev-instance writes, so dev-instance does not change "
                           (if (next taken) "those lines" "that line") ". An earlier dev-env task or autobot session"
                           " writes such lines. Remove " (if (next taken) "them" "it")
                           ", or run without the mise component.")
                      {:file file, :variables taken})))
    (when (and (empty? from-env)
               (or (some #(re-matches #"\s*env\s*[.=].*" %) top-level-lines)
                   (some #(some-> (table-header %) (str/starts-with? "env.")) lines)))
      (throw (ex-info (str file " sets env without an [env] table, which the mise component cannot add to."
                           " Move those settings into an [env] table, or run without the mise component.")
                      {:file file})))
    (cond
      (seq from-env)       (concat before [(first from-env)] begin entries [end-marker] (rest from-env))
      ;; The last line is empty when the file ends with a line break, and the block goes before that break.
      (= "" (last lines))  (concat (butlast lines) begin ["[env]"] entries [end-marker ""])
      :else                (concat lines begin ["[env]"] entries [end-marker]))))

(defn- read-lines
  [file]
  (str/split (slurp file) #"\n" -1))

(defn- write-lines!
  [file lines]
  (when-not (fs/exists? file)
    (spit file "")
    (fs/set-posix-file-permissions file "rw-------"))
  (spit file (str/join "\n" lines)))

(defn- start! [{:keys [settings]}]
  (let [file                   (mise-file settings)
        new?                   (not (fs/exists? file))
        {:keys [block others]} (split-block file (if new? [""] (read-lines file)))
        created?               (boolean (or new? (some #{created-marker} block)))]
    (write-lines! file (with-block file others (process/full-env settings) created?))
    {:file file}))

(defn- recorded?
  [{:keys [settings state]}]
  (boolean (or state (some #{component-name} (get-in settings [:options :with])))))

(defn- stop! [{:keys [settings] :as ctx}]
  (let [file (mise-file settings)]
    (when (fs/exists? file)
      ;; The saved files can be lost while the block still holds a licence token, so the block is looked for
      ;; without them. A file that cannot be read then is a file that the component did not write.
      (when-let [lines (try
                         (read-lines file)
                         (catch java.io.IOException e
                           (when (recorded? ctx)
                             (throw e))))]
        (let [{:keys [block others]} (split-block file lines)]
          (cond
            (nil? block)
            nil

            (and (some #{created-marker} block) (every? str/blank? others))
            (fs/delete file)

            :else
            (write-lines! file others)))))))

(def component
  "The mise component. `stop` and `down` remove its block whether or not the component is on and whether or
  not the instance's saved files exist."
  {:name       component-name
   :default?   false
   :start      start!
   :stop       stop!
   :status     (fn [{:keys [settings state]}]
                 (cond-> {:state (if state :running :stopped)}
                   state (assoc :file (mise-file settings))))
   :restart-on process/full-env})
