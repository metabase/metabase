(ns metabase.transforms.canceling-test
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.analytics.prometheus :as prometheus]
   [metabase.analytics.prometheus-test :as prometheus-test]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.run-tracking.core :as rt]
   [metabase.task.core :as task]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.transforms.canceling :as canceling]
   [metabase.transforms.models.transform-run-cancelation :as trc]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime)
   (java.util.concurrent Future ScheduledThreadPoolExecutor)
   (metabase.transforms.canceling CancelOldTransformRuns)
   (org.quartz JobExecutionContext)))

(set! *warn-on-reflection* true)

(def ^:private run-defaults
  {:transform_name "test"
   :transform_entity_id "transformtransformtra"
   :status "started"
   :is_active true
   :run_method "manual"})

(deftest cancelation-observability-test
  ;; Consolidated into a single `with-prometheus-system!` boot — registry boot is expensive. Each block calls
  ;; `prometheus/clear!` on the metric(s) it will touch, so every assertion runs against a known zero baseline
  ;; and blocks are independent of ordering.
  (mt/with-premium-features #{:transforms-basic :audit-app}
    (mt/with-prometheus-system! [_ system]
      (testing "mark-cancel-started-run! bumps {status=error} when DB writes throw"
        (prometheus/clear! :metabase-transforms/cancelation-requests)
        (mt/with-temp [:model/Transform    _t           {}
                       :model/TransformRun {run-id :id} (assoc run-defaults :transform_id nil)]
          (with-redefs [t2/update! (fn [& _] (throw (ex-info "boom" {})))]
            (is (thrown? Exception (trc/mark-cancel-started-run! run-id))))
          (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/cancelation-requests {:status "error"})))
          (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-requests {:status "ok"})))))
      (testing "mark-cancel-started-run! bumps {status=ok} on success and writes a row"
        (prometheus/clear! :metabase-transforms/cancelation-requests)
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun {run-id :id}       (assoc run-defaults :transform_id transform-id)]
          (trc/mark-cancel-started-run! run-id)
          (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/cancelation-requests {:status "ok"})))
          (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-requests {:status "error"})))
          (is (some? (t2/select-one :model/TransformRunCancelation :run_id run-id)))))
      (testing "no cancel-chan registered: cancel-run! is a no-op with no completion metric"
        (prometheus/clear! :metabase-transforms/cancelation-completed)
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun run                (assoc run-defaults :transform_id transform-id)]
          (canceling/cancel-run! run (OffsetDateTime/now))
          (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "success"})))
          (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "error"})))))
      (testing "cancel-run! with a registered channel: a throw inside the cancel path bumps {outcome=error}"
        (prometheus/clear! :metabase-transforms/cancelation-completed)
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun {:as run :keys [id]} (assoc run-defaults :transform_id transform-id)]
          (let [cancel-chan (a/promise-chan)]
            (canceling/chan-start-run! id cancel-chan)
            (with-redefs [t2/update! (fn [& _] (throw (ex-info "boom" {})))]
              (is (thrown? Exception (canceling/cancel-run! run (OffsetDateTime/now)))))
            (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "error"})))
            (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "success"}))))))
      (testing "cancel-run! success path bumps {outcome=success} and records latency"
        (prometheus/clear! :metabase-transforms/cancelation-completed)
        (prometheus/clear! :metabase-transforms/cancelation-latency-ms)
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun {:as run :keys [id]} (assoc run-defaults :transform_id transform-id)]
          (let [cancel-chan (a/promise-chan)]
            (canceling/chan-start-run! id cancel-chan)
            (canceling/cancel-run! run (OffsetDateTime/now))
            (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "success"})))
            (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "error"})))
            (is (pos? (:count (mt/metric-value system :metabase-transforms/cancelation-latency-ms {:outcome "success"}))))
            (is (zero? (:count (mt/metric-value system :metabase-transforms/cancelation-latency-ms {:outcome "error"}))))
            (is (= :canceled (t2/select-one-fn :status :model/TransformRun :id id))))))
      (testing "cancel-old-transform-runs! sweep bumps {outcome=timeout} for stale canceling runs"
        (prometheus/clear! :metabase-transforms/cancelation-completed)
        (prometheus/clear! :metabase-transforms/cancelation-latency-ms)
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun {run-id :id}       (assoc run-defaults
                                                                     :transform_id transform-id
                                                                     :status "canceling")]
          (t2/insert! :model/TransformRunCancelation
                      {:run_id run-id
                       :time   (.minusMinutes (OffsetDateTime/now) 5)})
          (@#'canceling/cancel-old-transform-runs! (reify JobExecutionContext))
          (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "timeout"})))
          (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "success"})))
          (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "error"})))
          (is (pos? (:count (mt/metric-value system :metabase-transforms/cancelation-latency-ms {:outcome "timeout"}))))
          (is (= :canceled (t2/select-one-fn :status :model/TransformRun :id run-id)))
          (let [audit (t2/select-one :model/AuditLog
                                     :topic "transform-run-canceled"
                                     :model_id run-id
                                     {:order-by [[:id :desc]]})]
            (is (some? audit))
            (is (= "canceled" (get-in audit [:details :status])))
            (is (= "timeout"  (get-in audit [:details :outcome]))))))
      (testing "cancel-old-transform-runs! does not count rows already transitioned by another path"
        ;; Race guard: SELECT FOR UPDATE inside `cancel-old-canceling-runs!` returns only still-active rows,
        ;; so the sweep emits `outcome=timeout` only for rows it actually transitioned — never for runs that
        ;; another path (cancel-run!, timeout-run!) had already finished.
        (prometheus/clear! :metabase-transforms/cancelation-completed)
        ;; Two separate transforms because there's a unique partial index forbidding two active runs
        ;; for the same transform_id (IDX_UNIQUE_ACTIVE_TRANSFORM_RUN_INDEX_C).
        (mt/with-temp [:model/Transform    {t1 :id} {}
                       :model/Transform    {t2 :id} {}
                       :model/TransformRun {r1 :id} (assoc run-defaults :transform_id t1 :status "canceling")
                       :model/TransformRun {r2 :id} (assoc run-defaults :transform_id t2 :status "canceling")]
          (let [old (.minusMinutes (OffsetDateTime/now) 5)]
            (t2/insert! :model/TransformRunCancelation {:run_id r1 :time old})
            (t2/insert! :model/TransformRunCancelation {:run_id r2 :time old}))
          ;; Simulate r2 already finished by a concurrent path before the sweep fires.
          (t2/update! :model/TransformRun :id r2 {:is_active nil :status :canceled})
          (@#'canceling/cancel-old-transform-runs! (reify JobExecutionContext))
          (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "timeout"})))
          (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "error"})))
          (is (= :canceled (t2/select-one-fn :status :model/TransformRun :id r1)))))
      (testing "cancel-old-transform-runs! bumps a single {outcome=error} when the transactional update throws"
        (prometheus/clear! :metabase-transforms/cancelation-completed)
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun {run-id :id}       (assoc run-defaults
                                                                     :transform_id transform-id
                                                                     :status "canceling")]
          (t2/insert! :model/TransformRunCancelation
                      {:run_id run-id :time (.minusMinutes (OffsetDateTime/now) 5)})
          (with-redefs [t2/update! (fn [& _] (throw (ex-info "boom" {})))]
            (@#'canceling/cancel-old-transform-runs! (reify JobExecutionContext)))
          ;; Aggregate error: we don't know per-row magnitude after a rollback, just that the sweep failed.
          (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "error"})))
          (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "timeout"})))))
      (testing "telemetry failure in record-completion! does not double-count"
        (prometheus/clear! :metabase-transforms/cancelation-completed)
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun {:as run :keys [id]} (assoc run-defaults :transform_id transform-id)]
          (let [cancel-chan (a/promise-chan)]
            (canceling/chan-start-run! id cancel-chan)
            (with-redefs [events/publish-event! (fn [& _] (throw (ex-info "event boom" {})))]
              (canceling/cancel-run! run (OffsetDateTime/now)))
            ;; Healthy: success=1, error=0. Buggy (double-count): success=1, error=1.
            (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "success"})))
            (is (== 0 (mt/metric-value system :metabase-transforms/cancelation-completed {:outcome "error"})))))))))

