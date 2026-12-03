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

(defn- task-row
  "A RemoteSyncTask started `days` days ago, synced to `version` when one is given."
  [days version]
  (let [started-at (t/minus (t/offset-date-time) (t/days days))]
    {:sync_task_type "import"
     :version        version
     :started_at     started-at
     :ended_at       started-at}))

(deftest cleanup-job-sweeps-every-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (let [old-task    (task-row 60 nil)
          synced-task (task-row 50 "0000000000000000000000000000000000000001")]
      (mt/with-temp [:model/RemoteSyncTask {main-old :id}    old-task
                     :model/RemoteSyncTask {main-synced :id} synced-task]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/RemoteSyncTask {worktree-old :id}    old-task
                         :model/RemoteSyncTask {worktree-synced :id} synced-task]
            (task.tu/execute-job! (RemoteSyncTableCleanup.))
            (testing "old task of main app is deleted and its last synced one is kept"
              (mdb/with-default-worktree-scope
                (is (not (t2/exists? :model/RemoteSyncTask :id main-old)))
                (is (t2/exists? :model/RemoteSyncTask :id main-synced))))
            (testing "old task of worktree is deleted and its last synced one is kept"
              (is (not (t2/exists? :model/RemoteSyncTask :id worktree-old)))
              (is (t2/exists? :model/RemoteSyncTask :id worktree-synced)))))))))
