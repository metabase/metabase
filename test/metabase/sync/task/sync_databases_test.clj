(ns metabase.sync.task.sync-databases-test
  "Tests for the logic behind scheduling the various sync operations of Databases. Most of the actual logic we're
  testing is part of [[metabase.warehouses.models.database]], so there's an argument to be made that these sorts of tests could
  just as easily belong to a `database-test` namespace."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.conversion :as qc]
   [java-time.api :as t]
   [metabase.audit-app.core :as audit]
   [metabase.driver.util :as driver.u]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.sync.schedules :as sync.schedules]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.sync.task.sync-databases-trigger :as sync-databases-trigger]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2])
  (:import
   (metabase.sync.task.sync_databases SyncAndAnalyzeDatabase UpdateFieldValues)
   (org.apache.logging.log4j ThreadContext)
   (org.quartz TriggerKey)))

(set! *warn-on-reflection* true)

(deftest ^:parallel annotations-test
  (testing "make sure our annotations are present"
    (is (.isAnnotationPresent SyncAndAnalyzeDatabase org.quartz.DisallowConcurrentExecution))
    (is (.isAnnotationPresent UpdateFieldValues org.quartz.DisallowConcurrentExecution))))

(defn- replace-trailing-id-with-<id> [s]
  (some-> s (str/replace #"\d+$" "<id>")))

(defn- replace-ids-with-<id> [current-tasks]
  (vec (for [task current-tasks]
         (-> task
             (update :description replace-trailing-id-with-<id>)
             (update :key replace-trailing-id-with-<id>)
             (update :triggers (fn [triggers]
                                 (vec (for [trigger triggers]
                                        (-> trigger
                                            (update    :key  replace-trailing-id-with-<id>)
                                            (update-in [:data "db-id"] replace-trailing-id-with-<id>))))))))))

(defn all-db-sync-triggers-name
  "Returns the name of trigger for DB.
  These are all the trigger names that a database SHOULD have."
  [db]
  (set (map #(.getName ^TriggerKey (#'sync-databases-trigger/trigger-key (t2/instance :model/Database db) %))
            @#'sync-databases-trigger/all-tasks)))

(defn query-all-db-sync-triggers-name
  "Find the all triggers for DB \"db\".
  These are all the trigger names that a database HAS in the scheduler."
  [db]
  (let [db (t2/instance :model/Database db)]
    (assert (some? (#'task/scheduler)) "makes sure the scheduler is initialized!")
    (->> (for [task-info @#'sync-databases-trigger/all-tasks]
           (keep #(when (= (.getName ^TriggerKey (#'sync-databases-trigger/trigger-key db task-info)) (:key %))
                    (:key %))
                 (:triggers (task/job-info (#'sync-databases-trigger/job-key task-info)))))
         flatten
         set)))

(defn- current-tasks-for-db [db-or-id]
  (replace-ids-with-<id>
   (for [job   (tu/scheduler-current-tasks)
         :when (#{"metabase.task.sync-and-analyze.job" "metabase.task.update-field-values.job"} (:key job))]
     (-> job
         (update :triggers (partial filter #(str/ends-with? (:key %) (str \. (u/the-id db-or-id)))))
         (dissoc :class)))))

(defmacro ^:private with-scheduler-setup! [& body]
  `(tu/with-temp-scheduler!
     (#'task.sync-databases/job-init)
     ~@body))

(def ^:private sync-job
  {:description "sync-and-analyze for all databases"
   :key         "metabase.task.sync-and-analyze.job"
   :data        {}
   :triggers    [{:key           "metabase.task.sync-and-analyze.trigger.<id>"
                  :cron-schedule "0 50 * * * ? *"
                  :data          {"db-id" "<id>"}}]})

(def ^:private fv-job
  {:description "update-field-values for all databases"
   :key         "metabase.task.update-field-values.job"
   :data        {}
   :triggers    [{:key           "metabase.task.update-field-values.trigger.<id>"
                  :cron-schedule "0 50 0 * * ? *"
                  :data          {"db-id" "<id>"}}]})

(defn- do-with-created-database!
  "Create a Database with `attributes` through [[database/create-databases!]], which schedules its sync triggers, call
  `f` with it, and delete it."
  [attributes f]
  (let [created (first (database/create-databases! [(merge {:name                        (mt/random-name)
                                                            :engine                      :h2
                                                            :details                     {}
                                                            :metadata_sync_schedule      "0 50 * * * ? *"
                                                            :cache_field_values_schedule "0 50 0 * * ? *"}
                                                           attributes)]))]
    (try
      (f created)
      (finally
        (database/delete-databases! [(:id created)])))))

(deftest new-db-jobs-scheduled-test
  (testing "Check that a newly created database automatically gets scheduled"
    (with-scheduler-setup!
      (do-with-created-database! {:details {:let-user-control-scheduling true}}
                                 (fn [database]
                                   (is (= [sync-job fv-job]
                                          (current-tasks-for-db database))))))))

(deftest custom-schedule-test
  (testing "Check that a custom schedule is respected when creating a new Database"
    (with-scheduler-setup!
      (do-with-created-database! {:details                     {:let-user-control-scheduling true}
                                  :metadata_sync_schedule      "0 30 4,16 * * ? *" ; 4:30 AM and PM daily
                                  :cache_field_values_schedule "0 15 10 ? * 6#3"} ; 10:15 on the 3rd Friday of the Month
                                 (fn [database]
                                   (is (= [(assoc-in sync-job [:triggers 0 :cron-schedule] "0 30 4,16 * * ? *")
                                           (assoc-in fv-job   [:triggers 0 :cron-schedule] "0 15 10 ? * 6#3")]
                                          (current-tasks-for-db database))))))))

(deftest unschedule-deleted-database-test
  (testing "Check that a deleted database gets unscheduled"
    (with-scheduler-setup!
      (do-with-created-database! {:details {:let-user-control-scheduling true}}
                                 (fn [database]
                                   (database/delete-databases! [(u/the-id database)])
                                   (is (= [(update sync-job :triggers empty)
                                           (update fv-job   :triggers empty)]
                                          (current-tasks-for-db database))))))))

(deftest schedule-change-test
  (testing "Check that changing the schedule column(s) for a DB properly updates the scheduled tasks"
    (with-scheduler-setup!
      (do-with-created-database! {:details {:let-user-control-scheduling true}}
                                 (fn [database]
                                   (database/update-databases! [{:id (u/the-id database) :metadata_sync_schedule      "0 15 10 ? * MON-FRI"    ; 10:15 AM every weekday
                                                                 :cache_field_values_schedule "0 11 11 11 11 ?"}])      ; Every November 11th at 11:11 AM
                                   (is (= [(assoc-in sync-job [:triggers 0 :cron-schedule] "0 15 10 ? * MON-FRI")
                                           (assoc-in fv-job   [:triggers 0 :cron-schedule] "0 11 11 11 11 ?")]
                                          (current-tasks-for-db database))))))))

(deftest schedule-changes-only-expected-test
  (testing "Check that changing one schedule doesn't affect the other"
    (with-scheduler-setup!
      (do-with-created-database! {:details {:let-user-control-scheduling true}}
                                 (fn [database]
                                   (database/update-databases! [{:id (u/the-id database) :cache_field_values_schedule "0 15 10 ? * MON-FRI"}])
                                   (is (= [sync-job
                                           (assoc-in fv-job [:triggers 0 :cron-schedule] "0 15 10 ? * MON-FRI")]
                                          (current-tasks-for-db database))))))))

(deftest schedule-changes-only-expected-test-2
  (with-scheduler-setup!
    (do-with-created-database! {:details {:let-user-control-scheduling true}}
                               (fn [database]
                                 (database/update-databases! [{:id (u/the-id database) :metadata_sync_schedule "0 15 10 ? * MON-FRI"}])
                                 (is (= [(assoc-in sync-job [:triggers 0 :cron-schedule] "0 15 10 ? * MON-FRI")
                                         fv-job]
                                        (current-tasks-for-db database)))))))

(deftest validate-schedules-test
  (testing "Check that you can't INSERT a DB with an invalid schedule"
    (doseq [k [:metadata_sync_schedule :cache_field_values_schedule]]
      (testing (format "Insert DB with invalid %s" k)
        (is (thrown?
             Exception
             (t2/insert! :model/Database {:engine :postgres, k "0 * ABCD"})))))))

(deftest validate-schedules-test-2
  (testing "Check that you can't INSERT a DB with an invalid schedule"
    (doseq [k [:metadata_sync_schedule :cache_field_values_schedule]]
      (testing (format "Insert DB with invalid %s" k)
        (is (thrown?
             Exception
             (t2/insert! :model/Database {:engine :postgres, k "0 * ABCD"})))))))

;; this is a deftype due to an issue with Clojure. The `org.quartz.JobExecutionContext` interface has a put method and
;; defrecord emits a put method and things get
;; funky. https://ask.clojure.org/index.php/9943/defrecord-can-emit-invalid-bytecode
;; https://www.quartz-scheduler.org/api/2.1.7/org/quartz/JobExecutionContext.html#put(java.lang.Object,%20java.lang.Object)
(deftype MockJobExecutionContext [job-data-map]
  org.quartz.JobExecutionContext
  (getMergedJobDataMap [_this] (org.quartz.JobDataMap. job-data-map))

  qc/JobDataMapConversion
  (from-job-data [this]
    (.getMergedJobDataMap this)))

(deftest scheduled-jobs-respect-disable-auto-sync-test
  (testing "When disable-auto-sync=true, scheduled job fns no-op even if a stale trigger fires"
    (mt/with-temp [:model/Database {db-id :id} {:is_full_sync true}]
      (testing "SyncAndAnalyzeDatabase: inner sync orchestrator is skipped when the flag is on"
        (let [calls (atom 0)]
          (mt/with-dynamic-fn-redefs [task.sync-databases/sync-and-analyze-database*! (fn [_] (swap! calls inc))]
            (testing "default (flag=false): job proceeds and calls the inner orchestrator"
              (reset! calls 0)
              (#'task.sync-databases/sync-and-analyze-database! (MockJobExecutionContext. {"db-id" db-id}))
              (is (= 1 @calls)))
            (testing "flag=true: job returns early; the inner orchestrator is not called"
              (reset! calls 0)
              (mt/with-temporary-setting-values [disable-auto-sync true]
                (#'task.sync-databases/sync-and-analyze-database! (MockJobExecutionContext. {"db-id" db-id})))
              (is (zero? @calls))))))
      (testing "UpdateFieldValues: no scan is marked due when the flag is on"
        (t2/update! :model/Database :id db-id {:metadata_sync_schedule "0 0 * * * ? *"})
        (let [due? #(some? (t2/select-one-fn :field_values_scan_due_at :model/Database :id db-id))]
          (testing "default (flag=false): the job marks the scan due"
            (#'task.sync-databases/update-field-values! (MockJobExecutionContext. {"db-id" db-id}))
            (is (due?)))
          (testing "flag=true: job returns early and marks nothing"
            (t2/update! :model/Database :id db-id {:field_values_scan_due_at nil})
            (mt/with-temporary-setting-values [disable-auto-sync true]
              (#'task.sync-databases/update-field-values! (MockJobExecutionContext. {"db-id" db-id})))
            (is (not (due?)))))))))

(def ^:private hourly "0 0 * * * ? *")

(defn- cron-at-hour-from-now
  "A daily cron schedule `hours` from now."
  [hours]
  (format "0 0 %d * * ? *" (.getHour (t/plus (t/local-date-time) (t/hours hours)))))

(deftest field-values-scan-waits-for-a-sync-that-comes-soon-test
  (testing "the scheduled scan waits for the next metadata sync when it comes within the hour, so they share one work window"
    (mt/with-temp [:model/Database {db-id :id} {:is_full_sync true :metadata_sync_schedule hourly}]
      (let [scans    (atom 0)
            started  (atom [])
            due      #(t2/select-one-fn :field_values_scan_due_at :model/Database :id db-id)
            ctx      (MockJobExecutionContext. {"db-id" db-id})]
        (mt/with-dynamic-fn-redefs [sync.field-values/update-field-values! (fn [_] (swap! scans inc))
                                    task/trigger-now!                      (fn [_job-key data] (swap! started conj data))
                                    driver.u/can-connect-with-details?     (constantly true)
                                    sync-metadata/sync-db-metadata!        (constantly {})
                                    analyze/analyze-db!                    (constantly {})]
          (testing "the scheduled job only marks the scan due"
            (#'task.sync-databases/update-field-values! ctx)
            (is (zero? @scans))
            (is (some? (due))))
          (testing "a second mark keeps the first time"
            (let [earlier (t/truncate-to (t/minus (t/offset-date-time) (t/hours 2)) :seconds)]
              (t2/update! :model/Database :id db-id {:field_values_scan_due_at earlier})
              (#'task.sync-databases/update-field-values! ctx)
              (is (= (t/instant earlier) (t/instant (due))))))
          (testing "the next sync starts the job for the scan, and does not scan itself"
            (#'task.sync-databases/sync-and-analyze-database! ctx)
            (is (zero? @scans))
            (is (= [{"db-id" db-id "scan-due" true}] @started)))
          (testing "the job the sync started scans and clears the mark"
            (#'task.sync-databases/update-field-values! (MockJobExecutionContext. (first @started)))
            (is (= 1 @scans))
            (is (nil? (due))))
          (testing "the sync after that starts no scan"
            (reset! started [])
            (#'task.sync-databases/sync-and-analyze-database! ctx)
            (is (= [] @started))))))))

(deftest field-values-scan-runs-at-its-time-when-no-sync-comes-soon-test
  (let [scans (atom 0)]
    (mt/with-dynamic-fn-redefs [sync.field-values/update-field-values! (fn [_] (swap! scans inc))]
      (testing "a Database whose metadata sync is hours away scans at its own time"
        (mt/with-temp [:model/Database {db-id :id} {:is_full_sync           true
                                                    :details                {:let-user-control-scheduling true}
                                                    :metadata_sync_schedule (cron-at-hour-from-now 5)}]
          (reset! scans 0)
          (#'task.sync-databases/update-field-values! (MockJobExecutionContext. {"db-id" db-id}))
          (is (= 1 @scans))
          (is (nil? (t2/select-one-fn :field_values_scan_due_at :model/Database :id db-id)))))
      (testing "the audit database, which has no metadata sync, scans at its own time"
        (mt/with-temp [:model/Database {db-id :id} {:is_full_sync true :metadata_sync_schedule hourly}]
          (reset! scans 0)
          (with-redefs [audit/audit-db-id db-id]
            (#'task.sync-databases/update-field-values! (MockJobExecutionContext. {"db-id" db-id})))
          (is (= 1 @scans))))
      (testing "a Database that does not scan its values marks nothing and scans nothing"
        (mt/with-temp [:model/Database {db-id :id} {:is_full_sync false :metadata_sync_schedule hourly}]
          (reset! scans 0)
          (#'task.sync-databases/update-field-values! (MockJobExecutionContext. {"db-id" db-id}))
          (is (zero? @scans))
          (is (nil? (t2/select-one-fn :field_values_scan_due_at :model/Database :id db-id))))))))

(deftest failed-scan-clears-its-mark-test
  (testing "a scan that throws still clears its mark, so it does not start again at each sync"
    (mt/with-temp [:model/Database {db-id :id} {:is_full_sync true
                                                :field_values_scan_due_at (t/offset-date-time)}]
      (mt/with-dynamic-fn-redefs [sync.field-values/update-field-values! (fn [_] (throw (ex-info "boom" {})))]
        (is (thrown-with-msg? Exception #"boom"
                              (#'task.sync-databases/update-field-values!
                               (MockJobExecutionContext. {"db-id" db-id "scan-due" true}))))
        (is (nil? (t2/select-one-fn :field_values_scan_due_at :model/Database :id db-id)))))))

(deftest sync-and-analyze-database!-skips-stub-databases-test
  (testing "sync-and-analyze-database! short-circuits for stub databases — inner orchestrator never runs"
    (mt/with-temp [:model/Database {db-id :id}      {:is_stub false}
                   :model/Database {stub-id :id}    {:is_stub true}]
      (let [calls (atom 0)]
        (mt/with-dynamic-fn-redefs [task.sync-databases/sync-and-analyze-database*! (fn [_] (swap! calls inc))]
          (testing "non-stub: inner orchestrator is called"
            (reset! calls 0)
            (#'task.sync-databases/sync-and-analyze-database! (MockJobExecutionContext. {"db-id" db-id}))
            (is (= 1 @calls)))
          (testing "stub: inner orchestrator is not called"
            (reset! calls 0)
            (#'task.sync-databases/sync-and-analyze-database! (MockJobExecutionContext. {"db-id" stub-id}))
            (is (zero? @calls))))))))

(deftest check-and-schedule-tasks-for-db!-skips-stub-databases-test
  (testing "check-and-schedule-tasks-for-db! schedules no triggers for stub databases"
    (mt/with-temp [:model/Database non-stub {:is_stub false}
                   :model/Database stub     {:is_stub true}]
      (let [calls (atom 0)]
        (mt/with-dynamic-fn-redefs [sync-databases-trigger/update-db-trigger-if-needed! (fn [_ _] (swap! calls inc))]
          (testing "non-stub: triggers are considered for scheduling"
            (reset! calls 0)
            (sync-databases-trigger/check-and-schedule-tasks-for-db! non-stub)
            (is (pos? @calls)))
          (testing "stub: no scheduling calls are made"
            (reset! calls 0)
            (sync-databases-trigger/check-and-schedule-tasks-for-db! stub)
            (is (zero? @calls))))))))

(deftest check-orphaned-jobs-removed-test
  (testing "jobs for orphaned databases are removed during sync run"
    (with-scheduler-setup!
      (doseq [sync-fn [#'task.sync-databases/update-field-values! #'task.sync-databases/sync-and-analyze-database!]]
        (testing (str sync-fn)
          (do-with-created-database! {:details {:let-user-control-scheduling true}}
                                     (fn [database]
                                       (let [db-id (:id database)]
                                         (is (= [sync-job fv-job]
                                                (current-tasks-for-db database)))
                                         (t2/delete! :model/Database :id db-id)
                                         (let [ctx (MockJobExecutionContext. {"db-id" db-id})]
                                           (sync-fn ctx))
                                         (is (= [(update sync-job :triggers empty)
                                                 (update fv-job :triggers empty)]
                                                (current-tasks-for-db database))))))))))
;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                    CHECKING THAT SYNC TASKS RUN CORRECT FNS                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

  #_(defn- check-if-sync-processes-ran-for-db {:style/indent 0} [waits db-info]
      (let [sync-db-metadata-ran?    (promise)
            analyze-db-ran?          (promise)
            update-field-values-ran? (promise)]
        (with-redefs [metabase.sync.sync-metadata/sync-db-metadata!   (fn [& _] (deliver sync-db-metadata-ran? true))
                      metabase.sync.analyze/analyze-db!               (fn [& _] (deliver analyze-db-ran? true))
                      metabase.sync.field-values/update-field-values! (fn [& _] (deliver update-field-values-ran? true))]
          (with-scheduler-setup
            (mt/with-temp [Database database db-info]
              ;; deref the promises in parallel so they all get sufficient time to run.
              (into {} (pmap (fn [[k promis]]
                               (let [wait-time-ms (or (get waits k)
                                                      (throw (ex-info (str "Don't know how long to wait for " k) {})))]
                                 [k (deref promis wait-time-ms false)]))
                             {:ran-sync?                sync-db-metadata-ran?
                              :ran-analyze?             analyze-db-ran?
                              :ran-update-field-values? update-field-values-ran?})))))))
  #_(defn- cron-schedule-for-next-year []
      (format "0 15 10 * * ? %d" (inc (u.date/extract {:start-of-week :sunday} (t/zoned-date-time) :year))))
  ;; this test fails all the time -- disabled for now until I figure out how to fix it - Cam
  #_(deftest check-sync-tasks-run-test
      (testing "Make sure that a database that *is* marked full sync *will* get analyzed"
        (is (=  {:ran-sync? true, :ran-analyze? true, :ran-update-field-values? false}
                (check-if-sync-processes-ran-for-db
                 {:ran-sync? 3000, :ran-analyze? 3000, :ran-update-field-values? 500}
                 {:engine                      :postgres
                  :metadata_sync_schedule      "* * * * * ? *"
                  :cache_field_values_schedule (cron-schedule-for-next-year)}))))
      (testing "Make sure that a database that *isn't* marked full sync won't get analyzed"
        (is (= {:ran-sync? true, :ran-analyze? false, :ran-update-field-values? false}
               (check-if-sync-processes-ran-for-db
                {:ran-sync? 3000, :ran-analyze? 500, :ran-update-field-values? 500}
                {:engine                      :postgres
                 :is_full_sync                false
                 :metadata_sync_schedule      "* * * * * ? *"
                 :cache_field_values_schedule (cron-schedule-for-next-year)}))))
      (testing "Make sure the update field values task calls `update-field-values!`"
        (is (= {:ran-sync? false, :ran-analyze? false, :ran-update-field-values? true}
               (check-if-sync-processes-ran-for-db
                {:ran-sync? 500, :ran-analyze? 500, :ran-update-field-values? 3000}
                {:engine                      :postgres
                 :is_full_sync                true
                 :metadata_sync_schedule      (cron-schedule-for-next-year)
                 :cache_field_values_schedule "* * * * * ? *"}))))
      (testing "...but if DB is not \"full sync\" it should not get updated FieldValues"
        (is (= {:ran-sync? false, :ran-analyze? false, :ran-update-field-values? false}
               (check-if-sync-processes-ran-for-db
                {:ran-sync? 500, :ran-analyze? 500, :ran-update-field-values? 500}
                {:engine                      :postgres
                 :is_full_sync                false
                 :metadata_sync_schedule      (cron-schedule-for-next-year)
                 :cache_field_values_schedule "* * * * * ? *"}))))))

(def ^:private should-refingerprint? #'task.sync-databases/should-refingerprint-fields?)
(def ^:private threshold @#'task.sync-databases/analyze-duration-threshold-for-refingerprinting)

(defn- results [minutes-duration fingerprints-attempted]
  (let [now (t/instant)
        end (t/plus now (t/minutes minutes-duration))]
    {:start-time now
     :end-time end
     :steps
     [["fingerprint-fields"
       {:no-data-fingerprints 0,
        :failed-fingerprints 0,
        :updated-fingerprints fingerprints-attempted,
        :fingerprints-attempted fingerprints-attempted,
        :start-time #t "2020-11-03T18:02:10.826813Z[UTC]",
        :end-time #t "2020-11-03T18:02:10.864099Z[UTC]"}]]
     :name "analyze"}))

(deftest ^:parallel should-refingeprint-fields?-test
  (testing "If it took too long it doesn't fingerprint"
    (is (not (should-refingerprint? (results (inc threshold) 1)))))
  (testing "If it fingerprinted other fields it doesn't fingerprint"
    (is (not (should-refingerprint? (results (dec threshold) 10)))))
  (testing "It will fingerprint if under time and no other fingerprints"
    (is (should-refingerprint? (results (dec threshold) 0)))))

(deftest ^:parallel randomizing-schedules-test
  (testing "metabase-controls-schedule?"
    (is (not (#'task.sync-databases/metabase-controls-schedule?
              {:details {:let-user-control-scheduling true}})))
    (is (#'task.sync-databases/metabase-controls-schedule?
         {:details {:let-user-control-scheduling false}}))
    (is (#'task.sync-databases/metabase-controls-schedule?
         {:details {}}))))

(def ^:private sync-default
  (first sync.schedules/default-metadata-sync-schedule-cron-strings))

(def ^:private fv-default
  (first sync.schedules/default-cache-field-values-schedule-cron-strings))

(deftest randomize-db-schedules-if-needed-test
  (testing "Randomizes databases that have the 'old' style schedule defaults"
    (mt/with-temp [:model/Database db {:metadata_sync_schedule      sync-default
                                       :cache_field_values_schedule fv-default}]
      (#'task.sync-databases/randomize-db-schedules-if-needed!)
      (let [after (t2/select-one :model/Database :id (u/the-id db))]
        (is (not= sync-default (:metadata_sync_schedule after))
            "Sync schedule not randomized")
        (is (not= fv-default (:cache_field_values_schedule after))
            "Field values schedule not randomized")))))

(deftest randomize-db-schedules-if-needed-test-2
  (testing "Does not randomize databases that have an already randomized sched"
    (let [custom-sync "0 58 * * * ? *",
          custom-fv   "0 0 16 * * ? *"]
      (mt/with-temp [:model/Database db {:metadata_sync_schedule      custom-sync
                                         :cache_field_values_schedule custom-fv
                                         :details                     {:let-user-control-scheduling true}}]
        (#'task.sync-databases/randomize-db-schedules-if-needed!)
        (let [after (t2/select-one :model/Database :id (u/the-id db))]
          (is (= custom-sync (:metadata_sync_schedule after))
              "Sync schedule was erroneously randomized")
          (is (= custom-fv (:cache_field_values_schedule after))
              "Field values schedule was erroneously randomized")
          (is (= (:updated_at after) (:updated_at db))))))))

(deftest randomize-db-schedules-if-needed-test-3
  (testing "Does not randomize databases that have default schedules but let users control schedule"
    (mt/with-temp [:model/Database db {:metadata_sync_schedule      sync-default
                                       :cache_field_values_schedule fv-default
                                       :details                     {:let-user-control-scheduling true}}]
      (t2/update! :model/Database :id (u/the-id db) {:details (assoc (:details db)
                                                                     :let-user-control-scheduling true)})
      (let [before (t2/select-one :model/Database :id (u/the-id db))]
        (#'task.sync-databases/randomize-db-schedules-if-needed!)
        (let [after (t2/select-one :model/Database :id (u/the-id db))]
          (is (= sync-default (:metadata_sync_schedule after))
              "Sync schedule erroneously randomized")
          (is (= fv-default (:cache_field_values_schedule after))
              "Field values schedule erroneously randomized")
          (is (= (:updated_at after) (:updated_at before))))))))

(deftest randomize-db-schedules-if-needed-test-4
  (testing "Randomizes sample dbs with the old sync string (ADM-943)"
    (mt/with-model-cleanup [:model/Database]
      ;; Need to call it this way to avoid callbacks
      (let [db-id (t2/insert-returning-pk! (t2/table-name :model/Database) {:details   "{}"
                                                                            :engine    "h2"
                                                                            :is_sample true
                                                                            :name      "populate-collection-created-at-test-db-1"
                                                                            :created_at [:now]
                                                                            :updated_at [:now]
                                                                            :metadata_sync_schedule "0 43 * * * ? *"})
            before (t2/select-one :model/Database :id db-id)]
        (#'task.sync-databases/randomize-db-schedules-if-needed!)
        (let [after (t2/select :model/Database :id db-id)]
          (is (not (nil? after)) "Sample db exists")
          ;; Old schedule should be randomized if it existed
          (is (not= (:metadata_sync_schedule before) (:metadata_sync_schedule after))
              "Sync schedule randomized"))))))

(deftest scheduled-sync-connection-test-log-context-test
  (testing "the connection test before a scheduled sync runs with the database in the log context"
    (let [seen (atom nil)]
      (mt/with-dynamic-fn-redefs [driver.u/can-connect-with-details?
                                  (fn [& _]
                                    (reset! seen (select-keys (ThreadContext/getImmutableContext)
                                                              ["mb-db-id" "mb-db-name"]))
                                    (throw (Exception. "connection refused")))]
        (#'task.sync-databases/sync-and-analyze-database*! (mt/id)))
      (is (= {"mb-db-id" (str (mt/id)), "mb-db-name" (:name (mt/db))} @seen)))))
