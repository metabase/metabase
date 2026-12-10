(ns mage.dev-instance.test-util
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.ports :as ports]))

(set! *warn-on-reflection* true)

(def bb
  "The Babashka that runs the tests, for a test that runs a stand-in command with it."
  (or (some-> (.orElse (.command (.info (java.lang.ProcessHandle/current))) nil) str)
      (some-> (fs/which "bb") str)
      "bb"))

(defn mage!
  "Runs the `dev-instance` command with the command-line arguments `args`, and returns what it printed. `opts`
  holds the other keys of [[dev-instance/dev-instance!]]. Readiness is polled every millisecond unless `opts`
  has `:poll-ms`."
  [opts & args]
  (with-out-str
    (dev-instance/dev-instance! (-> (merge {:poll-ms 1} opts)
                                    (update :root str)
                                    (assoc :args (vec args))))))

(defn error-message
  "Calls `f`. Returns the message of the `ExceptionInfo` that `f` throws, or nil when it throws none."
  [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn instance-dir [root]
  (fs/path root "local" "dev-instance"))

(defn saved
  "The EDN value in the file named `file` of the instance directory of `root`."
  [root file]
  (edn/read-string (slurp (str (fs/path (instance-dir root) file)))))

(defn free-slots
  "The slots, in random order, in which the port of each of `kinds` is free on this machine. `kinds` are keys of
  [[ports/port-bases]]. Throws when there is no such slot."
  [kinds]
  (or (seq (filter (fn [slot]
                     (every? #(ports/free? (ports/port {:options {:slot slot}} %)) kinds))
                   (shuffle (range ports/slot-count))))
      (throw (ex-info (str "No slot has these ports free: " (pr-str kinds)) {}))))

(defn free-slot
  "One of the [[free-slots]] of `kinds`. Without `kinds`, a slot in which the backend's ports are free."
  ([] (free-slot [:jetty :nrepl]))
  ([kinds] (first (free-slots kinds))))

(defn wait-for
  "Calls `f` every 50 milliseconds until it returns a truthy value or 10 seconds have passed. Returns the last
  value."
  [f]
  (let [deadline (+ (System/currentTimeMillis) 10000)]
    (loop []
      (let [result (f)]
        (if (or result (> (System/currentTimeMillis) deadline))
          result
          (do (Thread/sleep 50) (recur)))))))

(defn do-with-instance!
  "Calls `(f root)` with a new worktree root, and then `(down! root)`, which takes the instance of that root
  down, also when `f` throws."
  [down! f]
  (fs/with-temp-dir [root {}]
    (try
      (f root)
      (finally
        (down! root)))))
