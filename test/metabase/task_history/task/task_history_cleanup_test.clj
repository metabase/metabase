(ns metabase.task-history.task.task-history-cleanup-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task-history.models.task-history-test :as tht]
   [metabase.task-history.task.task-history-cleanup :as cleanup-task]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (metabase.task_history.task.task_history_cleanup TaskHistoryCleanup)))

(set! *warn-on-reflection* true)

(deftest cleanup-test
  (let [task-1   (u/qualified-name ::task-1)
        task-2   (u/qualified-name ::task-2)
        task-3   (u/qualified-name ::task-3)
        t1-start (t/offset-date-time)       ; now
        t2-start (tht/add-second t1-start)  ; 1 second from now
        t3-start (tht/add-second t2-start)] ; 2 seconds from now
    (letfn [(do-with-tasks [{:keys [rows-to-keep]} thunk]
              (mt/with-temp [:model/TaskHistory t1 (assoc (tht/make-10-millis-task t1-start)
                                                          :task task-1)
                             :model/TaskHistory t2 (assoc (tht/make-10-millis-task t2-start)
                                                          :task task-2)
                             :model/TaskHistory t3 (assoc (tht/make-10-millis-task t3-start)
                                                          :task task-3)]
                (t2/delete! :model/TaskHistory :id [:not-in (map u/the-id [t1 t2 t3])])
                (with-redefs [cleanup-task/history-rows-to-keep rows-to-keep]
                  (#'cleanup-task/task-history-cleanup!))
                (thunk)))
            (task-history-tasks []
              (set (map :task (t2/select :model/TaskHistory))))]
      (testing "Basic run of the cleanup task when it needs to remove rows. Should also add a TaskHistory row once complete"
        (do-with-tasks
         {:rows-to-keep 3}
         (fn []
           (is (set/subset? #{task-2 task-3 "task-history-cleanup"}
                            (task-history-tasks))))))
      (testing "When the task runs and nothing is removed, it should still insert a new TaskHistory row"
        (do-with-tasks
         {:rows-to-keep 10}
         (fn []
           (is (set/subset? #{task-1 task-2 task-3 "task-history-cleanup"}
                            (task-history-tasks)))))))))

(deftest cleanup-sweeps-every-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (let [old-task (fn [] (assoc (tht/make-10-millis-task (t/minus (t/offset-date-time) (t/years 10))) :task (u/qualified-name ::old)))
          new-task (fn [] (assoc (tht/make-10-millis-task (t/plus (t/offset-date-time) (t/hours 1))) :task (u/qualified-name ::new)))
          in-worktree #(mdb/with-worktree-scope (mdb/worktree-id->scope worktree-id) (%))]
      (mt/with-temp [:model/TaskHistory {main-old :id} (old-task)
                     :model/TaskHistory {main-new :id} (new-task)]
        (let [[worktree-old worktree-new] (in-worktree #(vector (t2/insert-returning-pk! :model/TaskHistory (old-task))
                                                                (t2/insert-returning-pk! :model/TaskHistory (new-task))))]
          (with-redefs [cleanup-task/history-rows-to-keep 1]
            (task.tu/execute-job! (TaskHistoryCleanup.)))
          (testing "older rows of main app are deleted and newest is kept"
            (is (not (t2/exists? :model/TaskHistory :id main-old)))
            (is (t2/exists? :model/TaskHistory :id main-new)))
          (testing "older rows of worktree are deleted and newest is kept"
            (in-worktree #(is (not (t2/exists? :model/TaskHistory :id worktree-old))))
            (in-worktree #(is (t2/exists? :model/TaskHistory :id worktree-new)))))))))
