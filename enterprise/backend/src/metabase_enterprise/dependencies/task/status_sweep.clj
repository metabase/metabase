(ns metabase-enterprise.dependencies.task.status-sweep
  "Implements the tasks that keep the statuses of the dependency jobs and the RemoteSyncObjects of the remote sync
  object job in step with writes that publish no lifecycle event: an hourly one that inserts the missing statuses and
  RemoteSyncObjects, and a daily one that deletes the statuses and dependencies of deleted entities and the
  RemoteSyncObjects of deleted rows, of rows that remote sync no longer syncs and of models that it no longer exports."
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase-enterprise.dependencies.analysis-finding :as deps.analysis-finding]
   [metabase-enterprise.dependencies.calculation :as deps.calculation]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.models.analysis-finding-status :as models.analysis-finding-status]
   [metabase-enterprise.dependencies.models.dependency-status :as models.dependency-status]
   [metabase-enterprise.dependencies.models.remote-sync-object :as models.remote-sync-object]
   [metabase-enterprise.dependencies.models.result-metadata-status :as models.result-metadata-status]
   [metabase-enterprise.dependencies.task.analysis-finding :as task.analysis-finding]
   [metabase-enterprise.dependencies.task.dependency :as task.dependency]
   [metabase-enterprise.dependencies.task.remote-sync-object :as task.remote-sync-object]
   [metabase-enterprise.dependencies.task.result-metadata :as task.result-metadata]
   [metabase.premium-features.core :as premium-features]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.task.core :as task]
   [metabase.util.cron :as u.cron]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(def ^:private batch-size
  "The most ids that one batch of [[sweep-batches!]] reads and writes."
  1000)

