(ns metabase.cmd.env-var-dox
  "Code to generate docs for environment variables. You can generate
  docs by running: `clojure -M:ee:doc environment-variables-documentation`"
  (:require
   [clojure.java.classpath :as classpath]
   [clojure.string :as str]
   [clojure.tools.namespace.find :as ns.find]
   [clojure.tools.reader.edn :as edn]
   [metabase.cmd.common :as cmd.common]
   [metabase.cmd.markdown :as md]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.settings.core :as setting]))

(defn prep-settings
  "Used to return a map from the registered settings atom."
  [settings]
  (->> settings
       (into (sorted-map))
       seq
       (map (fn [[_ v]] v))))

(defn get-settings
  "Loads all (or a set of) of the Metabase namespaces, which loads all of the defsettings,
  which are registered in an atom in the settings namespace. Once settings are registered,
  this function derefs that atom and puts the settings into a sorted map for processing."
  ([]
   (doseq [ns-symb (ns.find/find-namespaces (classpath/system-classpath))
           :when (and
                  (str/includes? (name ns-symb) "metabase")
                  (not (str/includes? (name ns-symb) "test")))]
     ;; documentation generation deliberately loads every discovered Metabase namespace
     #_{:clj-kondo/ignore [:metabase/modules]}
     (require ns-symb))
   (prep-settings @setting/registered-settings))
  ;; Or supply a set of namespaces to load
  ;; Primarily used for testing
  ([ns-set]
   (doseq [ns-symb (ns.find/find-namespaces (classpath/system-classpath))
           :when (ns-set (name ns-symb))]
     ;; callers explicitly select the namespaces to document
     #_{:clj-kondo/ignore [:metabase/modules]}
     (require ns-symb))
   (prep-settings @setting/registered-settings)))

;;;; Formatting functions

(defn- format-type
  "Helper function to specify the format of an environment variable's type for its documentation."
  [env-var]
  (str "Type: " (name (:type env-var))))

(defn- handle-defaults-set-elsewhere
  "Handles defaults not set in the `defsetting.`"
  [env-var]
  (let [n (:name env-var)]
    (cond (= :aggregated-query-row-limit n) (assoc env-var :default (:max-results (qp.constraints/default-query-constraints)))
          (= :unaggregated-query-row-limit n) (assoc env-var :default (:max-results-bare-rows (qp.constraints/default-query-constraints)))
          :else env-var)))

(defn- format-default
  "Helper function to specify how to format the default value of an environment variable.
  for use in the environment variable docs."
  [env-var]
  (let [d (:default (handle-defaults-set-elsewhere env-var))]
    (str "Default: "
         (md/code
          (cond
            (false? d)   "false"
            (nil? d)     "null"
            (keyword? d) (name d)
            :else        d)))))

(defn- format-prefix
  "Formats an environment variable name with the 'MB_' prefix
   Example: MB_ENV_VAR_NAME or MB_OLD_SETTING [DEPRECATED]"
  [env-var]
  (let [base-name (setting/env-var-name (:name env-var))]
    (if (:deprecated env-var)
      (str base-name " [DEPRECATED]")
      base-name)))

