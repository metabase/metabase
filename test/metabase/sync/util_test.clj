(ns metabase.sync.util-test
  "Tests for the utility functions shared by all parts of sync, such as the duplicate ops guard."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.logger.core :as logger]
   [metabase.query-processor :as qp]
   [metabase.sync.core :as sync]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.fields :as sync-fields]
   [metabase.sync.task.sync-database :as task.sync-database]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.sync.util :as sync-util]
   [metabase.task-history.models.task-history :as task-history]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.test-util :as tracing.tu]
   [metabase.util.quick-task :as quick-task]
   [toucan2.core :as t2])
  (:import
   (org.apache.logging.log4j Level ThreadContext)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           Duplicate Sync Prevention                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

;; test that we prevent running simultaneous syncs on the same database

(defonce ^:private calls-to-describe-database (atom 0))

(driver/register! ::concurrent-sync-test, :abstract? true)

(defmethod driver/describe-database* ::concurrent-sync-test [& _]
  (swap! calls-to-describe-database inc)
  (Thread/sleep 1000)
  {:tables #{}})

(defmethod driver/describe-table ::concurrent-sync-test [& _] nil)

(defmethod driver/table-rows-seq ::concurrent-sync-test [& _] [])

(deftest concurrent-sync-test
  (testing "only one sync process be going on at a time"
    ;; describe-database gets called once during a single sync process, and the results are used for syncing tables
    ;; and syncing the _metabase_metadata table.
    (mt/with-temp [:model/Database db {:engine ::concurrent-sync-test}]
      (reset! calls-to-describe-database 0)
      ;; start a sync processes in the background. It should take 1000 ms to finish
      (let [f1 (future (sync/sync-database! (:id db)))
            f2 (do
                 ;; wait 200 ms to make sure everything is going
                 (Thread/sleep 200)
                 ;; Start another in the background. Nothing should happen here because the first is already running
                 (future (sync/sync-database! (:id db))))]
        ;; Start another in the foreground. Again, nothing should happen here because the original should still be
        ;; running
        (sync/sync-database! (:id db))
        ;; make sure both of the futures have finished
        (deref f1)
        (deref f2)
        (is (= 1 @calls-to-describe-database))))))

(defn- call-with-operation-info!
  "Call `f` with `log-sync-summary` and `store-sync-summary!` redef'd. For `log-sync-summary`, it intercepts the step
  metadata before the information is logged. For `store-sync-summary!` it will return the IDs for the newly created
  TaskHistory rows. This is useful to validate that the metadata and history is correct as the message might not be
  logged at all (depending on the logging level) or not stored."
  [f]
  (let [step-info-atom           (atom [])
        created-task-history-ids (atom [])
        orig-log-fn              (mt/original-fn #'sync-util/log-sync-summary)
        origin-update-th!        (mt/original-fn #'task-history/update-task-history!)]
    (mt/with-dynamic-fn-redefs [sync-util/log-sync-summary        (fn [operation database operation-metadata]
                                                                    (swap! step-info-atom conj operation-metadata)
                                                                    (orig-log-fn operation database operation-metadata))
                                task-history/update-task-history! (fn [th-id info]
                                                                    (swap! created-task-history-ids conj th-id)
                                                                    (origin-update-th! th-id info))]
      (f))
    {:operation-results @step-info-atom
     :task-history-ids  @created-task-history-ids}))

(defn sync-database!
  "Calls `sync-database!` and returns the the metadata for `step` as the result along with the `TaskHistory` for that
  `step`. This function is useful for validating that each step's metadata correctly reflects the changes that were
  made via a test scenario."
  [step db]
  (let [{:keys [operation-results task-history-ids]} (call-with-operation-info! #(sync/sync-database! (:id db)))]
    {:step-info    (-> (into {} (mapcat :steps operation-results))
                       (get step))
     :task-history (when (seq task-history-ids)
                     (t2/select-one :model/TaskHistory :id [:in task-history-ids]
                                    :task [:= step]))}))

(defn only-step-keys
  "This function removes the generic keys for the step metadata, returning only the step specific keypairs to make
  validating the results for the given step easier. The generic keys are the times of the step and the counters of
  the queries it ran, which any step can have, and the count of the tables the field sync searched for nested fields.
  Works on the `:task_details` of a step too."
  [step-info]
  (dissoc step-info
          :start-time :end-time :log-summary-fn
          :nested-field-tables
          :query-calls :query-call-ms :query-rows))

(defn- validate-times [{:keys [start-time end-time]}]
  (every? (partial instance? java.time.temporal.Temporal) [start-time end-time]))

(def ^:private default-task-history
  {:id true, :db_id true, :started_at true, :ended_at true :status :success})

(defn- fetch-task-history-row [task-name]
  (let [task-history (t2/select-one :model/TaskHistory :task task-name)]
    (assert (integer? (:duration task-history)))
    (tu/boolean-ids-and-timestamps (dissoc task-history :duration))))

(deftest task-history-test
  (let [process-name (mt/random-name)
        step-1-name  (mt/random-name)
        step-2-name  (mt/random-name)
        sync-steps   [(sync-util/create-sync-step step-1-name (fn [_] (Thread/sleep 10) {:total-tables 1}))
                      (sync-util/create-sync-step step-2-name (fn [_] (Thread/sleep 10)))]
        mock-db      {:lib/type :metadata/database, :name "test", :id 1, :engine :h2}
        [results]    (:operation-results
                      (call-with-operation-info! #(sync-util/run-sync-operation process-name mock-db sync-steps)))]
    (testing "valid operation metadata?"
      (is (true?
           (validate-times results))))
    (testing "valid step metadata?"
      (is (= [true true]
             (map (comp validate-times second) (:steps results)))))
    (testing "step names"
      (is (= [step-1-name step-2-name]
             (map first (:steps results)))))
    (testing "operation history"
      (is (=? (merge default-task-history {:task process-name, :task_details nil})
              (fetch-task-history-row process-name))))
    (testing "step 1 history"
      (is (=? (merge default-task-history {:task step-1-name, :task_details {:total-tables 1}})
              (fetch-task-history-row step-1-name))))
    (testing "step 2 history"
      (is (=? (merge default-task-history {:task step-2-name, :task_details nil})
              (fetch-task-history-row step-2-name))))))

(deftest query-call-stats-test
  (testing "a step records the warehouse queries it runs through the query processor"
    (let [process-name (mt/random-name)
          query-step   (mt/random-name)
          quiet-step   (mt/random-name)
          database     (driver.u/lib-database (mt/id))
          mp           (mt/metadata-provider)
          venues       (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          sync-steps   [(sync-util/create-sync-step query-step
                                                    (fn [_]
                                                      (qp/process-query (lib/limit venues 3))
                                                      (qp/process-query (lib/limit venues 2))
                                                      {:total-tables 1}))
                        (sync-util/create-sync-step quiet-step (fn [_] {:total-tables 2}))]
          results      (sync-util/run-sync-operation process-name database sync-steps)
          step-info    (into {} (:steps results))
          expected     {:total-tables 1, :query-calls 2, :query-rows 5, :query-call-ms nat-int?}]
      (testing "in the step result"
        (is (=? expected
                (get step-info query-step))))
      (testing "in task history"
        (is (=? {:task_details expected}
                (t2/select-one :model/TaskHistory :task query-step))))
      (testing "a step that runs no query gets no counters"
        (is (= {:total-tables 2}
               (only-step-keys (get step-info quiet-step))))))))

(deftest query-call-stats-prometheus-test
  (testing "the warehouse queries of a step are Prometheus metrics, by driver and step"
    (mt/with-prometheus-system! [_ system]
      (let [query-step (mt/random-name)
            mp         (mt/metadata-provider)
            venues     (lib/query mp (lib.metadata/table mp (mt/id :venues)))
            labels     {:driver "h2" :step query-step}]
        (sync-util/run-sync-operation (mt/random-name)
                                      (driver.u/lib-database (mt/id))
                                      [(sync-util/create-sync-step query-step
                                                                   (fn [_]
                                                                     (qp/process-query (lib/limit venues 3))
                                                                     (qp/process-query (lib/limit venues 2))
                                                                     {:total-tables 1}))])
        (testing "the histogram counts the queries, so there is no counter of its own for them"
          (is (=? {:count 2.0} (mt/metric-value system :metabase-sync/step-query-duration-ms labels)))
          (is (nil? (mt/metric-value system :metabase-sync/step-queries labels))))
        (is (= 5.0 (mt/metric-value system :metabase-sync/step-query-rows labels)))))))

(deftest call-stats-on-tracing-span-test
  (testing "the call counters of a step are attributes of its tracing span"
    (tracing.tu/with-span-exporter [exporter]
      (try
        (tracing/init-enabled-groups! "sync" "INFO")
        (let [query-step (mt/random-name)
              quiet-step (mt/random-name)
              mp         (mt/metadata-provider)
              venues     (lib/query mp (lib.metadata/table mp (mt/id :venues)))
              sync-steps [(sync-util/create-sync-step query-step
                                                      (fn [_]
                                                        (qp/process-query (lib/limit venues 3))
                                                        {:total-tables 1}))
                          (sync-util/create-sync-step quiet-step (fn [_] {:total-tables 2}))]
              _          (sync-util/run-sync-operation (mt/random-name) (driver.u/lib-database (mt/id)) sync-steps)
              span-attrs (into {} (map (juxt :name :attrs)) (tracing.tu/finished-spans exporter))]
          (testing "a step that made calls"
            (is (=? {"sync.query_calls"   1
                     "sync.query_rows"    3
                     "sync.query_call_ms" nat-int?}
                    (get span-attrs (str "sync.step." query-step)))))
          (testing "a step that made no call has no such attributes"
            (is (empty? (filter #(re-find #"^sync\.query" %)
                                (keys (get span-attrs (str "sync.step." quiet-step))))))))
        (finally
          (tracing/shutdown-groups!))))))

(deftest run-sync-operation-record-failed-task-history-test
  (let [process-name (mt/random-name)
        step-name-1  (mt/random-name)
        step-name-2  (mt/random-name)
        mock-db      {:lib/type :metadata/database, :name "test", :id 1, :engine :h2}
        sync-steps   [(sync-util/create-sync-step step-name-1
                                                  (fn [_]
                                                    (throw (ex-info "Sorry" {}))))
                      (sync-util/create-sync-step step-name-2
                                                  (fn [_]
                                                    (sync-util/with-error-handling "fail"
                                                      (throw (ex-info "Sorry" {})))))]]
    (call-with-operation-info! #(sync-util/run-sync-operation process-name mock-db sync-steps))
    (testing "operation history"
      (is (=? (merge default-task-history {:task process-name, :task_details nil})
              (fetch-task-history-row process-name))))
    (testing "step history should has status is failed"
      (is (=? (merge default-task-history
                     {:task step-name-1
                      :task_details {:exception (mt/malli=? :string)
                                     :stacktrace (mt/malli=? [:sequential :string])}
                      :status :failed})
              (fetch-task-history-row step-name-1)))
      (is (=? (merge default-task-history
                     {:task step-name-2
                      :task_details {:exception (mt/malli=? :string)
                                     :stacktrace (mt/malli=? [:sequential :string])}
                      :status :failed})
              (fetch-task-history-row step-name-2))))))

(defn- create-test-sync-summary [step-name log-summary-fn]
  (let [start (t/zoned-date-time)]
    {:start-time start
     :end-time   (t/plus start (t/seconds 5))
     :steps      [[step-name {:start-time     start
                              :end-time       (t/plus start (t/seconds 4))
                              :log-summary-fn log-summary-fn}]]}))

(deftest log-summary-message-test
  (let [operation (mt/random-name)
        db-name   (mt/random-name)
        step-name (mt/random-name)]
    (testing (str "Test that we can create the log summary message. This is a big string blob, so validate that it"
                  " contains the important parts and it doesn't throw an exception")
      (let [step-log-text (mt/random-name)
            results       (#'sync-util/make-log-sync-summary-str operation
                                                                 {:lib/type :metadata/database, :id 1, :name db-name}
                                                                 (create-test-sync-summary step-name
                                                                                           (constantly step-log-text)))]
        (testing "has-operation?"
          (is (true?
               (str/includes? results operation))))
        (testing "has-db-name?"
          (is (true?
               (str/includes? results db-name))))
        (testing "has-operation-duration?"
          (is (true?
               (str/includes? results "5.0 s"))))
        (testing "has-step-name?"
          (is (true?
               (str/includes? results step-name))))
        (testing "has-step-duration?"
          (is (true?
               (str/includes? results "4.0 s"))))
        (testing "has-log-summary-text?"
          (is (true?
               (str/includes? results step-log-text))))))
    (testing (str "The `log-summary-fn` part of step info is optional as not all steps have it. Validate that we"
                  " properly handle that case")
      (let [results (#'sync-util/make-log-sync-summary-str operation
                                                           {:lib/type :metadata/database, :id 1, :name db-name}
                                                           (create-test-sync-summary step-name nil))]
        (testing "has-operation?"
          (is (true?
               (str/includes? results operation))))
        (testing "has-db-name?"
          (is (true?
               (str/includes? results db-name))))
        (testing "has-operation-duration?"
          (is (true?
               (str/includes? results "5.0 s"))))
        (testing "has-step-name?"
          (is (true?
               (str/includes? results step-name))))
        (testing "has-step-duration?"
          (is (true?
               (str/includes? results "4.0 s"))))))))

(events/derive! ::sync-error-handling-begin ::sync-util/event)
(events/derive! ::sync-error-handling-end ::sync-util/event)

(deftest ^:parallel error-handling-test
  (testing "A ConnectException will cause sync to stop"
    (mt/dataset time-test-data
      (let [expected           (java.io.IOException.
                                "outer"
                                (java.net.ConnectException.
                                 "inner, this one triggers the failure"))
            actual             (sync-util/sync-operation ::sync-error-handling (driver.u/lib-database (mt/id)) "sync error handling test"
                                 (sync-util/run-sync-operation
                                  "sync"
                                  (driver.u/lib-database (mt/id))
                                  [(sync-util/create-sync-step "failure-step"
                                                               (fn [_]
                                                                 (throw expected)))
                                   (sync-util/create-sync-step "should-not-run"
                                                               (fn [_]
                                                                 {}))]))
            [step-name result] (first (:steps actual))]
        (is (= 1 (count (:steps actual))))
        (is (= "failure-step" step-name))
        (is (= {:throwable expected :log-summary-fn nil}
               (dissoc result :start-time :end-time)))))))

(deftest ^:parallel error-handling-test-2
  (doseq [ex [(java.io.IOException.
               "outer, does not trigger"
               (java.net.SocketException. "inner, this one does not trigger"))
              (java.lang.IllegalArgumentException. "standalone, does not trigger")
              (java.sql.SQLException.
               "outer, does not trigger"
               (java.sql.SQLException.
                "inner, does not trigger"
                (java.lang.IllegalArgumentException.
                 "third level, does not trigger")))]]
    (testing "Other errors will not cause sync to stop"
      (let [actual             (sync-util/sync-operation ::sync-error-handling (driver.u/lib-database (mt/id)) "sync error handling test"
                                 (sync-util/run-sync-operation
                                  "sync"
                                  (driver.u/lib-database (mt/id))
                                  [(sync-util/create-sync-step "failure-step"
                                                               (fn [_]
                                                                 (throw ex)))
                                   (sync-util/create-sync-step "should-continue"
                                                               (fn [_]
                                                                 {}))]))]
        ;; make sure we've ran two steps. the first one will have thrown an exception,
        ;; but it wasn't an exception that can cause an abort.
        (is (= 2 (count (:steps actual))))
        (let [[step-name result] (first (:steps actual))]
          (is (= "failure-step" step-name))
          (is (= {:throwable ex :log-summary-fn nil}
                 (dissoc result :start-time :end-time))))
        (let [[step-name result] (second (:steps actual))]
          (is (= "should-continue" step-name))
          (is (= {:log-summary-fn nil} (dissoc result :start-time :end-time))))))))

(deftest initial-sync-status-test
  (mt/dataset test-data
    (testing "If `initial-sync-status` on a DB is `incomplete`, it is marked as `complete` when sync-metadata has finished"
      (let [_  (t2/update! :model/Database :id (mt/id) {:initial_sync_status "incomplete"})
            db (t2/select-one :model/Database :id (mt/id))]
        (sync/sync-database! (:id db))
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id (:id db))))))
    (testing "If `initial-sync-status` on a DB is `complete`, it remains `complete` when sync is run again"
      (let [_  (t2/update! :model/Database :id (mt/id) {:initial_sync_status "complete"})
            db (t2/select-one :model/Database :id (mt/id))]
        (sync/sync-database! (:id db))
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id (:id db))))))
    (testing "If `initial-sync-status` on a table is `incomplete`, it is marked as `complete` after the sync-fks step
                       has finished"
      (let [table-id (t2/select-one-fn :id :model/Table :db_id (mt/id) :active true)
            _        (t2/update! :model/Table :id table-id {:initial_sync_status "incomplete"})
            _table   (t2/select-one :model/Table :id table-id)]
        (sync/sync-database! (mt/id))
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Table :id table-id)))))
    (testing "Database and table syncs are marked as complete even if the initial scan is :schema only"
      (let [_        (t2/update! :model/Database :id (mt/id) {:initial_sync_status "incomplete"})
            db       (t2/select-one :model/Database :id (mt/id))
            table-id (t2/select-one-fn :id :model/Table :db_id (mt/id) :active true)
            _        (t2/update! :model/Table :id table-id {:initial_sync_status "incomplete"})
            _table   (t2/select-one :model/Table :id table-id)]
        (sync/sync-database! (:id db) {:scan :schema})
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id (:id db))))
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Table :id table-id)))))
    (testing "If a non-recoverable error occurs during sync, `initial-sync-status` on the database is set to `aborted`"
      (let [_  (t2/update! :model/Database :id (mt/id) {:initial_sync_status "incomplete"})
            db (t2/select-one :model/Database :id (mt/id))]
        (mt/with-dynamic-fn-redefs [sync-metadata/make-sync-steps (fn [_]
                                                                    [(sync-util/create-sync-step
                                                                      "fake-step"
                                                                      (fn [_] (throw (java.net.ConnectException. "Connection refused"))))])]
          (sync/sync-database! (:id db))
          (is (= "aborted" (t2/select-one-fn :initial_sync_status :model/Database :id (:id db))))
          (testing "and the step's error message is recorded as the cause (GHY-3856)"
            (is (= "Connection refused" (t2/select-one-fn :initial_sync_error :model/Database :id (:id db))))))))
    (testing "If `initial-sync-status` is `aborted` for a database, it is set to `complete` the next time sync finishes
                       without error"
      (let [_  (t2/update! :model/Database :id (mt/id) {:initial_sync_status "complete"
                                                        :initial_sync_error  nil})
            db (t2/select-one :model/Database :id (mt/id))]
        (sync/sync-database! (:id db))
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id (:id db))))))))

