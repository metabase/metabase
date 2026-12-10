(ns mage.dev-instance.test-util
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [mage.dev-instance.core :as dev-instance]))

(set! *warn-on-reflection* true)

(def bb
  (or (some-> (.orElse (.command (.info (java.lang.ProcessHandle/current))) nil) str)
      (some-> (fs/which "bb") str)
      "bb"))

(defn mage!
  [opts & args]
  (with-out-str
    (dev-instance/dev-instance! (-> (merge {:poll-ms 1} opts)
                                    (update :root str)
                                    (assoc :args (vec args))))))

(defn error-message
  [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn instance-dir [root]
  (fs/path root "local" "dev-instance"))

(defn saved
  [root file]
  (edn/read-string (slurp (str (fs/path (instance-dir root) file)))))

(defn wait-for
  [f]
  (let [deadline (+ (System/currentTimeMillis) 10000)]
    (loop []
      (let [result (f)]
        (if (or result (> (System/currentTimeMillis) deadline))
          result
          (do (Thread/sleep 50) (recur)))))))

(defn do-with-instance!
  [down! f]
  (fs/with-temp-dir [root {}]
    (try
      (f root)
      (finally
        (down! root)))))
