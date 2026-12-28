(ns metabase.transforms.canceling
  (:require
   [clojure.core.async :as a]
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.calendar-interval :as calendar-interval]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.events.core :as events]
   [metabase.run-tracking.core :as rt]
   [metabase.task.core :as task]
   [metabase.tracing.core :as tracing]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms.db :as transforms.db]
   [metabase.transforms.models.transform-run :as transform-run]
   [metabase.transforms.models.transform-run-cancelation :as wr.cancelation]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util :as u]
   [metabase.util.jvm :as u.jvm]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (com.mchange.v2.resourcepool TimeoutException)
   (java.time OffsetDateTime)
   (java.util.concurrent Future Executors ScheduledExecutorService TimeUnit)
   (org.quartz JobExecutionContext)))

(set! *warn-on-reflection* true)

(def ^:private job-key "metabase.transforms.canceling")

(mr/def ::canceled-run
  "A TransformRun that a cancelation request was made for, with the `:request_time` of that request."
  [:merge
   ::transforms.schema/transform-run
   [:map {:closed true}
    [:request_time ms/TemporalInstant]]])

(mr/def ::outcome
  "How a cancelation completed."
  [:enum "success" "timeout" "error"])

(defonce ^:private ^ScheduledExecutorService scheduler
  (Executors/newScheduledThreadPool 1))

(defonce ^:private connections (atom {}))

(mu/defn chan-start-run! :- :nil
  "Registers cancel-chan for run-id"
  [run-id      :- ms/PositiveInt
   cancel-chan :- ::transforms-base.schema/chan]
  (swap! connections assoc run-id cancel-chan)
  nil)

(mu/defn chan-end-run! :- [:maybe ::transforms-base.schema/chan]
  "Deregisters the cancel-chan for run-id and returns the channel"
  [run-id :- ms/PositiveInt]
  (-> (swap-vals! connections dissoc run-id)
      first ;; old value
      (get run-id)))

(mu/defn chan-signal-cancel! :- [:maybe :boolean]
  "Cancels the run for a given run-id"
  [run-id :- ms/PositiveInt]
  (when-some [cancel-chan (chan-end-run! run-id)]
    (a/put! cancel-chan :cancel!)
    true))

