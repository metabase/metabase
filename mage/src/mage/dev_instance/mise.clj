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

(defn- mise-file [settings]
  (str (fs/path (:root settings) "mise.local.toml")))

(defn- table-header
  "The name of the table that `line` starts, or nil when `line` is not a table header."
  [line]
  (second (re-matches #"\s*\[\[?\s*([^\[\]]+?)\s*\]\]?\s*(?:#.*)?" line)))

(defn- without-block
  "`lines` without the block that this component wrote. Throws when the block has no end."
  [file lines]
  (let [[before from-begin] (split-with #(not= begin-marker %) lines)]
    (if (empty? from-begin)
      lines
      (let [[_block from-end] (split-with #(not= end-marker %) from-begin)]
        (when (empty? from-end)
          (throw (ex-info (str file " has the line that begins the dev-instance block and not the line \""
                               end-marker "\" that ends it. Remove what is left of the block by hand.")
                          {:file file})))
        (concat before (rest from-end))))))

(defn- toml-string [value]
  (str "\""
       (str/replace value #"[\\\"\p{Cntrl}]"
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
  [file lines env]
  (let [[before from-env] (split-with #(not= "env" (table-header %)) lines)
        env-lines         (take-while #(nil? (table-header %)) (rest from-env))
        top-level-lines   (take-while #(nil? (table-header %)) lines)
        taken             (sort (filter (set (keep key-of env-lines)) (keys env)))
        entries           (for [[variable value] (sort env)]
                            (str variable " = " (toml-string value)))]
    (when (seq taken)
      (throw (ex-info (str file " already sets " (str/join ", " taken) " in [env]. Remove "
                           (if (next taken) "those lines" "that line") ", or run without the mise component.")
                      {:file file, :variables taken})))
    (when (and (empty? from-env)
               (or (some #(re-matches #"\s*env\s*[.=].*" %) top-level-lines)
                   (some #(some-> (table-header %) (str/starts-with? "env.")) lines)))
      (throw (ex-info (str file " sets env without an [env] table, which the mise component cannot add to."
                           " Move those settings into an [env] table, or run without the mise component.")
                      {:file file})))
    (if (seq from-env)
      (concat before [(first from-env) begin-marker] entries [end-marker] (rest from-env))
      (concat lines [begin-marker "[env]"] entries [end-marker]))))

(defn- read-lines [file]
  (if (fs/exists? file)
    (str/split-lines (slurp file))
    []))

(defn- write-lines!
  "Makes `lines` the content of `file`. A new file is readable by its owner only. Deletes the file when
  `lines` has nothing but blank lines."
  [file lines]
  (if (every? str/blank? lines)
    (fs/delete-if-exists file)
    (do
      (when-not (fs/exists? file)
        (spit file "")
        (fs/set-posix-file-permissions file "rw-------"))
      (spit file (str (str/join "\n" lines) "\n")))))

(defn- start! [{:keys [settings]}]
  (let [file (mise-file settings)]
    (write-lines! file (with-block file (without-block file (read-lines file)) (process/full-env settings)))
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
        (let [cleaned (without-block file lines)]
          (when (not= lines cleaned)
            (write-lines! file cleaned)))))))

(def component
  "The mise component. `up --with mise` turns it on. Its start step writes the instance's environment, the
  `:env` and the `:secret-env` of the settings, as a block in the `[env]` table of `<root>/mise.local.toml`, and creates the file or
  the table when it is missing. It fails, and writes nothing, when the file already sets one of the variables
  in `[env]`. Its stop step removes the block, on `stop` as well as on `down`, and deletes the file when
  nothing else is left in it. It rewrites the block when the environment changes.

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
