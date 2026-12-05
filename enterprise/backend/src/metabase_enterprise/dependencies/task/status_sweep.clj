(ns metabase-enterprise.dependencies.task.status-sweep
  "Implements the tasks that keep the statuses of the dependency jobs, and the RemoteSyncObjects of the remote sync
  object job, in step with writes that publish no lifecycle event: an hourly one inserting those of the entities that
  have none, and a daily one deleting those of the deleted entities, with their dependencies, and the RemoteSyncObjects
  of the rows remote sync no longer syncs."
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
  "How many entities one read or write of the sweep takes."
  1000)

(defn- sweeps
  "The sweeps of the statuses of each job and entity type it processes: `:deleted` reads up to a number of deleted
  entities with a status, which `:delete!` deletes, and `:missing` reads up to a number of entities without a status,
  which `:insert!` inserts."
  []
  (concat
   (for [entity-type (deps.calculation/computed-types)]
     {:deleted #(dependencies.db/dependency-deleted-entity-ids entity-type %)
      :delete! #(task.dependency/delete-deleted-entities! entity-type %)
      :missing #(dependencies.db/dependency-entity-ids-without-status entity-type %)
      :insert! #(models.dependency-status/insert-dependency-statuses! {entity-type (set %)})})
   (for [entity-type (deps.analysis-finding/analyzed-types)]
     {:deleted #(dependencies.db/analysis-finding-deleted-entity-ids entity-type %)
      :delete! #(models.analysis-finding-status/delete-analysis-finding-statuses! entity-type %)
      :missing #(dependencies.db/analysis-finding-entity-ids-without-status entity-type %)
      :insert! #(models.analysis-finding-status/insert-analysis-finding-statuses! {entity-type (set %)})})
   [{:deleted dependencies.db/result-metadata-deleted-card-ids
     :delete! models.result-metadata-status/delete-result-metadata-statuses!
     :missing dependencies.db/result-metadata-card-ids-without-status
     :insert! #(models.result-metadata-status/insert-result-metadata-statuses! (set %))}]))

(mu/defn- sweep-batches! :- nat-int?
  "Call `write!` with each batch of ids that `read` returns for [[batch-size]] until it returns none, returning how many
  ids there were."
  [read   :- fn?
   write! :- fn?]
  (loop [total 0]
    (let [ids (read batch-size)]
      (if (seq ids)
        (do (write! ids)
            (recur (+ total (count ids))))
        total))))

(mu/defn insert-missing-statuses! :- :nil
  "Insert the statuses of the entities without one, which an insert publishing no lifecycle event leaves, and the
  RemoteSyncObjects of the synced rows without one, which also a row that becomes synced without a write of its own
  leaves, triggering the jobs when it inserted any."
  []
  (when (premium-features/has-feature? :dependencies)
    (let [inserted (reduce + (map (fn [{:keys [missing insert!]}] (sweep-batches! missing insert!)) (sweeps)))]
      (log/debugf "Inserted %d missing statuses" inserted)
      (when (pos? inserted)
        (task.dependency/trigger-dependency-job!)
        (task.analysis-finding/trigger-analysis-finding-job!)
        (task.result-metadata/trigger-result-metadata-job!))))
  (when (premium-features/has-feature? :remote-sync)
    (let [inserted (reduce + (for [model (remote-sync/exported-models)]
                               (sweep-batches! #(dependencies.db/synced-ids-without-remote-sync-object model %)
                                               #(models.remote-sync-object/insert-remote-sync-objects! model (set %)))))]
      (log/debugf "Inserted %d missing remote sync objects" inserted)
      (when (pos? inserted)
        (task.remote-sync-object/trigger-remote-sync-object-job!))))
  nil)

(mu/defn delete-orphaned-statuses! :- :nil
  "Delete the statuses and dependencies of the deleted entities, which a delete publishing no lifecycle event leaves
  and the jobs never take when their statuses are neither pending nor given up on, and the RemoteSyncObjects of the
  rows remote sync no longer syncs or exports."
  []
  (when (premium-features/has-feature? :dependencies)
    (let [deleted (reduce + (map (fn [{:keys [deleted delete!]}] (sweep-batches! deleted delete!)) (sweeps)))]
      (log/debugf "Deleted the statuses of %d deleted entities" deleted)))
  (when (premium-features/has-feature? :remote-sync)
    (let [models (remote-sync/exported-models)]
      (models.remote-sync-object/delete-unexported-remote-sync-objects! models)
      (doseq [model models
              :let  [synced   (dependencies.db/synced-ids model)
                     unsynced (into [] (remove synced) (dependencies.db/remote-sync-object-entity-ids model))]
              :when (seq unsynced)]
        (models.remote-sync-object/delete-remote-sync-objects! model unsynced))))
  nil)

(task/defjob InsertMissingDependencyStatuses
  "Insert the statuses of the entities without one in each remote sync worktree, see [[insert-missing-statuses!]]."
  {:saved-class    "metabase_enterprise.dependencies.task.status_sweep.InsertMissingDependencyStatuses"
   :concurrent?    false
   :worktree-scope :each}
  [_]
  (insert-missing-statuses!))

(task/defjob DeleteOrphanedDependencyStatuses
  "Delete the statuses and dependencies of the deleted entities in each remote sync worktree, see
  [[delete-orphaned-statuses!]]."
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
