(ns metabase.metrics.task.dimension-list-cleanup
  "The job that runs the cleanup of the metric dimension lists that nobody edited. A start of an instance that has a
  run to finish schedules the job once, some minutes later, and the job then runs the cleanup in the mode that
  [[metrics.settings/metric-dimension-list-cleanup-mode]] names: a dry run by default, and the real run when the
  instance has been switched to `clear`. It runs nothing when a run in that mode, or the real run, has finished, as
  far as the settings cache of its node shows: in a cluster, the start of a node during the real run of another node
  can make the real run happen a second time. Each run that finishes leaves its report in
  [[metrics.settings/metric-dimension-list-cleanup-report]], in place of the one before."
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.simple :as simple]
   [clojurewerkz.quartzite.triggers :as triggers]
   [java-time.api :as t]
   [metabase.metrics.dimension-list-cleanup :as dimension-list-cleanup]
   [metabase.metrics.settings :as metrics.settings]
   [metabase.task.core :as task]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu])
  (:import
   (java.util Date)))

(set! *warn-on-reflection* true)

(def ^:private job-key (jobs/key "metabase.task.metric-dimension-list-cleanup.job"))

(def ^:private trigger-key (triggers/key "metabase.task.metric-dimension-list-cleanup.trigger"))

(def ^:private startup-delay-minutes
  "How long after a start the job runs, so that it stays out of the way of the work of the start itself."
  5)

(mu/defn- pending-mode :- [:maybe [:enum :dry-run :clear]]
  "The mode of the run that this instance has yet to finish, or nil when it has none: the mode it is switched to,
  unless a run in that mode, or the real run, has finished."
  []
  (let [mode     (metrics.settings/metric-dimension-list-cleanup-mode)
        finished (metrics.settings/metric-dimension-list-cleanup-finished)]
    (when-not (or (= :clear finished) (= mode finished))
      mode)))

(mu/defn- combined-report :- ::dimension-list-cleanup/report
  "One report for `reports`, the reports of the runs in each remote sync worktree: their counts added up, and their
  kept lists one after the other."
  [reports :- [:sequential {:min 1} ::dimension-list-cleanup/report]]
  (reduce (fn [combined report]
            (merge-with (fn [so-far more]
                          (cond
                            (boolean? so-far) so-far
                            (number? so-far)  (+ so-far more)
                            (map? so-far)     (merge-with + so-far more)
                            :else             (into so-far more)))
                        combined
                        report))
          (first reports)
          (rest reports)))

(mu/defn- run-pending-cleanup! :- [:maybe ::dimension-list-cleanup/report]
  "Run the cleanup in the mode that this instance has yet to finish, in each remote sync worktree, then record its
  report and that the run in that mode finished. Returns the report, or nil when no run is pending.

  A run that throws records neither, so it is pending again at the next start. What a real run wrote before it threw
  stays written, and the report of the run that finishes later counts only what that later run did."
  []
  (when-let [mode (pending-mode)]
    (log/infof "Starting the cleanup of the metric dimension lists that nobody edited, mode %s" mode)
    (let [reports (atom [])]
      (task/run-in-each-worktree
       #(swap! reports conj (dimension-list-cleanup/clean-up! {:dry-run? (= :dry-run mode)})))
      (let [report (combined-report @reports)]
        (metrics.settings/metric-dimension-list-cleanup-report! (assoc report :finished-at (str (t/instant))))
        (metrics.settings/metric-dimension-list-cleanup-finished! mode)
        (log/infof "Finished the cleanup of the metric dimension lists that nobody edited: %s"
                   (pr-str (dissoc report :kept-lists)))
        report))))

(task/defjob MetricDimensionListCleanup
  "Runs the cleanup of the metric dimension lists that nobody edited, when this instance has a run to finish."
  {:saved-class    "metabase.metrics.task.dimension_list_cleanup.MetricDimensionListCleanup"
   :concurrent?    false
   :worktree-scope :main}
  [_ctx]
  (run-pending-cleanup!))

(mu/defmethod task/init! ::MetricDimensionListCleanup
  [_job-name :- :keyword]
  ;; A start with no run pending schedules nothing: once the real run has finished, a start no longer schedules the
  ;; job.
  (when (pending-mode)
    (task/schedule-task!
     (jobs/build
      (jobs/of-type MetricDimensionListCleanup)
      (jobs/with-identity job-key)
      (jobs/with-description "Clean up the metric dimension lists that nobody edited"))
     (triggers/build
      (triggers/with-identity trigger-key)
      (triggers/for-job job-key)
      (triggers/start-at (Date/from (t/plus (t/instant) (t/minutes startup-delay-minutes))))
      (triggers/with-schedule
       (simple/schedule (simple/with-misfire-handling-instruction-fire-now)))))))
