(ns metabase.change-log.task.truncate-change-log-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.change-log.task.truncate-change-log :as task.truncate-change-log]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2])
  (:import
   (metabase.change_log.task.truncate_change_log TruncateChangeLog)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest truncate-change-log-test
  (testing "the task deletes the entries older than 30 days, in as many batches as it takes"
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (let [row  (fn [days] (t2/insert-returning-pk! :model/ChangeLog {:table_name "test_table", :row_id days
                                                                       :action     "update"
                                                                       :created_at (t/minus (t/offset-date-time)
                                                                                            (t/days days))}))
            old  [(row 31) (row 31) (row 31)]
            kept (row 29)]
        (#'task.truncate-change-log/truncate-change-log! 2)
        (is (= [kept] (t2/select-fn-vec :id :model/ChangeLog :id [:in (conj old kept)])))))))

(deftest truncate-job-sweeps-every-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-model-cleanup [:model/ChangeLog]
      (let [old-row     (fn [] (t2/insert-returning-pk! :model/ChangeLog {:table_name "test_table" :row_id 1 :action "update"
                                                                          :created_at (t/minus (t/offset-date-time) (t/days 31))}))
            in-worktree #(mdb/with-worktree-scope (mdb/worktree-id->scope worktree-id) (%))
            main-id     (old-row)
            worktree-id (in-worktree old-row)]
        (task.tu/execute-job! (TruncateChangeLog.))
        (testing "old entry of main app is deleted"
          (is (not (t2/exists? :model/ChangeLog :id main-id))))
        (testing "old entry of worktree is deleted"
          (is (not (in-worktree #(t2/exists? :model/ChangeLog :id worktree-id)))))))))
