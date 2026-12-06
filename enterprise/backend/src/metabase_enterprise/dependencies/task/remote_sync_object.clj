(ns metabase-enterprise.dependencies.task.remote-sync-object
  "Implements a task that keeps the RemoteSyncObjects of the rows remote sync syncs current, see
  [[metabase-enterprise.dependencies.remote-sync-object]]."
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase-enterprise.dependencies.models.remote-sync-object :as models.remote-sync-object]
   [metabase-enterprise.dependencies.remote-sync-object :as deps.remote-sync-object]
   [metabase-enterprise.dependencies.schema :as dependencies.schema]
   [metabase-enterprise.dependencies.settings :as deps.settings]
   [metabase-enterprise.dependencies.task.result-metadata :as task.result-metadata]
   [metabase-enterprise.dependencies.task.util :as task.util]
   [metabase.cloud-migration.core :as cloud-migration]
   [metabase.premium-features.core :as premium-features]
   [metabase.task.core :as task]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import (org.quartz JobExecutionContext)))

(set! *warn-on-reflection* true)

(declare ^:private job)

(mu/defn- sync-remote-sync-objects! :- :nil
  "Delete the RemoteSyncObjects of the rows remote sync no longer syncs, and insert one for each row it syncs that has
  none."
  []
  (when (premium-features/has-feature? :remote-sync)
    (deps.remote-sync-object/sync-remote-sync-objects!))
  nil)

(mu/defn- run-batch! :- [:maybe ms/PositiveInt]
  "Export a batch of stale rows, returning when to run again: a second from now when it took any, or nil."
  [_opts :- ::dependencies.schema/job-opts]
  (when (premium-features/has-feature? :remote-sync)
    (let [taken (deps.remote-sync-object/export-remote-sync-objects! (deps.settings/dependency-remote-sync-object-batch-size))]
      (when (pos? taken)
        (log/debug "Processed" taken "remote sync objects")
        1))))

(task/defjob UpdateRemoteSyncObjects
  "Export the rows remote sync syncs whose RemoteSyncObject counts a write or was exported by another version, and
  delete those of other rows."
  {:saved-class    "metabase_enterprise.dependencies.task.remote_sync_object.UpdateRemoteSyncObjects"
   :concurrent?    false
   :worktree-scope :each}
  [ctx]
  (log/debug "Executing UpdateRemoteSyncObjects job...")
  (task.util/run-and-reschedule! (.getScheduler ^JobExecutionContext ctx) job))

(def ^:private job
  {:job-type         UpdateRemoteSyncObjects
   :job-key          "metabase.dependencies.task.remote-sync-object.job"
   :trigger-key      "metabase.dependencies.task.remote-sync-object.trigger"
   :job-name         "Update Remote Sync Objects"
   :batch-size       deps.settings/dependency-remote-sync-object-batch-size
   :delay-minutes    deps.settings/dependency-remote-sync-object-delay-minutes
   :variance-minutes deps.settings/dependency-remote-sync-object-variance-minutes
   :sync!            #'sync-remote-sync-objects!
   :run-batch!       #'run-batch!})

(mu/defn in-place-job :- ::task.util/in-place-job
  "The UpdateRemoteSyncObjects job, to run in place rather than on its schedule."
  []
  (task.util/in-place-job job {}))

(mu/defn trigger-remote-sync-object-job! :- :nil
  "Trigger the UpdateRemoteSyncObjects job, unless a MB_DEPENDENCY_REMOTE_SYNC_OBJECT_BATCH_SIZE that isn't positive disables it."
  []
  (task.util/trigger-run! job)
  nil)

(mu/defn drain! :- :nil
  "Run the result metadata job, whose writes of cards change their YAML, and the UpdateRemoteSyncObjects job until
  neither has work left, one is disabled or the drain's time limit passed, leaving the rows still stale to
  [[deps.remote-sync-object/remote-sync-objects]], which exports them in place, unless Metabase is in read-only mode,
  where their writes can't run."
  []
  (when-not (cloud-migration/read-only-mode)
    (task.util/drain! [(task.result-metadata/in-place-job {}) (in-place-job)]))
  nil)

(defmethod task/init! ::UpdateRemoteSyncObjects [_]
  (task.util/init-job! job))

(defn- refresh!
  "Mark every RemoteSyncObject of every worktree stale and trigger the UpdateRemoteSyncObjects job, when remote sync is on."
  []
  (when (premium-features/has-feature? :remote-sync)
    (log/debug "Marking every RemoteSyncObject stale for the daily refresh")
    (models.remote-sync-object/mark-all-remote-sync-objects-stale!)
    (trigger-remote-sync-object-job!)))

(task/defjob RefreshRemoteSyncObjects
  "Export every row again once a day, which corrects a YAML that no write marked, such as one naming a User by an old
  email."
  {:saved-class    "metabase_enterprise.dependencies.task.remote_sync_object.RefreshRemoteSyncObjects"
   :concurrent?    false
   :worktree-scope :main}
  [_]
  (refresh!))

(defmethod task/init! ::RefreshRemoteSyncObjects [_]
  (task/schedule-task!
   (jobs/build
    (jobs/of-type RefreshRemoteSyncObjects)
    (jobs/with-identity (jobs/key "metabase.dependencies.task.remote-sync-object-refresh.job")))
   (triggers/build
    (triggers/with-identity (triggers/key "metabase.dependencies.task.remote-sync-object-refresh.trigger"))
    (triggers/start-now)
    (triggers/with-schedule (cron/cron-schedule (format "0 %d %d * * ? *" (rand-int 60) (rand-int 24)))))))
