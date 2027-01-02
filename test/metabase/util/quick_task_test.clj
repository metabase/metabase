(ns metabase.util.quick-task-test
  (:require
   [clojure.test :refer [deftest is]]
   [metabase.app-db.core :as mdb]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [toucan2.connection :as t2.conn]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent ExecutorService Executors)))

(set! *warn-on-reflection* true)

(defn- transaction-seen
  "What a task sees of the transaction of the thread that submitted it."
  []
  {:connection?     (some? t2.conn/*current-connectable*)
   :in-transaction? (mdb/in-transaction?)})

(deftest task-submitted-in-transaction-runs-outside-it-test
  (let [seen (promise)]
    (t2/with-transaction [_conn]
      (is (some? (quick-task/submit-task! #(deliver seen (transaction-seen)))))
      (is (= {:connection? false :in-transaction? false} (deref seen 60000 ::timeout))
          "the task runs on a connection of its own while the transaction is open"))))

(deftest task-submitted-outside-transaction-runs-at-once-test
  (let [fut (quick-task/submit-task! (fn [] :done))]
    (is (some? fut))
    @fut
    (is (.isDone ^java.util.concurrent.Future fut))))

(deftest run-with-timeout-returns-result-test
  (is (= :done (quick-task/run-with-timeout! (constantly :done)))))

(deftest run-with-timeout-swallows-exception-test
  (is (nil? (quick-task/run-with-timeout! #(throw (ex-info "broken" {}))))))

(deftest run-with-timeout-cancels-slow-task-test
  (let [started     (promise)
        interrupted (promise)]
    (is (nil? (quick-task/run-with-timeout! #(try
                                               (deliver started true)
                                               (Thread/sleep 60000)
                                               (catch InterruptedException _
                                                 (deliver interrupted true)))
                                            2000)))
    (is (true? (deref started 0 :not-started)))
    (is (true? (deref interrupted 5000 :not-interrupted)))))

(deftest task-runs-on-a-thread-named-after-the-executor-test
  (let [executor (Executors/newSingleThreadExecutor (u/thread-factory "quick-task-test-%d"))]
    (try
      (is (= "quick-task-test-1"
             @(quick-task/submit-task-on! executor #(.getName (Thread/currentThread)))))
      (finally
        (.shutdownNow ^ExecutorService executor)))))

(deftest submit-task-on-takes-a-timeout-test
  (let [executor    (Executors/newSingleThreadExecutor)
        interrupted (promise)]
    (try
      @(quick-task/submit-task-on! executor
                                   {:timeout-ms 100}
                                   #(try
                                      (Thread/sleep 60000)
                                      (catch InterruptedException _
                                        (deliver interrupted true))))
      (is (true? (deref interrupted 5000 :not-interrupted))
          "a task that outlasts the timeout it was submitted with is interrupted")
      (finally
        (.shutdownNow ^ExecutorService executor)))))

(deftest stopping-the-executor-stops-its-running-task-test
  (let [executor    (Executors/newSingleThreadExecutor)
        started     (promise)
        interrupted (promise)]
    (quick-task/submit-task-on! executor #(try
                                            (deliver started true)
                                            (Thread/sleep 60000)
                                            (catch InterruptedException _
                                              (deliver interrupted true))))
    (deref started 5000 :not-started)
    (.shutdownNow ^ExecutorService executor)
    (is (true? (deref interrupted 5000 :not-interrupted))
        "the task's own thread is interrupted with the executor's")))

(deftest await-idle-test
  (let [release (promise)
        ran     (atom [])]
    (quick-task/submit-task! (fn []
                               (deref release 60000 nil)
                               (quick-task/submit-task! #(swap! ran conj :submitted-by-a-task))
                               (swap! ran conj :first)))
    (quick-task/submit-task! #(swap! ran conj :second))
    (is (false? (quick-task/await-idle 20))
        "a task is still running")
    (deliver release true)
    (is (true? (quick-task/await-idle 60000)))
    (is (= [:first :second :submitted-by-a-task] @ran))))