(deftest heartbeat-keeps-main-app-run-when-worktree-exists-test
  (when config/ee-available?
    (mt/with-premium-features #{:transforms-basic}
      (worktree.tu/with-worktree [_worktree-id]
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun {run-id :id}       (assoc run-defaults :transform_id transform-id)]
          (let [cancel-chan       (a/promise-chan)
                _                 (canceling/chan-start-run! run-id cancel-chan)
                ^Future heartbeat (rt/start-heartbeat! canceling/heartbeat-and-reconcile-runs! 60)]
            (try
              (is (nil? (first (a/alts!! [cancel-chan (a/timeout 3000)]))))
              (finally
                (.cancel heartbeat true)
                (canceling/chan-end-run! run-id)))))))))

(deftest heartbeat-cancels-a-run-that-was-ended-elsewhere-test
  (testing "a run that another path marked as ended gets the cancel signal, so its local work stops"
    (mt/with-temp [:model/Transform    {transform-id :id} {}
                   :model/TransformRun {run-id :id}       (assoc run-defaults :transform_id transform-id)]
      (let [cancel-chan (a/promise-chan)]
        (canceling/chan-start-run! run-id cancel-chan)
        (try
          (canceling/heartbeat-and-reconcile-runs!)
          (is (nil? (a/poll! cancel-chan))
              "no signal while the run is active")
          (t2/update! :model/TransformRun :id run-id {:status :timeout :is_active nil :end_time (OffsetDateTime/now)})
          (canceling/heartbeat-and-reconcile-runs!)
          (is (= :cancel! (a/poll! cancel-chan)))
          (finally
            (canceling/chan-end-run! run-id)))))))

