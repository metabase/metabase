(ns metabase.metrics.task.dimension-list-cleanup
  "The job that runs the cleanup of the metric dimension lists that nobody edited. A start of an instance that has not
  finished the cleanup schedules the job once, some minutes later, and the job then runs the cleanup in each remote
  sync worktree. The job runs nothing when the cleanup has finished, as far as the settings cache of its node shows:
  in a cluster, the start of a node during the run of another node can make the cleanup run a second time. Each run
  that finishes logs its report at INFO."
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

(mu/defn- combined-report :- ::dimension-list-cleanup/report
  "One report for `reports`, the reports of the runs in each remote sync worktree: their counts added up, and their
  kept lists one after the other."
  [reports :- [:sequential {:min 1} ::dimension-list-cleanup/report]]
  (reduce (fn [combined report]
            (merge-with (fn [so-far more]
                          (cond
                            (number? so-far) (+ so-far more)
                            (map? so-far)    (merge-with + so-far more)
                            :else            (into so-far more)))
                        combined
                        report))
          (first reports)
          (rest reports)))

(mu/defn- run-pending-cleanup! :- [:maybe ::dimension-list-cleanup/report]
  "Unless this instance has finished the cleanup, run it in each remote sync worktree, then record that it finished
  and log its report: the counts, and then the kept lists, if any, in a message of their own. Returns the report, or
  nil when the cleanup had finished.

  When the cleanup throws in a worktree, the job records nothing and logs no report, so the next start schedules the
  job again. What that run wrote stays written, and the report of the run that finishes later counts only what that
  later run did."
  []
  (when-not (metrics.settings/metric-dimension-list-cleanup-finished)
    (log/info "Starting the cleanup of the metric dimension lists that nobody edited")
    (let [reports (atom [])]
      (task/run-in-each-worktree #(swap! reports conj (dimension-list-cleanup/clean-up!)))
      (let [report (combined-report @reports)]
        (metrics.settings/metric-dimension-list-cleanup-finished! true)
        (log/infof "Finished the cleanup of the metric dimension lists that nobody edited: %s"
                   (pr-str (dissoc report :kept-lists)))
        ;; A run lists up to 1,000 kept lists for each worktree. They get a message of their own, so that the message
        ;; with the counts stays short.
        (when-let [kept-lists (not-empty (:kept-lists report))]
          (log/infof "The cleanup of the metric dimension lists that nobody edited kept these lists: %s"
                     (pr-str kept-lists)))
        report))))

(task/defjob MetricDimensionListCleanup
  "Runs the cleanup of the metric dimension lists that nobody edited, unless this instance has finished it."
  {:saved-class    "metabase.metrics.task.dimension_list_cleanup.MetricDimensionListCleanup"
   :concurrent?    false
   :worktree-scope :main}
  [_ctx]
  (run-pending-cleanup!))

(mu/defmethod task/init! ::MetricDimensionListCleanup
  [_job-name :- :keyword]
  (when-not (metrics.settings/metric-dimension-list-cleanup-finished)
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
