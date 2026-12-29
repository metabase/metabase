;; -*- mode: clojure -*-

;; You may want to set an alias for mage:
;; alias mage='cd ~/your/repo/metabase && ./bin/mage'

(ns mage
  (:require
   [babashka.tasks :as bt]
   [clojure.string :as str]
   [mage.color :as c]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(defn- invalid-task? []
  (let [task-name (first *command-line-args*)]
    (when-not (contains? (set (u/all-bb-tasks-list)) task-name)
      (println (c/red (str "Unknown task: " task-name)))
      true)))

(defn- print-help []
  ;; Loaded here because the banner library takes longer to load than most tasks take to run.
  ((requiring-resolve 'mage.help/print-help)))

(defn- summarize-exception [^Exception e]
  (cond-> {:exception-type (-> e class .getName)
           :ex-message (.getMessage e)}

    ;; Include ex-data if it's an ExceptionInfo
    (instance? clojure.lang.ExceptionInfo e)
    (assoc :data (ex-data e))

    ;; Recursively handle cause
    (.getCause e)
    (assoc :cause (summarize-exception (.getCause e)))))

(defn -main [& _]
  (cond
    ;; help
    (or
     (nil? *command-line-args*)
     (= *command-line-args* ["-h"])
     (= *command-line-args* ["--help"]))
    (print-help)

    ;; errors
    (invalid-task?)
    (do (print-help)
        (throw (ex-info "" {:babashka/exit 1})))

    :else
    ;; at this point, we always have a valid task, and we are running in bb, so
    ;; we can call the task directly with `bt/run`.
    (try
      ;; the task is the first command-line argument
      (let [[task & args] *command-line-args*]
        (binding [*command-line-args* args]
          (try (bt/run task)
               (catch Exception e
                 ;; To signal a problem in your mage task:
                 ;; - Exceptions get summarized unless you set MAGE_DEBUG in your environment
                 ;;   so they aren't so noisy
                 ;; - The ex-message will be printed
                 ;; - The ex-data will be printed
                 ;;   - the (optional) `:babashka/exit` ex-data key will be used to determine the exit code
                 ;;   - the (optional) `:mage/quiet` ex-data key will suppress all error output, 
                 ;;   - the (optional) `:mage/error` ex-data key will suppress printing the entire exception:
                 ;;                    use this when you know what the problem is and want to avoid noise
                 ;;
                 ;; Avoid using `System/exit` in your tasks, as it will hurt repl-ability of tasks:
                 ;; it will close your repl, prefer `mage.util/exit`
                 (let [message (ex-message e)
                       data (ex-data e)]
                   (when-not (:mage/quiet data)
                     (when (and e (not (:mage/error data)))
                       (println (c/yellow "\nException:\n")
                                (cond-> e
                                  (not (u/env "MAGE_DEBUG" (constantly nil)))
                                  summarize-exception)))
                     (when (and message (not (str/blank? message)))
                       (println (c/red (c/reverse-color "ex-message : ")) message))
                     (when data
                       (println (c/yellow (c/reverse-color "ex-data    : ")) (pr-str
                                                                              (dissoc data :mage/error))))
                     (when (:mage/error data)
                       (println (c/blue (c/reverse-color "mage/error : ")) (:mage/error data))))
                   #_{:clj-kondo/ignore [:discouraged-java-method]}
                   (System/exit (:babashka/exit data 1))))))))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