(defn- format-description
  "Helper function to specify description format for environment variable docs."
  [env-var]
  ;; `some->` so a setting with a blank description drops out of its section rather than contributing a bare "."
  (some-> ((:description env-var))
          md/sentence
          ;; Drop brackets used to create source code links
          (str/replace #"\[\[|\]\]" "")))

(defn- format-deprecated
  "Tags a deprecated environment variable."
  [env-var]
  (when-let [deprecated (:deprecated env-var)]
    (md/blockquote (if (string? deprecated)
                     (str "DEPRECATED: " deprecated)
                     "DEPRECATED"))))

(def paid-message
  "Used to mark an env var that requires a paid plan."
  (md/blockquote (str "Only available on Metabase [Pro](https://www.metabase.com/product/pro) and "
                      "[Enterprise](https://www.metabase.com/product/enterprise) plans.")))

(defn- format-paid
  "Does the variable require a paid license?"
  [env-var]
  (when (:feature env-var)
    paid-message))

(defn config-file-name
  "The name of a setting in a configuration file and in a serialization export. Both use the real setting name, with
  a trailing `?` if it has one: the config file loader looks the setting up by exact name, and serialization exports
  `(name k)`. Only the environment variable uses the munged name, because a shell variable can't contain `?`."
  [env-var]
  (name (:name env-var)))

(defn- format-export
  "The name a serialization export gives the variable's setting, or nil when an export can't contain it."
  [env-var]
  (when (setting/exportable? env-var)
    (str (md/link "Exported as" "../installation-and-operation/serialization.md")
         ": " (md/code (config-file-name env-var)) ".")))

(defn- format-doc
  "Includes additional documentation for an environment variable, if it exists.

  Returns the doc string if present, or nil otherwise. Filters out non-string values
  (like false) which are used as sentinel values to indicate settings should not be documented."
  [env-var]
  (let [d (:doc env-var)]
    (when (string? d)
      d)))

(defn settable-in-config-file?
  "Can this setting be set via the `settings:` section of a configuration file?
   Settings with `:setter` `:none` are read-only: the config file calls the same `setting/set!` path as
   the Admin settings, so it will always reject them."
  [env-var]
  (not= :none (:setter env-var)))

(defn- format-config-name
  "Formats the configuration file name for an environment variable, or notes that the setting is
  read-only and can only be set with an environment variable."
  [env-var]
  (cond
    (not (settable-in-config-file? env-var))
    "Environment variable only: you can't set this in the Admin settings or in a [configuration file](./config-file.md)."

    ;; an internal setting has no config-file name to give, and nothing else to say either
    (not= (:visibility env-var) :internal)
    (str (md/link "Configuration file name" "./config-file.md") ": " (md/code (config-file-name env-var)))))

(defn- format-env-var-entry
  "Preps a doc entry for an environment variable as a Markdown section."
  [env-var]
  (md/paragraphs
   [(md/heading 3 (md/code (format-prefix env-var)))
    (format-paid env-var)
    (format-deprecated env-var)
    ;; metadata we should format as a list, like `- Default: 100`
    (md/bullets [(format-type env-var)
                 (format-default env-var)
                 (format-export env-var)
                 (format-config-name env-var)])
    (format-description env-var)
    (format-doc env-var)]))

;;;; Filter functions

(def env-vars-not-to-mess-with
  "Flamber advises that people avoid touching these environment variables."
  (set (edn/read-string (cmd.common/load-resource! "metabase/cmd/resources/env-vars-to-avoid.edn"))))

(defn- avoid?
  "Used to filter out environment variables with high foot-gun indices."
  [env-var]
  (or (false? (:doc env-var))
      ;; Ideally, we'd move off of this list completely,
      ;; but not all environment variables are defsettings.
      (contains? env-vars-not-to-mess-with (format-prefix env-var))))

(defn- setter-none?
  "Used to remove undocumented settings that lack a setter (`:setter :none`).
   For example, settings that are derived from other settings."
  [env-var]
  ;; If the `defsetting` has a `:doc` key with a string, we should document it.
  ;; Checking that the `:doc` value is truthy because `:doc false` is a valid value.
  (when-not (boolean (:doc env-var))
    (= :none (:setter env-var))))

(defn- only-local?
  "Used to filter out settings that are only local."
  [env-var]
  (or (= (:user-local env-var) :only)
      (= (:database-local env-var) :only)))

(defn remove-env-vars-we-should-not-document
  "Some settings we should not document. They're either local settings, derived
  from other settings, or are footguns to avoid."
  [settings]
  (->> settings
       (remove avoid?)
       (remove only-local?)
       (remove setter-none?)))

(defn format-env-var-docs
  "Preps relevant environment variable docs as a Markdown string. A setting that ignores its environment variable has
  none to document, but it is still settable in a config file, so that filter belongs here rather than in
  [[remove-env-vars-we-should-not-document]], which the config file template shares."
  [settings]
  (->> settings
       remove-env-vars-we-should-not-document
       (remove (comp false? :can-read-from-env?))
       (map format-env-var-entry)))

(defn- format-intro
  "Exists just so we can write the intro in Markdown."
  []
  (cmd.common/load-resource! "metabase/cmd/resources/env-var-intro.md"))

(defn- non-defsetting-env-vars
  "Retrieves environment variables not specified via `defsetting`."
  []
  (cmd.common/load-resource! "metabase/cmd/resources/other-env-vars.md"))

(defn prep-dox
  "Preps the environment variable docs for printing."
  []
  (md/document (concat [(format-intro)]
                       (format-env-var-docs (get-settings))
                       [(non-defsetting-env-vars)])))

(defn generate-dox!
  "Prints the generated environment variable docs to a file."
  []
  (println "Generating docs for environment variables...")
  (cmd.common/write-doc-file! "docs/configuring-metabase/environment-variables.md" (prep-dox))
  (println "Done."))
