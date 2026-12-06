(ns metabase-enterprise.dependencies.task.sync-statuses
  "The job that brings the statuses of every dependency job in line with the rows at startup and once a day, inserting
  those of entities created and deleting those of entities deleted without a lifecycle event, which the jobs' runs
  never look for, then triggers the jobs."
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.simple :as simple]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase-enterprise.dependencies.task.analysis-finding :as task.analysis-finding]
   [metabase-enterprise.dependencies.task.dependency :as task.dependency]
   [metabase-enterprise.dependencies.task.remote-sync-object :as task.remote-sync-object]
   [metabase-enterprise.dependencies.task.result-metadata :as task.result-metadata]
   [metabase.task.core :as task]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(def ^:private job-key "metabase.dependencies.task.sync-statuses.job")

(def ^:private interval-hours
  "How many hours apart the job runs."
  24)

(mu/defn- sync-statuses! :- :nil
  "Bring the statuses of each enabled dependency job in line with the rows, then trigger the jobs."
  []
  (doseq [{:keys [sync!]} [(task.dependency/in-place-job {})
                           (task.result-metadata/in-place-job {})
                           (task.analysis-finding/in-place-job {})
                           (task.remote-sync-object/in-place-job)]]
    (sync!))
  (task.dependency/trigger-dependency-job!)
  (task.result-metadata/trigger-result-metadata-job!)
  (task.analysis-finding/trigger-analysis-finding-job!)
  (task.remote-sync-object/trigger-remote-sync-object-job!)
  nil)

(task/defjob SyncStatuses
  "Bring the statuses of the dependency jobs in line with the rows."
  {:saved-class    "metabase_enterprise.dependencies.task.sync_statuses.SyncStatuses"
   :concurrent?    false
   :worktree-scope :each}
  [_]
  (log/debug "Executing SyncStatuses job...")
  (sync-statuses!))

(mu/defn trigger-sync-statuses-job! :- :any
  "Run the SyncStatuses job now, as when a premium token enables the features whose writes go unmarked while disabled."
  []
  (task/trigger-now! (jobs/key job-key)))

(defmethod task/init! ::SyncStatuses [_]
  (task/schedule-task!
   (jobs/build
    (jobs/of-type SyncStatuses)
    (jobs/with-identity (jobs/key job-key)))
   (triggers/build
    (triggers/with-identity (triggers/key "metabase.dependencies.task.sync-statuses.trigger"))
    (triggers/start-now)
    (triggers/with-schedule
     (simple/schedule
      (simple/with-interval-in-hours interval-hours)
      (simple/repeat-forever))))))
