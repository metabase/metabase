(ns mage.dev-instance.mise
  "The mise component of a dev instance. It is off by default. When it is on, it writes the instance's
  environment into the `[env]` table of `mise.local.toml` in the worktree, so that mise gives the instance's
  variables to every shell there. A test run from such a shell uses the instance's ports and app database.

  The component writes its lines as one block between two marker comments, and changes no other line of the
  file. Stopping the component removes the block. The block has every variable of the instance's environment,
  the secret ones included, and no other variable. So the file holds a licence token while the instance has one."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [mage.dev-instance.process :as process]))

(set! *warn-on-reflection* true)

(def ^:private component-name "mise")

(def ^:private begin-marker
  "# >>> dev-instance: `./bin/mage dev-instance` wrote the lines from here to the `<<< dev-instance` line, and removes them.")

(def ^:private end-marker "# <<< dev-instance")

;; A line of the block in a file that the component created. Only such a file is deleted with its block.
(def ^:private created-marker
  "# dev-instance created this file, and deletes it when no other line is left in it.")

(defn- mise-file [settings]
  (str (fs/path (:root settings) "mise.local.toml")))

(defn- table-header
  "The name of the table that `line` starts, or nil when `line` is not a table header."
  [line]
  (second (re-matches #"\s*\[\[?\s*([^\[\]]+?)\s*\]\]?\s*(?:#.*)?" line)))

(defn- split-block
  "Splits `lines` into `:block`, the lines of the block that this component wrote, and `:others`, the lines
  without the block. `:block` is nil when `lines` have no block. Throws when the block has no end."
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
  "The key that `line` gives a value to, or nil when `line` is not of the form `key = value`."
  [line]
  (when-let [[_ bare quoted] (re-matches #"\s*(?:([A-Za-z0-9_-]+)|[\"']([^\"']*)[\"'])\s*=.*" line)]
    (or bare quoted)))

(defn- with-block
  "`lines`, which have no block, with a block that sets the variables of `env` in the `[env]` table. Throws
  when the file already sets one of the variables, or sets `env` in a form that a block cannot extend."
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
  "The lines of `file`, such that [[write-lines!]] given the same lines writes the same content."
  [file]
  (str/split (slurp file) #"\n" -1))

(defn- write-lines!
  "Makes `lines` the content of `file`. A new file is readable by its owner only."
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
  "Whether the saved files say that the component wrote to the file."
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
            (nil? block)                                                 nil
            (and (some #{created-marker} block) (every? str/blank? others)) (fs/delete file)
            :else                                                        (write-lines! file others)))))))

(def component
  "The mise component. `up --with mise` turns it on. Its start step writes the instance's environment, the
  `:env` and the `:secret-env` of the settings, as a block in the `[env]` table of `<root>/mise.local.toml`, and creates the file or
  the table when it is missing. It fails, and writes nothing, when the file already sets one of the variables
  in `[env]`. Its stop step removes the block, on `stop` as well as on `down`, and deletes a file that
  the component created when nothing else is left in it. It rewrites the block when the environment changes.

  `stop` and `down` look for the block in the file whether or not the component is on, and whether or not the
  instance's saved files exist. Nothing else reads the file while the component is off, and nothing writes
  to a file that has no block."
  {:name       component-name
   :default?   false
   :start      start!
   :stop       stop!
   :status     (fn [{:keys [settings state]}]
                 (cond-> {:state (if state :running :stopped)}
                   state (assoc :file (mise-file settings))))
   :restart-on process/full-env})
