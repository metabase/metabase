(ns mage.dev-instance.user
  "A developer's own components and default options for every dev instance, read from a user directory.

  The directory holds `config.edn`, a map with two optional keys:

    :components  A vector of the component files to use, as paths relative to the directory.
    :options     A vector of command-line arguments, such as [\"--edition\" \"ee\"]. They are the defaults of the
                 options that `up` saves.

  A component file is a Babashka Clojure file. The value of its last form is a component map, as
  `mage.dev-instance.core/dev-instance!` describes it, or a vector of component maps. The file is loaded into the process that runs the task,
  so its `ns` form can require the task's namespaces, such as `mage.dev-instance.process`."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]))

(set! *warn-on-reflection* true)

(defn directory
  "The user directory: `metabase-dev` under `$XDG_CONFIG_HOME`, or under `~/.config` when that variable is unset,
  empty or not an absolute path. `env` is the environment, a map of variable name to value, and `home` the
  user's home directory."
  [env home]
  (let [config-home (get env "XDG_CONFIG_HOME")]
    (str (fs/path (if (and (not (str/blank? config-home)) (fs/absolute? config-home))
                    config-home
                    (fs/path home ".config"))
                  "metabase-dev"))))

(defn config-file
  "The path of `config.edn` in `user-dir`."
  [user-dir]
  (str (fs/path user-dir "config.edn")))

(defn- fail [message]
  (throw (ex-info message {})))

(defn- string-vector? [value]
  (and (vector? value) (every? string? value)))

(defn- read-config
  "The map in the `config.edn` of `user-dir`, or nil when there is no such file."
  [user-dir]
  (let [file (config-file user-dir)]
    (when (fs/regular-file? file)
      (let [config (try
                     (edn/read-string (slurp file))
                     (catch Exception e
                       (fail (str "Could not read " file ": " (ex-message e)))))]
        (when-not (map? config)
          (fail (str file " must hold one EDN map with the keys :components and :options.")))
        (when-let [unknown (seq (remove #{:components :options} (keys config)))]
          (fail (str file " has " (if (next unknown) "keys" "a key") " that dev-instance does not know: "
                     (str/join ", " (map pr-str unknown)) ". The keys are :components and :options.")))
        (doseq [[k example] {:components "[\"my-component.clj\"]" :options "[\"--edition\" \"ee\"]"}]
          (when-not (string-vector? (get config k []))
            (fail (str "The " k " of " file " must be a vector of strings, such as " example "."))))
        config))))

(def ^:private steps [:configure :start :stop :status :ready? :restart-on :logs])

(defn load-components
  "The component maps that the component file `file` yields, each with the file's path as the `:file` of its
  metadata. Throws one error that names the file when the file is missing, fails to load, or yields something
  other than a component map or a vector of component maps."
  [file]
  (when-not (fs/regular-file? file)
    (fail (str "The component file " file " does not exist.")))
  (let [value      (try
                     (load-file file)
                     (catch Exception e
                       (fail (str "Could not load the component file " file ": " (ex-message e)))))
        components (if (map? value) [value] value)
        problem    (cond
                     (not (and (vector? components) (seq components) (every? map? components)))
                     "its last form must be a component map, or a vector of component maps"

                     (not (every? #(and (string? (:name %)) (seq (:name %))) components))
                     "each component map needs a :name that is a string"

                     :else
                     (first (for [component components
                                  step      steps
                                  :when     (and (some? (get component step)) (not (ifn? (get component step))))]
                              (str "the " step " of " (pr-str (:name component)) " must be a function"))))]
    (when problem
      (fail (str "The component file " file " does not yield a component: " problem ".")))
    (mapv #(vary-meta % assoc :file file) components)))

(defn load-component-files
  "Loads each of the component files `files` with [[load-components]]. Returns a map with `:components`, the
  component maps of the files that loaded, in the order of `files`, and `:problems`, the message of the error
  of each file that did not."
  [files]
  (reduce (fn [loaded file]
            (try
              (update loaded :components into (load-components file))
              (catch clojure.lang.ExceptionInfo e
                (update loaded :problems conj (ex-message e)))))
          {:components [] :problems []}
          files))

(defn load-config
  "Reads `config.edn` in `user-dir` and loads the component files it lists. Returns a map with `:components`
  and `:problems`, as [[load-component-files]] returns them, and `:args`, the command-line arguments that are
  the user's default options. A malformed `config.edn` is one of the `:problems`, and then the other two are
  empty. All three are empty when `user-dir` is nil, or has no `config.edn`."
  [user-dir]
  (let [[config problem] (try
                           [(when user-dir (read-config user-dir)) nil]
                           (catch clojure.lang.ExceptionInfo e
                             [nil (ex-message e)]))
        loaded           (load-component-files (map #(str (fs/path user-dir %)) (:components config)))]
    (cond-> (assoc loaded :args (vec (:options config)))
      problem (update :problems #(into [problem] %)))))