(mu/defn- cancel-deleted-runs! :- :nil
  "Signals cancel for the runs of this process that have no row in any worktree, as when the worktree of a run was
  deleted."
  []
  (when-let [ids (seq (keys @connections))]
    (let [stored? (or (mdb/with-all-worktrees-scope (transforms.db/stored-run-ids ids)) #{})]
      (run! chan-signal-cancel! (remove stored? ids)))))

(mu/defn heartbeat-and-reconcile-runs! :- :nil
  "Per-node tick: heartbeat the runs this process is executing (those registered in `connections`),
  then signal cancel for any that another path (timeout sweeper, reaper, force-cancel) already
  terminated, or whose row was deleted, so the local work stops promptly. Each node reconciles its
  own runs — only the owning node holds a run's `cancel-chan`."
  []
  (rt/heartbeat-and-reconcile! {:model      :model/TransformRun
                                :active     [:is_active true]
                                :ids        (keys @connections)
                                :heartbeat! transform-run/heartbeat-runs!
                                :on-gone    chan-signal-cancel!})
  (cancel-deleted-runs!))

(mu/defn chan-start-timeout-vthread! :- (ms/InstanceOfClass Future)
  "Starts a vthread that will signal a timeout after a given number of minutes."
  [run-id          :- ms/PositiveInt
   timeout-minutes :- number?]
  (u.jvm/in-virtual-thread*
   (try
     (Thread/sleep (long (* timeout-minutes 60 1000)))
     (chan-signal-cancel! run-id)
     (transform-run/timeout-run! run-id)
     (catch InterruptedException _ nil))))

(defmacro with-cancelation
  "Run `body` with cancellation wired up for `run-id`, tearing it down on exit (normal or throw)
  Returns the value of `body`."
  [[run-id cancel-chan timeout-minutes] & body]
  `(let [run-id# ~run-id]
     (chan-start-run! run-id# ~cancel-chan)
     (let [timeout-handle# (chan-start-timeout-vthread! run-id# ~timeout-minutes)]
       (try
         ~@body
         (finally
           (some-> timeout-handle# future-cancel)
           (chan-end-run! run-id#))))))

(mu/defn- request-latency-ms :- [:maybe number?]
  "Milliseconds elapsed since `request-time`, or nil when `request-time` is nil.

  `request-time` is the `:time` column of `transform_run_cancelation`. Metabase's app-db JDBC layer (see
  `metabase.app-db.jdbc-protocols/read-column` for `Types/TIMESTAMP_WITH_TIMEZONE` and the mysql `Types/TIMESTAMP`
  branch) normalizes that column to `java.time.OffsetDateTime` on every supported app DB."
  [request-time :- [:maybe ms/TemporalInstant]]
  (some-> ^OffsetDateTime request-time .toInstant .toEpochMilli u/since-ms-wall-clock))

(mu/defn- record-completion! :- [:maybe [:map {:closed true}
                                         [:object  [:or ::transforms.schema/transform-run ::canceled-run]]
                                         [:details [:map {:closed true} [:outcome ::outcome]]]]]
  "Emit metrics + audit event for a cancelation completion. `outcome` ∈ #{\"success\" \"timeout\" \"error\"}.
  `run` is the pre-fetched `:model/TransformRun` row (or nil); when nil the audit event is skipped, metrics still
  emit. The caller owns the fetch so we don't redundantly refetch a row it already has."
  [run-id       :- ms/PositiveInt
   run          :- [:maybe [:or ::transforms.schema/transform-run ::canceled-run]]
   request-time :- [:maybe ms/TemporalInstant]
   outcome      :- ::outcome]
  (analytics/inc! :metabase-transforms/cancelation-completed {:outcome outcome})
  (when-let [latency (request-latency-ms request-time)]
    (analytics/observe! :metabase-transforms/cancelation-latency-ms
                        {:outcome outcome} latency))
  (try
    (when run
      (events/publish-event! :event/transform-run-canceled
                             {:object  run
                              :details {:outcome outcome}}))
    (catch Throwable t
      (log/warnf "Failed to publish transform-run-canceled event for run %s (outcome=%s): %s"
                 run-id outcome (ex-message t)))))

(mu/defn cancel-run! :- [:maybe :int]
  "Cancel a `run` (a `:model/TransformRun` row). `request-time` is the `java.time.OffsetDateTime` of the cancelation
  request — the background loop passes the `:time` from the cancelation row; the API path passes
  `(OffsetDateTime/now)` since it just inserted the row microseconds earlier.

  Callers own the fetching of `run` since the full row is needed for instrumentation & audit logging of this
  operation which changes state."
  [{run-id :id :as run} :- ::transforms.schema/transform-run
   request-time         :- ms/TemporalInstant]
  (tracing/with-span :tasks "task.transform.cancel" {:run/id       run-id
                                                     :transform/id (:transform_id run)}
    (try
      (when (chan-signal-cancel! run-id)
        (let [result (transform-run/cancel-run! run-id)]
          (log/infof "Canceled transform run %s" run-id)
          (record-completion! run-id run request-time "success")
          result))
      (catch Throwable t
        (record-completion! run-id run request-time "error")
        (throw t)))))

(mu/defn force-cancel-run! :- :nil
  "Finish `run` (an active `:model/TransformRun` row) as canceled now, whichever process executes it, or none.

  [[cancel-run!]] finishes a run only when this process executes it, and the two things that finish any other run,
  the sweep of runs that have been canceling for two minutes and the reaper of runs with a stale heartbeat, are
  scheduled tasks. So on an instance whose scheduler is disabled, nothing finishes a run whose process died, and
  that transform can not run again while the run is active. This is for the caller that knows that process is gone:
  forcing a run another process still executes marks it canceled while its work goes on."
  [{run-id :id :as run} :- ::transforms.schema/transform-run]
  (let [request-time (OffsetDateTime/now)]
    (try
      ;; This process executes it after all: tell its work to stop.
      (chan-signal-cancel! run-id)
      (when (pos? (transform-run/cancel-run! run-id {:message "Canceled by force"}))
        (log/infof "Force-canceled transform run %s" run-id)
        (record-completion! run-id run request-time "success"))
      (catch Throwable t
        (record-completion! run-id run request-time "error")
        (throw t))))
  nil)

(mu/defn- cancel-old-transform-runs! :- :nil
  [_ctx :- (ms/InstanceOfClass JobExecutionContext)]
  ;; `cancel-old-canceling-runs!` does a transactional select-then-update-by-id under row locks, so it returns
  ;; *only* the runs this sweep actually transitioned — `outcome=timeout` cannot overcount rows another path
  ;; (cancel-run!, timeout-run!) had already finished. "timeout" here = the *cancelation attempt* exceeded 2 min;
  ;; distinct from transform-execution timeout (`timeout-run!`), which never reaches this counter.
  (try
    (when-let [transitioned (not-empty (transform-run/cancel-old-canceling-runs! 2 :minute))]
      (log/infof "Force-canceled %d transform run(s) that were canceling for more than 2 minutes."
                 (count transitioned))
      (doseq [{run-id :id request-time :request_time :as run} transitioned]
        (try
          (record-completion! run-id run request-time "timeout")
          (catch Throwable t
            (log/error (str "Error recording completion for transform run " run-id ": " (ex-message t)))))))
    (catch Throwable t
      (log/errorf "Error force-canceling stale transform runs: %s" (ex-message t))
      ;; Transaction rolled back — the row count is unrecoverable, so emit one aggregate error so the failure
      ;; is at least visible in metrics. Magnitude can be inferred from log volume if needed.
      (analytics/inc! :metabase-transforms/cancelation-completed {:outcome "error"})
      nil)))

(task/defjob CancelOldTransformRuns
  "Ends the runs whose cancelation was requested more than two minutes ago, in each remote sync worktree."
  {:saved-class "metabase.transforms.canceling.CancelOldTransformRuns"
   :concurrent? false
   :worktree-scope :each}
  [ctx]
  (cancel-old-transform-runs! ctx))

(mu/defn- start-job! :- [:maybe inst?]
  []
  (when (not (task/job-exists? job-key))
    (let [job (jobs/build
               (jobs/of-type CancelOldTransformRuns)
               (jobs/with-identity (jobs/key job-key)))
          trigger (triggers/build
                   (triggers/with-identity (triggers/key job-key))
                   (triggers/start-now)
                   (triggers/with-schedule
                    (calendar-interval/schedule
                     (calendar-interval/with-interval-in-minutes 10)
                     (calendar-interval/with-misfire-handling-instruction-do-nothing))))]
      (task/schedule-task! job trigger))))

(defmethod task/init! ::CancelOldTransformRuns [_]
  (log/info "Scheduling cancel transforms task.")
  (start-job!))

(def ^:private transform-heartbeat-stale-minutes 5)

(defmethod task/init! ::TransformRunHeartbeat [_]
  (rt/start-heartbeat! heartbeat-and-reconcile-runs! 1))

(defmethod task/init! ::TransformRunReaper [_]
  (rt/schedule-reaper! {:job-key "metabase.transforms.reaper"
                        :label   "transform run"
                        :reap-fn #(transform-run/reap-orphaned-runs! transform-heartbeat-stale-minutes)}))

(mu/defn- app-db-checkout-timeout? :- :boolean
  "Is `e`, or anything in its cause chain, a c3p0 pool-checkout timeout? Then the app DB pool is exhausted, and this
  poller is only the messenger."
  [^Throwable e :- (ms/InstanceOfClass Throwable)]
  (boolean (some #(instance? TimeoutException %) (u/full-exception-chain e))))

(mu/defn- cancel-requested-runs! :- :nil
  "Cancels the runs that this process executes and that have a cancelation request, in each remote sync worktree.
  Logs a run that can't be canceled, and goes on with the next."
  []
  (when (seq @connections)
    (task/run-in-each-worktree
     (fn []
       (run! (fn [{id :run_id request-time :time}]
               (try
                 ;; Skip silently if the run was deleted between cancelation insert and now
                 ;; — `chan-signal-cancel!` would be a no-op anyway in that case.
                 (when-let [run (transforms.db/run id)]
                   (cancel-run! run request-time))
                 (catch Throwable t
                   (log/error t (str "Error canceling " id ": " (ex-message t))))))
             (wr.cancelation/reducible-canceled-local-runs))))))

(defmethod task/init! ::CancelRuns [_]
  (log/info "Scheduling the cancelation background task.")
  ;; does not use the Quartz scheduler
  (.scheduleAtFixedRate scheduler
                        #(try
                           (cancel-requested-runs!)
                           (catch Throwable t
                             (if (app-db-checkout-timeout? t)
                               (log/warnf "Could not check for transform runs to cancel: %s" (ex-message t))
                               (log/errorf "Error while canceling a transform run: %s" (ex-message t))))) 0 20 TimeUnit/SECONDS))