(defn- sweeps
  "The sweeps of the jobs' statuses and of the dependencies of deleted entities, each a map of `:deleted` and
  `:delete!`, of `:missing` and `:insert!`, or of both pairs: given an id and a limit, `:deleted` returns, in order, up
  to that many ids above that id of deleted entities that still have a status of the job or dependencies, and `:delete!`
  deletes their statuses, and for the dependency job their dependencies too, while `:missing` returns, the same way, the
  ids of entities without a status of the job, and `:insert!` gives each of them one."
  []
  (concat
   (for [entity-type (deps.calculation/computed-types)
         deleted     [#(dependencies.db/deleted-entity-ids-with-status :model/DependencyStatus entity-type %1 %2)
                      #(dependencies.db/deleted-entity-ids-with-dependencies entity-type %1 %2)]]
     {:deleted deleted
      :delete! #(task.dependency/delete-deleted-entities! entity-type %)})
   (for [entity-type (deps.calculation/computed-types)]
     {:missing #(dependencies.db/entity-ids-without-status :model/DependencyStatus entity-type %1 %2)
      :insert! #(models.dependency-status/insert-dependency-statuses! {entity-type (set %)})})
   (for [entity-type (deps.analysis-finding/analyzed-types)]
     {:deleted #(dependencies.db/deleted-entity-ids-with-status :model/AnalysisFindingStatus entity-type %1 %2)
      :delete! #(models.analysis-finding-status/delete-analysis-finding-statuses! entity-type %)
      :missing #(dependencies.db/entity-ids-without-status :model/AnalysisFindingStatus entity-type %1 %2)
      :insert! #(models.analysis-finding-status/insert-analysis-finding-statuses! {entity-type (set %)})})
   [{:deleted #(dependencies.db/deleted-entity-ids-with-status :model/ResultMetadataStatus :card %1 %2)
     :delete! models.result-metadata-status/delete-result-metadata-statuses!
     :missing #(dependencies.db/entity-ids-without-status :model/ResultMetadataStatus :card %1 %2)
     :insert! #(models.result-metadata-status/insert-result-metadata-statuses! (set %))}]))

(mu/defn- sweep-batches! :- nat-int?
  "Call `write!` with each batch of ids that `read` returns given the largest id of the batch before, 0 at first, and
  [[batch-size]], until `read` returns none, returning how many ids there were."
  [read   :- fn?
   write! :- fn?]
  (loop [after-id 0
         total    0]
    (let [ids (read after-id batch-size)]
      (if (seq ids)
        (do (write! ids)
            (recur (long (apply max ids)) (+ total (count ids))))
        total))))

(mu/defn insert-missing-statuses! :- :nil
  "Insert the missing statuses of the entities that each job processes and the missing RemoteSyncObjects of the synced
  rows, then trigger the dependency, analysis and result metadata jobs if a status was inserted, and the remote sync
  object job if a RemoteSyncObject was inserted."
  []
  (when (premium-features/has-feature? :dependencies)
    (let [inserted (reduce + (keep (fn [{:keys [missing insert!]}] (some-> missing (sweep-batches! insert!)))
                                   (sweeps)))]
      (log/debugf "Inserted %d missing statuses" inserted)
      (when (pos? inserted)
        (task.dependency/trigger-dependency-job!)
        (task.analysis-finding/trigger-analysis-finding-job!)
        (task.result-metadata/trigger-result-metadata-job!))))
  (when (premium-features/has-feature? :remote-sync)
    (let [inserted (reduce + (for [model (remote-sync/exported-models)]
                               (sweep-batches! #(dependencies.db/synced-ids-without-remote-sync-object model %1 %2)
                                               #(models.remote-sync-object/insert-remote-sync-objects! model (set %)))))]
      (log/debugf "Inserted %d missing remote sync objects" inserted)
      (when (pos? inserted)
        (task.remote-sync-object/trigger-remote-sync-object-job!))))
  nil)

(mu/defn delete-orphaned-statuses! :- :nil
  "Delete the statuses and dependencies of deleted entities, and the RemoteSyncObjects of deleted rows, of rows that
  remote sync no longer syncs and of models that it no longer exports."
  []
  (when (premium-features/has-feature? :dependencies)
    (let [deleted (reduce + (keep (fn [{:keys [deleted delete!]}] (some-> deleted (sweep-batches! delete!)))
                                  (sweeps)))]
      (log/debugf "Deleted the statuses of %d deleted entities" deleted)))
  (when (premium-features/has-feature? :remote-sync)
    (let [models (remote-sync/exported-models)]
      (models.remote-sync-object/delete-unexported-remote-sync-objects! models)
      (doseq [model models
              :let  [ids      (dependencies.db/remote-sync-object-entity-ids model)
                     synced   (dependencies.db/synced-remote-sync-object-ids model (set ids))
                     unsynced (into [] (remove synced) ids)]
              :when (seq unsynced)]
        (models.remote-sync-object/delete-remote-sync-objects! model unsynced))))
  nil)

(task/defjob InsertMissingDependencyStatuses
  "Insert, in each remote sync worktree, the missing statuses of the entities that each job processes and the missing
  RemoteSyncObjects of the synced rows, and trigger the jobs that process what was inserted."
  {:saved-class    "metabase_enterprise.dependencies.task.status_sweep.InsertMissingDependencyStatuses"
   :concurrent?    false
   :worktree-scope :each}
  [_]
  (insert-missing-statuses!))

(task/defjob DeleteOrphanedDependencyStatuses
  "Delete, in each remote sync worktree, the statuses and dependencies of deleted entities, and the RemoteSyncObjects
  of deleted rows, of rows that remote sync no longer syncs and of models that it no longer exports."
  {:saved-class    "metabase_enterprise.dependencies.task.status_sweep.DeleteOrphanedDependencyStatuses"
   :concurrent?    false
   :worktree-scope :each}
  [_]
  (delete-orphaned-statuses!))

(defmethod task/init! ::InsertMissingDependencyStatuses [_]
  (task/schedule-task!
   (jobs/build
    (jobs/of-type InsertMissingDependencyStatuses)
    (jobs/with-identity (jobs/key "metabase.dependencies.task.insert-missing-statuses.job")))
   (triggers/build
    (triggers/with-identity (triggers/key "metabase.dependencies.task.insert-missing-statuses.trigger"))
    (triggers/start-now)
    (triggers/with-schedule (cron/cron-schedule (u.cron/randomized-cron-string 1))))))

(defmethod task/init! ::DeleteOrphanedDependencyStatuses [_]
  (task/schedule-task!
   (jobs/build
    (jobs/of-type DeleteOrphanedDependencyStatuses)
    (jobs/with-identity (jobs/key "metabase.dependencies.task.delete-orphaned-statuses.job")))
   (triggers/build
    (triggers/with-identity (triggers/key "metabase.dependencies.task.delete-orphaned-statuses.trigger"))
    (triggers/start-now)
    (triggers/with-schedule (cron/cron-schedule (u.cron/randomized-cron-string 24))))))