(deftest cancel-requested-runs-idle-test
  (testing "the loop makes no app DB call while this process executes no run"
    (with-redefs [canceling/connections (atom {})]
      (t2/with-call-count [call-count]
        (#'canceling/cancel-requested-runs!)
        (is (zero? (call-count)))))))

(deftest cancel-requested-runs-continues-after-error-test
  (testing "the loop cancels the next run after one that can't be canceled"
    (mt/with-temp [:model/Transform    {transform-1 :id} {}
                   :model/Transform    {transform-2 :id} {}
                   :model/TransformRun {run-1 :id}       (assoc run-defaults :transform_id transform-1)
                   :model/TransformRun {run-2 :id}       (assoc run-defaults :transform_id transform-2)]
      (let [cancel-run! (mt/original-fn #'canceling/cancel-run!)
            attempted   (atom [])]
        (try
          (doseq [run-id [run-1 run-2]]
            (canceling/chan-start-run! run-id (a/promise-chan))
            (trc/mark-cancel-started-run! run-id))
          (mt/with-dynamic-fn-redefs [canceling/cancel-run! (fn [{run-id :id :as run} request-time]
                                                              (when (= 1 (count (swap! attempted conj run-id)))
                                                                (throw (ex-info "Can't cancel" {})))
                                                              (cancel-run! run request-time))]
            (#'canceling/cancel-requested-runs!))
          (is (= #{run-1 run-2} (set @attempted)))
          (is (= [:canceling :canceled]
                 (map #(t2/select-one-fn :status :model/TransformRun :id %) @attempted)))
          (finally
            (run! canceling/chan-end-run! [run-1 run-2])))))))

(deftest cancel-request-in-worktree-test
  (when config/ee-available?
    (testing "a cancelation request made in a worktree reaches the run"
      (worktree.tu/with-worktree [worktree-id]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Transform    {transform-id :id} {}
                         :model/TransformRun {run-id :id}       (assoc run-defaults :transform_id transform-id)]
            (let [cancel-chan (a/promise-chan)]
              (canceling/chan-start-run! run-id cancel-chan)
              (try
                (trc/mark-cancel-started-run! run-id)
                (mdb/with-default-worktree-scope
                  (@#'canceling/cancel-requested-runs!))
                (is (= :cancel! (a/poll! cancel-chan)))
                (is (= :canceled (t2/select-one-fn :status :model/TransformRun :id run-id)))
                (finally
                  (canceling/chan-end-run! run-id))))))))))

(deftest cancel-old-runs-in-worktree-test
  (when config/ee-available?
    (testing "the job ends a run of a worktree that has been canceling for more than two minutes"
      (worktree.tu/with-worktree [worktree-id]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Transform    {transform-id :id} {}
                         :model/TransformRun {run-id :id}       (assoc run-defaults
                                                                       :transform_id transform-id
                                                                       :status       "canceling")]
            (t2/insert! :model/TransformRunCancelation {:run_id run-id
                                                        :time   (t/minus (t/offset-date-time) (t/minutes 5))})
            (mdb/with-default-worktree-scope
              (task.tu/execute-job! (CancelOldTransformRuns.)))
            (is (= :canceled (t2/select-one-fn :status :model/TransformRun :id run-id)))))))))

(deftest cancel-request-in-default-worktree-when-worktree-exists-test
  (when config/ee-available?
    (testing "a cancelation request made in the default worktree reaches the run when another worktree exists"
      (worktree.tu/with-worktree [_worktree-id]
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun {run-id :id}       (assoc run-defaults :transform_id transform-id)]
          (let [cancel-chan (a/promise-chan)]
            (canceling/chan-start-run! run-id cancel-chan)
            (try
              (trc/mark-cancel-started-run! run-id)
              (@#'canceling/cancel-requested-runs!)
              (is (= :cancel! (a/poll! cancel-chan)))
              (is (= :canceled (t2/select-one-fn :status :model/TransformRun :id run-id)))
              (finally
                (canceling/chan-end-run! run-id)))))))))

(deftest cancel-old-runs-in-default-worktree-when-worktree-exists-test
  (when config/ee-available?
    (testing "the job ends a run of the default worktree that has been canceling for more than two minutes"
      (worktree.tu/with-worktree [_worktree-id]
        (mt/with-temp [:model/Transform    {transform-id :id} {}
                       :model/TransformRun {run-id :id}       (assoc run-defaults
                                                                     :transform_id transform-id
                                                                     :status       "canceling")]
          (t2/insert! :model/TransformRunCancelation {:run_id run-id
                                                      :time   (t/minus (t/offset-date-time) (t/minutes 5))})
          (task.tu/execute-job! (CancelOldTransformRuns.))
          (is (= :canceled (t2/select-one-fn :status :model/TransformRun :id run-id))))))))

(defn- scheduled-cancel-task!
  "The function that the `::canceling/CancelRuns` task schedules."
  ^Runnable []
  (let [scheduled (atom nil)
        executor  (proxy [ScheduledThreadPoolExecutor] [1]
                    (scheduleAtFixedRate [f _delay _period _unit]
                      (reset! scheduled f)
                      nil))]
    (with-redefs [canceling/scheduler executor]
      (task/init! ::canceling/CancelRuns))
    (.shutdownNow ^ScheduledThreadPoolExecutor executor)
    @scheduled))

(deftest scheduled-cancel-task-cancels-requested-run-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (doseq [[description run-worktree-id] {"the default worktree" mdb/default-worktree-id
                                             "another worktree"     worktree-id}]
        (testing (str "the scheduled task cancels a run of " description)
          (mdb/with-worktree-scope run-worktree-id
            (mt/with-temp [:model/Transform    {transform-id :id} {}
                           :model/TransformRun {run-id :id}       (assoc run-defaults :transform_id transform-id)]
              (canceling/chan-start-run! run-id (a/promise-chan))
              (try
                (trc/mark-cancel-started-run! run-id)
                (mdb/with-default-worktree-scope
                  (.run (scheduled-cancel-task!)))
                (is (= :canceled (t2/select-one-fn :status :model/TransformRun :id run-id)))
                (finally
                  (canceling/chan-end-run! run-id))))))))))

(deftest scheduled-cancel-task-survives-error-test
  (testing "the scheduled task logs an error and does not throw it, which would stop the schedule"
    (mt/with-log-messages-for-level [messages [metabase.transforms.canceling :error]]
      (mt/with-dynamic-fn-redefs [canceling/cancel-requested-runs! (fn [] (throw (ex-info "Can't read requests" {})))]
        (is (nil? (.run (scheduled-cancel-task!)))))
      (is (= ["Error while canceling a transform run: Can't read requests"]
             (map :message (messages)))))))

(deftest canceled-run-in-worktree-audit-log-test
  (when config/ee-available?
    (mt/with-additional-premium-features #{:audit-app}
      (worktree.tu/with-worktree [worktree-id]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Transform    {transform-1 :id} {}
                         :model/Transform    {transform-2 :id} {}
                         :model/TransformRun {run-1 :id}       (assoc run-defaults :transform_id transform-1)
                         :model/TransformRun {run-2 :id}       (assoc run-defaults
                                                                      :transform_id transform-2
                                                                      :status       "canceling")]
            (testing "the loop records a canceled run in the worktree of the run"
              (canceling/chan-start-run! run-1 (a/promise-chan))
              (try
                (trc/mark-cancel-started-run! run-1)
                (mdb/with-default-worktree-scope
                  (#'canceling/cancel-requested-runs!))
                (is (t2/exists? :model/AuditLog :topic "transform-run-canceled" :model_id run-1))
                (finally
                  (canceling/chan-end-run! run-1))))
            (testing "the job records a canceled run in the worktree of the run"
              (t2/insert! :model/TransformRunCancelation {:run_id run-2
                                                          :time   (t/minus (t/offset-date-time) (t/minutes 5))})
              (mdb/with-default-worktree-scope
                (task.tu/execute-job! (CancelOldTransformRuns.)))
              (is (t2/exists? :model/AuditLog :topic "transform-run-canceled" :model_id run-2)))))))))