(deftest sync-failure-aborts-initial-sync-test
  (mt/with-temp [:model/Database db {:initial_sync_status "incomplete"}]
    (with-redefs [driver/sync-in-context (fn [_driver _database _f]
                                           (throw (ex-info "Using DNS SRV requires a FQDN for host" {})))]
      (testing "a first sync that fails before its steps marks the database aborted with the error's message"
        (doseq [sync! [#(sync/sync-database! (:id db))
                       #(sync-metadata/sync-db-metadata! (:id db))]]
          (t2/update! :model/Database :id (:id db) {:initial_sync_status "incomplete", :initial_sync_error nil})
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"FQDN" (sync!)))
          (is (= {:initial_sync_status "aborted", :initial_sync_error "Using DNS SRV requires a FQDN for host"}
                 (t2/select-one [:model/Database :initial_sync_status :initial_sync_error] :id (:id db))))))
      (testing "a failed analysis leaves the initial sync status alone"
        (t2/update! :model/Database :id (:id db) {:initial_sync_status "incomplete", :initial_sync_error nil})
        (is (thrown? clojure.lang.ExceptionInfo (sync/analyze-db! (:id db))))
        (is (= "incomplete" (t2/select-one-fn :initial_sync_status :model/Database :id (:id db)))))
      (testing "a database whose first sync completed stays complete"
        (t2/update! :model/Database :id (:id db) {:initial_sync_status "complete", :initial_sync_error nil})
        (is (thrown? clojure.lang.ExceptionInfo (sync/sync-database! (:id db))))
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id (:id db))))))))

