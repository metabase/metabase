(ns metabase.run-tracking.task-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.run-tracking.task :as run-tracking.task]
   [metabase.task.test-util :as task.tu]
   [metabase.util :as u])
  (:import
   (java.util.concurrent Future)
   (metabase.run_tracking.task RunTrackingReaper)))

(set! *warn-on-reflection* true)

(deftest reaper-reaps-every-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (let [scopes  (atom #{})
            job-key (.getName RunTrackingReaper)
            reapers @#'run-tracking.task/reapers]
        (swap! reapers assoc job-key {:reap-fn (fn [] (swap! scopes conj (mdb/worktree-id)) []) :label "test run"})
        (try
          (task.tu/execute-job! (RunTrackingReaper.))
          (is (= #{mdb/default-worktree-id worktree-id} @scopes))
          (finally
            (swap! reapers dissoc job-key)))))))

(deftest heartbeat-beats-every-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (let [scopes    (atom #{})
            expected  #{mdb/default-worktree-id worktree-id}
            heartbeat ^Future (run-tracking.task/start-heartbeat! #(swap! scopes conj (mdb/worktree-id)) 60)]
        (try
          (is (= expected (u/poll {:thunk       #(deref scopes)
                                   :done?       #(= expected %)
                                   :timeout-ms  10000
                                   :interval-ms 10})))
          (finally
            (.cancel heartbeat true)))))))
