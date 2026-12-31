(ns metabase.core.suspend-test-process
  "The process [[metabase.core.suspend-test]] starts: Metabase, plus commands read from standard input.
   Metabase itself has no way to trigger a suspend, so this stands in for the launcher that has one."
  (:gen-class)
  (:require
   [clojure.edn :as edn]
   [metabase.core.bootstrap :as bootstrap]))

(set! *warn-on-reflection* true)

(def reply-prefix
  "What each line of standard output that is a reply, and not a log, starts with."
  "SUSPEND-TEST-REPLY ")

(defn- reply! [x]
  (.println System/out (str "\n" reply-prefix (pr-str x))))

(defn- run-command! [[command & args]]
  (apply (case command
           :suspend         (requiring-resolve 'metabase.core.core/suspend!)
           :resume          (requiring-resolve 'metabase.core.core/resume!)
           :start-scheduler (requiring-resolve 'metabase.task.core/init-scheduler!))
         args))

(defn -main
  "Start Metabase, reply `:ready`, then run each command read from standard input and reply `:ok` or its error."
  [& _]
  (bootstrap/-main)
  (reply! :ready)
  (doseq [line (line-seq (java.io.BufferedReader. *in*))]
    (reply! (try
              (let [command (edn/read-string line)]
                (if (= [:pid] command)
                  {:pid (.pid (java.lang.ProcessHandle/current))}
                  (do
                    (run-command! command)
                    :ok)))
              (catch Throwable e
                {:error (ex-message e), :cause (some-> (ex-cause e) ex-message)}))))
  ;; the test closes this process's input when it is done, or by exiting itself
  (System/exit 0))