(deftest initial-sync-status-table-only-test
  ;; Test that if a database is already completed sync'ing, then the sync is started again, it should initially be marked as
  ;; incomplete, but then marked as complete after the sync is finished.
  (mt/dataset test-data
    (testing "If `initial-sync-status` on a DB is already `complete`"
      ;; Use tables that the warehouse has. Other tests can leave Table rows in this database that the warehouse does
      ;; not have, and sync does not make those rows active again.
      (let [active-table-id    (mt/id :venues)
            inactive-table-id  (mt/id :checkins)
            get-active-table   #(t2/select-one :model/Table :id active-table-id)
            get-inactive-table #(t2/select-one :model/Table :id inactive-table-id)]
        (mt/with-temp-vals-in-db :model/Table active-table-id {:initial_sync_status "complete" :active true}
          ;; `:deactivated_at` is listed so that it is restored too: making the table inactive sets it.
          (mt/with-temp-vals-in-db :model/Table inactive-table-id {:initial_sync_status "complete" :active false :deactivated_at nil}
            (mt/with-temp [:model/Table {stale-table-id :id} {:db_id (mt/id) :name (mt/random-name) :active false}]
              ;; Sync runs on this thread, so the `with-temp` transaction connection is never used from two threads.
              ;; The statuses are read when sync reaches the field step, after tables are synced and before the sync
              ;; finishes.
              (let [sync-fields!      (mt/original-fn #'sync-fields/sync-fields!)
                    db-id             (mt/id)
                    statuses-mid-sync (atom nil)]
                (mt/with-dynamic-fn-redefs [sync-fields/sync-fields! (fn [database]
                                                                       (when (= db-id (:id database))
                                                                         (reset! statuses-mid-sync
                                                                                 {:active   (:initial_sync_status (get-active-table))
                                                                                  :inactive (:initial_sync_status (get-inactive-table))}))
                                                                       (sync-fields! database))]
                  (sync/sync-database! (mt/id)))
                (testing "while sync is running"
                  (is (= {:active   "complete"   ; existing tables stay complete
                          :inactive "incomplete"} ; new or previously inactive tables are incomplete
                         @statuses-mid-sync)))
                (testing "initial_sync_status is complete after the sync is finished"
                  (is (= "complete" (:initial_sync_status (get-active-table))))
                  (is (= "complete" (:initial_sync_status (get-inactive-table)))))
                (testing "a Table row that the warehouse does not have stays inactive after the sync"
                  (is (=? {:active false} (t2/select-one :model/Table :id stale-table-id))))))))))))

(deftest sync-failure-increments-prometheus-counter-test
  (testing "When a sync operation fails, the :metabase-sync/failures counter is incremented"
    (mt/with-prometheus-system! [_ system]
      (mt/with-temp [:model/Database db {:engine :h2}]
        (let [initial (mt/metric-value system :metabase-sync/failures {:driver "h2"})]
          (sync-util/do-sync-operation
           :sync (driver.u/lib-database (:id db)) "test sync failure"
           (fn [] (throw (Exception. "sync boom"))))
          (is (< initial (mt/metric-value system :metabase-sync/failures {:driver "h2"}))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Tables that take part in sync                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- in-sync-tables? [table-id]
  (contains? (into #{} (map :id) (sync-util/reducible-sync-tables (driver.u/lib-database (mt/id)))) table-id))

(defn- set-data-layer-via-api! [table-id data-layer]
  (mt/user-http-request :crowberto :put 200 (format "table/%d" table-id) {:data_layer data-layer}))

(deftest reducible-sync-tables-follows-user-visibility-test
  (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [_task])]
    (testing "a visible table takes part in sync"
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "VENUES"}]
        (is (in-sync-tables? table-id))))
    (testing "a table sync recorded as hidden is left out"
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "VENUES" :data_layer :hidden}]
        (is (not (in-sync-tables? table-id)))))
    (testing "a table hidden through PUT /api/table/:id is left out"
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "VENUES"}]
        (set-data-layer-via-api! table-id "hidden")
        (is (not (in-sync-tables? table-id)))))
    (testing "a table hidden through the Data Studio data layer is left out"
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "VENUES"}]
        (mt/user-http-request :crowberto :post 200 "data-studio/table/edit" {:table_ids [table-id] :data_layer "hidden"})
        (is (not (in-sync-tables? table-id)))))
    (testing "a hidden table takes part in sync again once the user un-hides it"
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "VENUES"}]
        (set-data-layer-via-api! table-id "hidden")
        (set-data-layer-via-api! table-id "internal")
        (is (in-sync-tables? table-id))))
    (testing "a table that sync hid takes part in sync once the user sets its data_layer to internal"
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "VENUES" :data_layer :hidden}]
        (is (not (in-sync-tables? table-id)))
        (set-data-layer-via-api! table-id "internal")
        (is (= {:data_layer :internal :data_layer_set true}
               (t2/select-one [:model/TableUserSettings :data_layer :data_layer_set] :table_id table-id)))
        (is (in-sync-tables? table-id))))))

