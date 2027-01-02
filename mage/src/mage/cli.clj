(ns mage.cli
  (:require
   [clojure.string :as str]
   [clojure.tools.cli :as tools.cli]
   [mage.color :as c]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(defn- arguments-match?
  "Whether `arguments`, a sequence of strings, match `arg-schema`, for the schema types that need no Malli.
  False means \"don't know\": [[coerce-arguments]] asks Malli, which also words the error."
  [arg-schema arguments]
  (let [[schema-type & more] (when (vector? arg-schema) arg-schema)
        children             (if (map? (first more)) (rest more) more)
        ;; A property such as `:min` would constrain the value, so only the descriptive ones are safe to skip.
        descriptive?         (or (not (map? (first more)))
                                 (every? #{:name :desc :description :details} (keys (first more))))
        one-matches?         (fn [schema argument]
                               (let [[item-type & item-more] (when (vector? schema) schema)
                                     props                   (when (map? (first item-more)) (first item-more))]
                                 (and (every? #{:name :desc :description} (keys props))
                                      (case item-type
                                        :string true
                                        :enum   (contains? (set (if props (rest item-more) item-more)) argument)
                                        false))))]
    (and descriptive?
         (case schema-type
           :or         (boolean (some #(arguments-match? % arguments) children))
           :tuple      (and (= (count children) (count arguments))
                            (every? true? (map one-matches? children arguments)))
           :sequential (every? #(one-matches? (first children) %) arguments)
           false))))

(defn- check-print-help [{:keys [options usage-fn arg-schema] :as current-task}]
  (let [command-line-args *command-line-args*
        summary (:summary (tools.cli/parse-opts *command-line-args* options))
        usage-name (str "  " (:name current-task) (when-not (str/blank? summary) " [OPTIONS]"))]
    (when (or (get (set command-line-args) "-h")
              (get (set command-line-args) "--help"))
      (println "Task Name:" (:name current-task))
      (println (str "  "  (c/green (:doc current-task))))
      (println "\nUsages:")
      (if-not arg-schema
        (println usage-name)
        (let [{:keys [arg-usages argument-descriptions]} ((requiring-resolve 'mage.cli.arg-schema/usage) arg-schema)]
          (if (seq? arg-usages)
            (doseq [arg-usage arg-usages]
              (println (str usage-name " " arg-usage)))
            (println (str usage-name " " arg-usages)))
          (when (seq argument-descriptions)
            (println "\nArguments:")
            (doseq [[name desc] argument-descriptions]
              (println (str "  " name ": " desc))))))
      (when-not (str/blank? summary)
        (println "\nOptions:")
        (println summary))
      (when-let [examples (:examples current-task)]
        (println "\nExamples:")
        (doseq [[cmd effect] examples]
          (println "\n" cmd "\n -" (c/magenta effect))))
      (when usage-fn
        (println "\n"
                 ;; usage-fn comes as data from bb.edn; eval makes it callable
                 #_{:clj-kondo/ignore [:discouraged-var]}
                 ((eval usage-fn) current-task)))
      ;; u/exit's exit-exception would be swallowed by parse!'s catch-all; only a hard exit works here
      #_{:clj-kondo/ignore [:discouraged-java-method]}
      (System/exit 0))))

(defn- coerce-arguments [arg-schema current-task arguments]
  (if (or (nil? arg-schema)
          (arguments-match? arg-schema arguments))
    arguments
    ;; Malli takes about as long to load as the rest of mage, so it loads only for schemas that need it.
    (let [{:keys [value errors]} ((requiring-resolve 'mage.cli.arg-schema/coerce) arg-schema arguments)]
      (if-not errors
        value
        (do (doseq [{:keys [path form value]} errors]
              (println (c/red "Invalid Argument at " path
                              ". It should match: " form
                              " got: " (pr-str value))))
            (binding [*command-line-args* ["-h"]]
              (check-print-help current-task))
            #_{:clj-kondo/ignore [:discouraged-java-method]} ;; TODO: don't run all linters on these files
            (System/exit 0))))))

(defn- check-option-errors [option-errors *error-hit? summary]
  (when option-errors
    (doseq [error-or-warning option-errors]
      (if (str/starts-with? error-or-warning "Unknown option:")
        (println (c/yellow error-or-warning))
        (do (reset! *error-hit? true)
            (println (c/red error-or-warning)))))
    (when @*error-hit?
      (println "Usage:")
      (println summary)
      ;; u/exit's exit-exception would be swallowed by parse!'s catch-all; only a hard exit works here
      #_{:clj-kondo/ignore [:discouraged-java-method]}
      (System/exit 0))))

(defn parse!
  "Options are pulled from the current task map in bb.edn.

  Returns a map of options and args.

  TLDR:
  Option specifications are a sequence of vectors with the following format:

  [short-opt long-opt-with-required-description description
  :property value]

  See: https://clojure.github.io/tools.cli/index.html#clojure.tools.cli/parse-opts"
  [{:keys [options arg-schema] :as current-task}]
  (try
    (check-print-help current-task)
    (let [;; options are defined in bb.edn, as data,
          ;; so we need to eval them to get any functions to work
          options #_{:clj-kondo/ignore [:discouraged-var]} (eval options)
          *error-hit? (atom false)
          {:keys [summary]
           option-errors :errors
           :as parsed-opts} (tools.cli/parse-opts *command-line-args* options)
          _ (check-option-errors option-errors *error-hit? summary)
          parsed (update parsed-opts :arguments (partial coerce-arguments arg-schema current-task))]
      (u/debug (c/green "UNPARSED: ") *command-line-args*)
      (u/debug (c/green "PARSED:   ") parsed)
      parsed)
    (catch Exception e
      (println (c/red "Mage CLI parsing Error:") (.getMessage e))
      ;; parse failure must kill the bb process with code 1; u/exit's throw could be caught upstream
      #_{:clj-kondo/ignore [:discouraged-java-method]}
      (System/exit 1))))

(comment

  {:options {:force-check true},
   :arguments ["asd" "qwe"],
   :summary "  -c, --force-check  false  Check staged files",
   :errors ["Unknown option: \"-j\""]})
