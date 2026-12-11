(ns metabase.sync.task.sync-database
  "Tasks that sync metadata and analyze one Database on request; as Quartz jobs each has one run at a time per Database
  across the cluster."
  (:require
   [clojurewerkz.quartzite.conversion :as qc]
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.simple :as simple]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.db :as sync.db]
   [metabase.sync.schema :as sync.schema]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.task.core :as task]
   [metabase.util.malli :as mu]
   [metabase.util.quick-task :as quick-task])
  (:import
   (org.quartz JobDetail)))

(set! *warn-on-reflection* true)

(defn- should-analyze?
  "Whether a manual sync of `database-id` with `scan` (`:schema`, `:full`, or nil) should also run Stage 1B analysis.
  When `scan` is omitted, honors the Database's `:is_full_sync` flag so Databases registered with `is_full_sync: false`
  complete Stage 1A structural sync without firing row-sampling queries."
  [database-id scan]
  (case (some-> scan keyword)
    :schema false
    :full   true
    (not (false? (:is_full_sync (sync.db/database database-id))))))

(defn- sync-database!
  "Sync metadata and optionally analyze the Database with `database-id`."
  ([database-id]
   (sync-database! database-id nil))
  ([database-id scan]
   (sync-metadata/sync-db-metadata-explicit! database-id)
   (when (should-analyze? database-id scan)
     (analyze/analyze-db-explicit! database-id))))

(task/defjob SyncDatabase
  "Sync and optionally analyze one Database under the timeout of quick tasks, and throw what the sync throws so that
  Quartz records a failed run."
  {:saved-class "metabase.sync.task.sync_database.SyncDatabase"
   :concurrent? false
   :worktree-scope :main}
  [job-context]
  (let [job-data    (qc/from-job-data job-context)
        database-id (get job-data "id")
        scan        (some-> (get job-data "scan") keyword)]
    (some-> (quick-task/run-with-timeout! #(try
                                             (sync-database! database-id scan)
                                             nil
                                             (catch Exception e
                                               e)))
            throw)))

(task/defjob AnalyzeDatabase
  "Run Stage 1B analysis (engine internals, plus fingerprinting and classification unless `scan_rows` is false) on one
  Database under the timeout of quick tasks."
  {:saved-class "metabase.sync.task.sync_database.AnalyzeDatabase"
   :concurrent? false
   :worktree-scope :main}
  [job-context]
  (let [job-data    (qc/from-job-data job-context)
        database-id (get job-data "id")
        scan-rows?  (not (false? (get job-data "scan_rows")))]
    (some-> (quick-task/run-with-timeout! #(try
                                             (if scan-rows?
                                               (analyze/analyze-db-explicit! database-id)
                                               (analyze/analyze-internals-db-explicit! database-id))
                                             nil
                                             (catch Exception e
                                               e)))
            throw)))

(defn- job
  "The job that syncs the Database with `database-id`, with a key of its own so that each Database has one run at a
  time, and one name in metrics for all Databases."
  ^JobDetail [database-id scan]
  (jobs/build
   (jobs/with-description (format "Sync Database %d" database-id))
   (jobs/of-type SyncDatabase)
   (jobs/using-job-data (cond-> {"id"                      database-id
                                 task/metrics-job-name-key "metabase.task.sync-database.job"}
                          scan (assoc "scan" (name scan))))
   (jobs/with-identity (jobs/key (format "metabase.task.sync-database.job.%d" database-id)))))

(defn- trigger
  "A one-shot trigger of the job that syncs the Database with `database-id`, with the same key for every request, that
  ignores misfires so that it fires as soon as a thread is free however long it waited."
  [database-id scan]
  (triggers/build
   (triggers/with-description (format "Sync Database %d" database-id))
   (triggers/with-identity (triggers/key (format "metabase.task.sync-database.trigger.%d" database-id)))
   (triggers/for-job (.getKey (job database-id scan)))
   (triggers/start-now)
   (triggers/with-schedule
    (simple/schedule
     (simple/with-misfire-handling-instruction-ignore-misfires)))))

(defn- analyze-job
  "The job that runs Stage 1B analysis on the Database with `database-id`."
  ^JobDetail [database-id scan-rows?]
  (jobs/build
   (jobs/with-description (format "Analyze Database %d" database-id))
   (jobs/of-type AnalyzeDatabase)
   (jobs/using-job-data {"id"                      database-id
                         "scan_rows"               (boolean scan-rows?)
                         task/metrics-job-name-key "metabase.task.analyze-database.job"})
   (jobs/with-identity (jobs/key (format "metabase.task.analyze-database.job.%d" database-id)))))

(defn- analyze-trigger
  "A one-shot trigger of the job that analyzes the Database with `database-id`."
  [database-id scan-rows?]
  (triggers/build
   (triggers/with-description (format "Analyze Database %d" database-id))
   (triggers/with-identity (triggers/key (format "metabase.task.analyze-database.trigger.%d" database-id)))
   (triggers/for-job (.getKey (analyze-job database-id scan-rows?)))
   (triggers/start-now)
   (triggers/with-schedule
    (simple/schedule
     (simple/with-misfire-handling-instruction-ignore-misfires)))))

(mu/defn schedule-database-sync!
  "Request a sync (and analysis unless `:scan` is `:schema` or the Database has `:is_full_sync` false) of the Database
  with `database-id`, replacing a waiting request for that Database when this node has a running scheduler and queued on
  the quick-task executor of this node otherwise."
  ([database-id :- ::lib.schema.id/database]
   (schedule-database-sync! database-id nil))
  ([database-id      :- ::lib.schema.id/database
    {:keys [scan]}   :- ::sync.schema/sync-database-options]
   (or (task/schedule-once! (job database-id scan) (trigger database-id scan))
       (quick-task/submit-task! #(sync-database! database-id scan)))))

(mu/defn schedule-database-analyze!
  "Request an asynchronous Stage 1B analysis (`analyze-db-explicit!`, or `analyze-internals-db-explicit!` when
  `:scan-rows` is false) of the Database with `database-id`."
  ([database-id :- ::lib.schema.id/database]
   (schedule-database-analyze! database-id nil))
  ([database-id         :- ::lib.schema.id/database
    {:keys [scan-rows]} :- ::sync.schema/analyze-database-options]
   (let [scan-rows? (not (false? scan-rows))]
     (or (task/schedule-once! (analyze-job database-id scan-rows?) (analyze-trigger database-id scan-rows?))
         (quick-task/submit-task! #(if scan-rows?
                                     (analyze/analyze-db-explicit! database-id)
                                     (analyze/analyze-internals-db-explicit! database-id)))))))
