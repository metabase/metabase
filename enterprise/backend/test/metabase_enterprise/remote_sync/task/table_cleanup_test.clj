(ns metabase-enterprise.remote-sync.task.table-cleanup-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.remote-sync.task.table-cleanup]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (metabase_enterprise.remote_sync.task.table_cleanup RemoteSyncTableCleanup)))

(set! *warn-on-reflection* true)

(defn- insert-task!
  "Insert a RemoteSyncTask started `days` days ago, synced to `version` when one is given, returning its id."
  [days version]
  (let [started-at (t/minus (t/offset-date-time) (t/days days))]
    (t2/insert-returning-pk! :model/RemoteSyncTask {:sync_task_type "import"
                                                    :version        version
                                                    :started_at     started-at
                                                    :ended_at       started-at})))

(deftest cleanup-job-sweeps-every-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-model-cleanup [:model/RemoteSyncTask]
      (let [tasks!      #(vector (insert-task! 60 nil) (insert-task! 50 "0000000000000000000000000000000000000001"))
            in-worktree #(mdb/with-worktree-scope (mdb/worktree-id->scope worktree-id) (%))
            [main-old main-synced]         (tasks!)
            [worktree-old worktree-synced] (in-worktree tasks!)]
        (task.tu/execute-job! (RemoteSyncTableCleanup.))
        (testing "old task of main app is deleted and its last synced one is kept"
          (is (not (t2/exists? :model/RemoteSyncTask :id main-old)))
          (is (t2/exists? :model/RemoteSyncTask :id main-synced)))
        (testing "old task of worktree is deleted and its last synced one is kept"
          (in-worktree #(is (not (t2/exists? :model/RemoteSyncTask :id worktree-old))))
          (in-worktree #(is (t2/exists? :model/RemoteSyncTask :id worktree-synced))))))))
