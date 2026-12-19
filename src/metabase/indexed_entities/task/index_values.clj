(ns metabase.indexed-entities.task.index-values
  (:require
   [clojure.set :as set]
   [clojurewerkz.quartzite.conversion :as qc]
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.app-db.core :as app-db]
   [metabase.driver :as driver]
   [metabase.indexed-entities.db :as indexed-entities.db]
   [metabase.indexed-entities.models.record-index :as model-index]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.task.core :as task]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.quick-task :as quick-task])
  (:import
   (java.util TimeZone)
   (org.quartz ObjectAlreadyExistsException)))

(set! *warn-on-reflection* true)

;; Possible values for the :state field on model index records:
#_#{"indexed" "initial" "error" "overflow"}

(defn- should-deindex?
  "Whether to unindex the the model indexing job.
  Will deindex if the model or record_index do not exist, if the model is no longer a model, or if archived."
  [model model-index]
  (or (nil? model) (nil? model-index)
      (not= (:type model) :model)
      (:archived model)))

(defn- indexed-field?
  "Whether the Field with `field-id` should have a RecordIndex: its search_indexed is on, and search can index the rows of
  its Table by it."
  [field-id]
  (and (contains? (indexed-entities.db/search-indexed-field-ids [field-id]) field-id)
       (contains? (model-index/indexable-field-ids [field-id]) field-id)))

(defn- refresh-index!
  "Refresh the index on a model or a Field. Delete the RecordIndex of a model that [[should-deindex?]] and of a Field
  that should no longer have one, and remove the indexing job of a RecordIndex that is gone."
  [model-index-id]
  (let [model-index (indexed-entities.db/model-index model-index-id)
        model       (when (:model_id model-index)
                      (indexed-entities.db/card (:model_id model-index)))]
    (cond
      (nil? model-index)                  (u/ignore-exceptions
                                            (model-index/remove-indexing-job {:id model-index-id}))
      (:field_id model-index)             (if (indexed-field? (:field_id model-index))
                                            (model-index/add-values! model-index)
                                            (u/ignore-exceptions
                                              (model-index/delete-model-indexes! [model-index-id])))
      (should-deindex? model model-index) (u/ignore-exceptions
                                            (model-index/delete-model-indexes! [model-index-id]))
      :else                               (model-index/add-values! model-index))))

(task/defjob ModelIndexRefresh
  "Refresh model indexed columns"
  {:saved-class "metabase.indexed_entities.task.index_values.ModelIndexRefresh"
   :concurrent? false
   :worktree-scope :main}
  [job-context]
  (let [{:strs [model-index-id]} (qc/from-job-data job-context)]
    (refresh-index! model-index-id)))

(def ^:private refresh-model-index-key
  "Job key string for refresh job. Call `(jobs/key refresh-model-index-key)` if you need the org.quartz.JobKey
  instance."
  "metabase.task.IndexValues.job")

(def ^:private refresh-job
  (jobs/build
   (jobs/with-description "Indexed Value Refresh task")
   (jobs/of-type ModelIndexRefresh)
   (jobs/with-identity (jobs/key refresh-model-index-key))
   (jobs/store-durably)))

(defn- refresh-trigger ^org.quartz.CronTrigger [model-index]
  (triggers/build
   (triggers/with-description (format "Refresh record index %d" (:id model-index)))
   (triggers/with-identity (model-index/trigger-key (:id model-index)))
   (triggers/using-job-data {"model-index-id" (u/the-id model-index)})
   (triggers/for-job (jobs/key refresh-model-index-key))
   (triggers/start-now)
   (triggers/with-schedule
    (cron/schedule
     (cron/cron-schedule (:schedule model-index))
     (cron/in-time-zone (TimeZone/getTimeZone (or (driver/report-timezone)
                                                  (qp.timezone/system-timezone-id)
                                                  "UTC")))
     (cron/with-misfire-handling-instruction-do-nothing)))))

(defn add-indexing-job
  "Public API to start indexing a model."
  [model-index]
  (let [trigger (refresh-trigger model-index)]
    (log/info (u/format-color :green "Scheduling indexing for model: %s" (:model_id model-index)))
    (try (task/add-trigger! trigger)
         (catch ObjectAlreadyExistsException _e
           (log/info (u/format-color :red "Index already present for model: %s" (:model_id model-index))))
         (catch Exception e
           (log/warnf "Error scheduling indexing for model: %s: %s" (:model_id model-index) (ex-message e))))))