(events/derive! ::log-context-begin ::sync-util/event)
(events/derive! ::log-context-end ::sync-util/event)

(deftest ^:parallel sync-operation-log-context-test
  (testing "a sync operation puts its database in the log context, and takes it out after"
    (let [database (driver.u/lib-database (mt/id))]
      (is (= {"mb-db-id" (str (mt/id)), "mb-db-name" (:name database)}
             (sync-util/sync-operation ::log-context database "log context test"
               (select-keys (ThreadContext/getImmutableContext) ["mb-db-id" "mb-db-name"]))))
      (is (nil? (ThreadContext/get "mb-db-id"))))))

(deftest sync-error-log-context-test
  (mt/with-temp [:model/Database {db-id :id} {:name         "Toucans"
                                              :engine       :h2
                                              :details      (:details (mt/db))
                                              :is_full_sync true}]
    (doseq [[label sync!]      {"scheduled sync"    #(#'task.sync-databases/sync-and-analyze-database*! db-id)
                                "manual sync"       #(#'task.sync-database/sync-database! db-id)
                                "field values scan" #(sync/update-field-values! db-id)}
            [make-error level] [[#(java.net.ConnectException. ^String %) Level/WARN]
                                [#(Exception. ^String %) Level/ERROR]]]
      (testing (format "a %s whose driver cannot open its connection logs the error at %s with its database"
                       label level)
        (let [marker (str "sync-error-log-context-test " (random-uuid))]
          (with-redefs [driver/sync-in-context (fn [& _] (throw (make-error marker)))]
            (is (thrown-with-msg? Exception (re-pattern marker) (sync!))))
          (is (= [[level {"db-id" (str db-id), "db-name" "Toucans"}]]
                 (for [event (logger/messages)
                       :when (str/includes? (str (:msg event)) marker)]
                   [(:level event) (select-keys (:context event) ["db-id" "db-name"])]))))))))
