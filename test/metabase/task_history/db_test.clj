(ns metabase.task-history.db-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.task-history.db :as task-history.db]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline]))

(use-fixtures :once (fixtures/initialize :db))

(deftest run-writes-and-reads-over-partitions-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/TaskRun {r1 :id} {:run_type :sync, :entity_type :database, :entity_id db-id, :status :started}
                 :model/TaskRun {r2 :id} {:run_type :sync, :entity_type :database, :entity_id db-id, :status :started}
                 :model/TaskRun {r3 :id} {:run_type :sync, :entity_type :database, :entity_id db-id, :status :started}
                 :model/TaskHistory _ {:run_id r1, :status :started}
                 :model/TaskHistory _ {:run_id r2, :status :started}
                 :model/TaskHistory _ {:run_id r3, :status :started}
                 :model/TaskHistory _ {:run_id r3, :status :success}]
    (let [run-ids [r1 r2 r3]
          counts  (fn [] (set (map (juxt :run_id :task_count) (task-history.db/task-counts-for-runs run-ids))))]
      (is (= #{[r1 1] [r2 1] [r3 2]} (counts)))
      (is (= (counts) (mt/with-partition-size 2 (counts))))
      (is (= 3 (mt/with-partition-size 2 (task-history.db/mark-started-tasks-unknown! (set run-ids)))))
      (is (= [3] (mt/with-partition-size 2 (task-history.db/set-started-task-runs-terminal! run-ids {:status "abandoned"}))))
      (is (= #{:abandoned} (t2/select-fn-set :status :model/TaskRun :id [:in run-ids]))))))

(deftest database-sync-summaries-test
  (let [since #t "2026-12-01T00:00Z"]
    (mt/with-temp [:model/Database    {a :id} {}
                   :model/Database    {b :id} {}
                   :model/Database    {c :id} {}
                   :model/TaskHistory _ {:db_id a :task "sync" :status :success
                                         :started_at #t "2026-12-02T10:00Z" :ended_at #t "2026-12-02T10:05Z"}
                   :model/TaskHistory _ {:db_id a :task "sync" :status :success
                                         :started_at #t "2026-12-01T10:00Z" :ended_at #t "2026-12-01T10:05Z"}
                   :model/TaskHistory _ {:db_id a :task "sync" :status :failed
                                         :started_at #t "2026-12-03T10:00Z" :ended_at #t "2026-12-03T10:05Z"}
                   :model/TaskHistory _ {:db_id b :task "sync-fields" :status :failed
                                         :started_at #t "2026-12-02T08:00Z" :ended_at #t "2026-12-02T08:01Z"}
                   :model/TaskHistory _ {:db_id b :task "sync-fields" :status :failed
                                         :started_at #t "2026-11-01T08:00Z" :ended_at #t "2026-11-01T08:01Z"}]
      (let [summaries #(into {}
                             (map (juxt :db_id identity))
                             (task-history.db/database-sync-summaries [a b c] "sync" since))]
        (testing "the newest successful sync, and the failed rows since the time, also over partitions"
          (doseq [result [(summaries) (mt/with-partition-size 1 (summaries))]]
            (is (= 1 (long (get-in result [a :failed_count]))))
            (is (some? (get-in result [a :last_sync_ended_at])))
            (is (= 1 (long (get-in result [b :failed_count]))))
            (is (nil? (get-in result [b :last_sync_ended_at])))
            (is (not (contains? result c)))))
        (testing "the newest successful sync is the newest end, not a failed row"
          (is (= (t/instant #t "2026-12-02T10:05Z")
                 (t/instant (get-in (summaries) [a :last_sync_ended_at])))))))))

(deftest database-task-histories-test
  (let [t0 #t "2026-12-01T10:00:00Z"]
    (mt/with-temp [:model/Database    {db-id :id}    {}
                   :model/Database    {other-id :id} {}
                   :model/TaskHistory {old :id}      {:db_id db-id :task "sync" :started_at t0 :ended_at t0}
                   :model/TaskHistory {failed :id}   {:db_id db-id :task "sync-fields" :status :failed
                                                      :started_at #t "2026-12-01T11:00:00Z" :ended_at #t "2026-12-01T11:00:00Z"}
                   :model/TaskHistory {new :id}      {:db_id db-id :task "sync" :started_at #t "2026-12-01T12:00:00Z"
                                                      :ended_at #t "2026-12-01T12:00:00Z"}
                   :model/TaskHistory _              {:db_id other-id :task "sync" :status :failed}]
      (testing "only the rows of that database with those task names, newest first, up to the limit"
        (is (= [new failed old] (map :id (task-history.db/database-task-histories db-id #{"sync" "sync-fields"} 10))))
        (is (= [new] (map :id (task-history.db/database-task-histories db-id #{"sync" "sync-fields"} 1))))
        (is (= [new old] (map :id (task-history.db/database-task-histories db-id #{"sync"} 10))))))))

(deftest database-failed-task-histories-test
  (let [t0 #t "2026-12-01T00:00:00Z"]
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Database {other-id :id} {}]
      (mt/with-model-cleanup [:model/TaskHistory]
        (t2/insert! :model/TaskHistory
                    (concat
                     (for [hours (range 1 8)]
                       {:db_id db-id :task "persist-refresh" :status :failed
                        :started_at (t/plus t0 (t/hours (+ 10 hours))) :ended_at (t/plus t0 (t/hours (+ 10 hours)))})
                     [{:db_id db-id :task "sync-fields" :status :failed :started_at t0 :ended_at t0}
                      {:db_id      db-id
                       :task       "analyze"
                       :status     :failed
                       :started_at (t/minus t0 (t/days 1))
                       :ended_at   (t/minus t0 (t/days 1))}
                      {:db_id db-id :task "sync-fields" :status :success
                       :started_at (t/plus t0 (t/hours 1)) :ended_at (t/plus t0 (t/hours 1))}
                      {:db_id other-id :task "sync-fields" :status :failed :started_at t0 :ended_at t0}]))
        (let [rows (task-history.db/database-failed-task-histories db-id 5 t0)]
          (testing "only rows that started at the given time or later"
            (is (not-any? #(= "analyze" (:task %)) rows)))
          (testing "up to the limit for each task, so a task that fails often does not push the others out"
            (is (= {"persist-refresh" 5 "sync-fields" 1} (frequencies (map :task rows)))))
          (testing "only failed rows of that database, newest first"
            (is (every? #(= :failed (:status %)) rows))
            (is (= (sort-by :started_at #(compare %2 %1) rows) rows))
            (is (= "sync-fields" (:task (last rows))))))))))

(defn- compiled-task-history-sql
  "The SQL of each TaskHistory query compiled while `thunk` runs."
  [thunk]
  (let [sqls (atom [])]
    (methodical/add-aux-method-with-unique-key!
     #'t2.pipeline/compile :after :default
     (fn [_query-type model compiled]
       (when (= model :model/TaskHistory)
         (swap! sqls conj (first compiled)))
       compiled)
     ::capture-sql)
    (try
      (thunk)
      (finally
        (methodical/remove-aux-method-with-unique-key! #'t2.pipeline/compile :after :default ::capture-sql)))
    @sqls))

(deftest nth-newest-task-history-ended-at-test
  ;; ended in the future, so these are the newest rows whatever else the app DB holds
  (let [newest (t/truncate-to (t/plus (t/offset-date-time) (t/days 1)) :millis)
        ended  (fn [seconds-earlier] (t/minus newest (t/seconds seconds-earlier)))]
    (mt/with-temp [:model/TaskHistory _ {:task "a", :started_at (ended 3), :ended_at (ended 2)}
                   :model/TaskHistory _ {:task "b", :started_at (ended 2), :ended_at (ended 1)}
                   :model/TaskHistory _ {:task "c", :started_at (ended 1), :ended_at (ended 0)}]
      (testing "returns the ended_at `offset` rows back from the most recently ended"
        (is (= [(ended 0) (ended 1) (ended 2)]
               (map #(t/offset-date-time (task-history.db/nth-newest-task-history-ended-at %) "Z")
                    [0 1 2]))))
      (testing "selects only ended_at, not every column of each skipped row (#88458)"
        (let [sqls (compiled-task-history-sql #(task-history.db/nth-newest-task-history-ended-at 1))]
          (is (seq sqls))
          (doseq [sql sqls]
            (is (re-find #"(?i)^SELECT\s+\S*ended_at\S*\s+FROM\s" sql)
                sql)))))))