(defn- recreate-missing-triggers!
  "Ensure all model indexes in the database have triggers in Quartz."
  []
  (try
    (let [existing-trigger-model-index-ids (try
                                             (->> (task/job-info refresh-model-index-key)
                                                  :triggers
                                                  (keep #(get-in % [:data "model-index-id"]))
                                                  set)
                                             (catch Exception e
                                               (log/warnf "Error fetching existing triggers from Quartz, will recreate all triggers: %s" (ex-message e))
                                               #{}))
          missing-trigger-model-indexes (if (seq existing-trigger-model-index-ids)
                                          (indexed-entities.db/model-indexes-except existing-trigger-model-index-ids)
                                          (indexed-entities.db/all-model-indexes))]
      (when (seq missing-trigger-model-indexes)
        (log/infof "Found %d model index(es) without triggers, recreating..."
                   (count missing-trigger-model-indexes))
        (doseq [model-index missing-trigger-model-indexes]
          (try
            (add-indexing-job model-index)
            (catch Exception e
              (log/errorf "Error re-adding indexing job for model-index: %d: %s" (:id model-index) (ex-message e)))))))
    (catch Exception e
      (log/errorf "Error during model index trigger recreation: %s" (ex-message e)))))

(defn- schedule-and-build!
  "Schedule the indexing of the RecordIndexes `model-indexes` and build them once, on another thread once the current
  transaction commits."
  [model-indexes]
  (app-db/do-after-commit
   (fn []
     (quick-task/submit-task!
      (fn []
        (run! add-indexing-job model-indexes)
        (run! model-index/add-values! model-indexes))))))

(defn reconcile-field-indexes!
  "Give a RecordIndex, made by the user with `user-id` when there is one, to each Field among `field-ids` and the
  search-indexed Fields of their Tables whose search_indexed is on and by which search can index the rows of its Table,
  and delete the RecordIndexes of the others, in the default worktree only, where the indexing jobs run. The new
  RecordIndexes are scheduled and built once the current transaction commits."
  [field-ids user-id]
  (when (and (seq field-ids) (not (app-db/non-default-worktree?)))
    (let [table-ids (into [] (comp (keep :table_id) (distinct))
                          (indexed-entities.db/fields-by-ids (vec (distinct field-ids))))
          field-ids (vec (into (set field-ids) (indexed-entities.db/search-indexed-field-ids-of-tables table-ids)))
          on        (set/intersection (indexed-entities.db/search-indexed-field-ids field-ids)
                                      (model-index/indexable-field-ids field-ids))
          existing  (indexed-entities.db/field-indexes field-ids)
          indexed   (into #{} (map :field_id) existing)
          stale     (into [] (comp (remove #(on (:field_id %))) (map :id)) existing)
          missing   (into [] (remove indexed) (sort on))]
      (when (seq stale)
        (model-index/delete-model-indexes! stale))
      (when (seq missing)
        (schedule-and-build! (model-index/create-field-indexes!
                              (mapv #(cond-> {:field_id %} user-id (assoc :creator_id user-id)) missing)))))))

(defn reconcile-table-field-indexes!
  "Reconcile the RecordIndexes of the search-indexed Fields of the Tables with `table-ids`, as
  [[reconcile-field-indexes!]] does."
  [table-ids user-id]
  (when (seq table-ids)
    (reconcile-field-indexes! (vec (indexed-entities.db/search-indexed-field-ids-of-tables table-ids)) user-id)))

(defn- reconcile-all-field-indexes!
  "Give a RecordIndex to every Field that should have one and delete the RecordIndexes of the other Fields."
  []
  (try
    (app-db/with-default-worktree-scope
      (reconcile-field-indexes! (into (vec (indexed-entities.db/all-search-indexed-field-ids))
                                      (map :field_id)
                                      (indexed-entities.db/all-field-indexes))
                                nil))
    (catch Exception e
      (log/errorf "Error reconciling the record indexes of fields: %s" (ex-message e)))))

(defn- job-init!
  []
  (task/add-job! refresh-job)
  (reconcile-all-field-indexes!)
  (recreate-missing-triggers!))

(defmethod task/init! ::ModelIndexValues
  [_]
  (job-init!))
