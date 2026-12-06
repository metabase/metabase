(ns metabase-enterprise.dependencies.remote-sync-object
  "Keeps the RemoteSyncObject of each row remote sync syncs current: a write marks stale the rows whose YAML it changes,
  and the remote sync object job exports them again."
  (:require
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.models.dependency :as models.dependency]
   [metabase-enterprise.dependencies.models.remote-sync-object :as models.remote-sync-object]
   [metabase-enterprise.dependencies.settings :as deps.settings]
   [metabase-enterprise.dependencies.task.util :as task.util]
   [metabase.dependencies.core :as dependencies]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Exporting ----------------------------------------------------

(defn- stored-columns
  "The columns the RemoteSyncObject of the exported `entity` stores: its YAML, the JSON of its resources by path, nil
  for each one its YAML names but it lacks, the JSON of their git blob ids, and the git blob id of its YAML."
  [entity]
  (let [yaml      (serialization/entity-yaml entity)
        resources (merge (zipmap (serialization/resource-paths entity) (repeat nil)) (:serdes/resources entity))]
    {:yaml         yaml
     :resources    (some-> (not-empty resources) json/encode)
     :resource_blob_ids (some-> (not-empty resources) (update-vals #(some-> % serialization/blob-id)) json/encode)
     :blob_id      (serialization/blob-id yaml)}))

(defn- export-columns
  "The map from each id of `id->row`, rows of `model` by id, to the [[stored-columns]] of its entity or the exception
  that failed it, exporting the rows together, or one at a time when that fails."
  [model id->row]
  (let [export (fn [id->row]
                 (zipmap (keys id->row)
                         (map #(cond-> % (not (instance? Exception %)) stored-columns)
                              (serialization/export-batch model (vec (vals id->row))))))]
    (try
      (export id->row)
      (catch Exception _
        (into {} (map (fn [[id row]]
                        (try
                          (export {id row})
                          (catch Exception e
                            {id e}))))
              id->row)))))

(defn- record-failure!
  "Count the failure `e` to export the row of `model` with `id`."
  [model id ^Exception e]
  (dependencies.db/throw-unless-app-db-reachable! e)
  (log/warnf "Failed to serialize %s %s: %s" (name model) id (ex-message e))
  (when (models.remote-sync-object/record-remote-sync-object-failure! model id (deps.settings/dependency-max-failures))
    (log/warnf "Giving up on serializing %s %s until it changes" (name model) id)))

(defn- store!
  "Store the exported `columns` of the rows of `model` by id, clearing their `stale` counts, together, or one at a time
  when that fails, counting the failure of each row the app DB refuses."
  [model columns stale]
  (try
    (models.remote-sync-object/store-remote-sync-objects! model columns stale)
    (catch Exception _
      (doseq [[id row-columns] columns]
        (try
          (models.remote-sync-object/store-remote-sync-objects! model {id row-columns} stale)
          (catch Exception e
            (record-failure! model id e)))))))

(defn- export-model!
  "Export the rows of `model` whose pending `statuses` the job took, deleting the RemoteSyncObjects of those that are
  gone, returning how many statuses it took."
  [model statuses]
  (let [stale   (into {} (map (juxt :entity_id :stale)) statuses)
        rows    (dependencies.db/remote-sync-object-export-rows model (vec (keys stale)))
        columns (into {}
                      (keep (fn [[id x]]
                              (if (instance? Exception x)
                                (record-failure! model id x)
                                [id x])))
                      (when (seq rows)
                        (export-columns model rows)))]
    (models.remote-sync-object/delete-remote-sync-objects!
     (task.util/status-entities (remove (comp rows :entity_id) statuses)))
    (when (seq columns)
      (store! model columns stale))
    (count statuses)))

(mu/defn sync-remote-sync-objects! :- :nil
  "Delete the RemoteSyncObjects of the rows remote sync no longer syncs, and insert one for each row it syncs without
  one, which writes without a lifecycle event leave behind."
  []
  (models.remote-sync-object/sync-remote-sync-objects! (remote-sync/exported-models)))

(mu/defn export-remote-sync-objects! :- ms/IntGreaterThanOrEqualToZero
  "Export up to `batch-size` rows remote sync syncs whose RemoteSyncObject counts a write or was exported by another
  version, clearing each one's `stale` count unless a write raised it meanwhile, or counting its failure, and delete
  the RemoteSyncObjects it takes of rows that are gone or of models remote sync no longer exports, returning how many
  it took."
  [batch-size :- ms/PositiveInt]
  (let [statuses (dependencies.db/pending-remote-sync-objects models.remote-sync-object/current-version batch-size)
        models   (remote-sync/exported-models)
        pending  (group-by :entity_type statuses)
        others   (mapcat val (apply dissoc pending models))]
    (models.remote-sync-object/delete-remote-sync-objects! (task.util/status-entities others))
    (reduce + (count others) (for [model models
                                   :let  [statuses (get pending model)]
                                   :when (seq statuses)]
                               (export-model! model statuses)))))

(defn- decode-paths
  "The map by path the JSON `json` of a RemoteSyncObject holds, empty for nil."
  [json]
  (or (some-> json json/decode) {}))

(def ^:private Contents
  "The YAML of an entity and its resources by path, nil for each one its YAML names but it lacks."
  [:map {:closed true}
   [:yaml      :string]
   [:resources [:map-of :string [:maybe :string]]]])

(mu/defn remote-sync-objects :- [:sequential [:map {:closed true}
                                              [:row               :map]
                                              [:blob-id           :string]
                                              [:resource-blob-ids [:map-of :string [:maybe :string]]]
                                              [:yaml              {:optional true} :string]
                                              [:resources         {:optional true} [:map-of :string [:maybe :string]]]]]
  "The `{:row :blob-id :resource-blob-ids}` of each row of `model` that remote sync syncs, in primary key order: the row
  with its primary key and `columns`, and the git blob ids of its YAML and of its resources by path, nil for a missing
  one, from its current RemoteSyncObject, or else from an export here, which also gives `:yaml` and `:resources`."
  [model   :- :keyword
   columns :- [:sequential :keyword]]
  (let [pk       (first (t2/primary-keys model))
        rows     (dependencies.db/synced-remote-sync-objects model columns models.remote-sync-object/current-version)
        missing  (into [] (comp (remove :serialized_blob_id) (map #(get % pk))) rows)
        exported (when (seq missing)
                   (update-vals (export-columns model (dependencies.db/remote-sync-object-export-rows model missing))
                                #(if (instance? Exception %) (throw %) %)))]
    (mapv (fn [row]
            (let [entity-row (dissoc row :serialized_blob_id :serialized_resource_blob_ids)]
              (if-let [{:keys [yaml resources resource_blob_ids blob_id]} (get exported (get row pk))]
                {:row               entity-row
                 :blob-id           blob_id
                 :resource-blob-ids (decode-paths resource_blob_ids)
                 :yaml              yaml
                 :resources         (decode-paths resources)}
                {:row               entity-row
                 :blob-id           (:serialized_blob_id row)
                 :resource-blob-ids (decode-paths (:serialized_resource_blob_ids row))})))
          rows)))

(defn changed-exception?
  "Whether `e` is the exception [[remote-sync-object-contents]] throws when a row changed since its blob ids were read."
  [e]
  (boolean (::changed (ex-data e))))

(mu/defn remote-sync-object-contents :- [:map-of ms/PositiveInt Contents]
  "The `{:yaml :resources}` of the rows of `model` by id, read from their RemoteSyncObjects; when a RemoteSyncObject is
  gone or no longer has the `{:blob-id :resource-blob-ids}` that `id->blob-ids` gives it, as after the job exported it
  again, it throws an exception that [[changed-exception?]] recognizes."
  [model        :- :keyword
   id->blob-ids :- [:map-of ms/PositiveInt [:map {:closed true}
                                            [:blob-id           :string]
                                            [:resource-blob-ids [:map-of :string [:maybe :string]]]]]]
  (let [rows (u/index-by :entity_id (dependencies.db/remote-sync-object-contents model (vec (keys id->blob-ids))))]
    (into {}
          (map (fn [[id blob-ids]]
                 (let [row (get rows id)]
                   (when-not (and row (= blob-ids {:blob-id           (:blob_id row)
                                                   :resource-blob-ids (decode-paths (:resource_blob_ids row))}))
                     (throw (ex-info (tru "The serialized {0} {1} changed while remote sync read it. Try again."
                                          (name model) id)
                                     {:model model :id id ::changed true})))
                   [id {:yaml (:yaml row) :resources (decode-paths (:resources row))}])))
          id->blob-ids)))

;;; -------------------------------------------------- Marking -----------------------------------------------------

(def ^:private reference-columns
  "The columns that exports refer to a row by, by model, whose change marks every RemoteSyncObject stale: the rows that
  refer to a Database are not in the dependency graph, and a User's email changes no YAML until the daily refresh."
  {:model/Database #{:name}})

(def ^:private dependent-columns
  "The columns that exports refer to a row of the dependency graph by, by model, whose change marks the rows that
  depend on it, as its delete does."
  {:model/Table #{:name :schema}})

(defn- dependency-node
  "The `[entity-type id]` of the row of the `event` when it changes what the rows depending on it in the dependency
  graph export, its delete or the change of a column [[dependent-columns]] holds, or nil."
  [{:keys [model operation object previous-object] :as event}]
  (when-let [entity-type (dependencies/model-type model)]
    (case operation
      :delete [entity-type (:id previous-object)]
      :update (when (some (:changed event) (dependent-columns model)) [entity-type (:id object)])
      nil)))

(defn- child-parents
  "The map from each model whose rows export nested in the entities of another model, at any depth, to the
  `{:model :key}` of its parent."
  []
  (loop [pending (remote-sync/exported-models) model-parents {}]
    (if-let [model (first pending)]
      (let [children (remove model-parents (vals (serialization/children model)))]
        (recur (into (rest pending) children)
               (into model-parents (map (juxt identity serialization/parent)) children)))
      model-parents)))

(defn- fk-columns
  "The map from each referenced model to the `[model column]` pairs, of exported models and of the child models of
  `model-parents`, whose column holds its ids, the rows that a delete of its rows can delete or change."
  [model-parents]
  (u/group-by (comp :fk peek) pop conj []
              (for [model               (concat (remote-sync/exported-models) (keys model-parents))
                    [column transform] (serialization/transforms model)
                    :when               (:fk transform)]
                [model column transform])))

(mu/defn marked-events :- [:sequential :map]
  "Those of the row `events` that can change the YAML of a row remote sync syncs."
  [events :- [:sequential :map]]
  (let [model-parents (child-parents)
        models        (-> (set (remote-sync/exported-models))
                          (into (keys model-parents))
                          (into (keys reference-columns)))
        referenced    (set (keys (fk-columns model-parents)))]
    (filterv (fn [{:keys [model operation] :as event}]
               (or (models model)
                   (and (= :delete operation) (referenced model))
                   (some? (dependency-node event))))
             events)))

(defn- marks-all?
  "Whether the row `event` changes a name that exports refer to, which makes every RemoteSyncObject stale."
  [{:keys [model operation] :as event}]
  (when-let [columns (reference-columns model)]
    (or (= :delete operation)
        (and (= :update operation) (boolean (some (:changed event) columns))))))

(defn- owner-ids
  "The map from each exported model to the ids of its rows that `rows`, a map from model to the ids of rows of an
  exported or child model, are or belong to, reading the parents of the rows of child models a level at a time."
  [model-parents rows]
  (loop [rows rows owners {}]
    (if (empty? rows)
      owners
      (let [{nested true own false} (group-by (comp boolean model-parents key) rows)]
        (recur (apply merge-with into {}
                      (for [[model ids] nested
                            :let        [{parent :model column :key} (model-parents model)]]
                        {parent (into #{} (remove nil?) (vals (dependencies.db/column-values model column (vec ids))))}))
               (merge-with into owners (into {} own)))))))

(mu/defn mark-events!
  "Mark stale the RemoteSyncObjects whose YAML the row `events`, those [[marked-events]] keeps, change: those of the
  exported rows they create, change or delete, which a created row gets and a deleted one loses, and of the rows whose
  child rows they write, then those whose own or child rows refer to the deleted rows, which the app DB deletes or
  changes with them, and those that depend on a deleted or renamed row in the dependency graph, or every one when an
  event changes a name that exports refer to, with a number of statements that does not grow with the events."
  [events :- [:sequential :map]]
  (let [model-parents (child-parents)
        exported      (set (remote-sync/exported-models))
        own           (fn [{:keys [model id object previous-object]}]
                        (cond
                          (exported model)
                          [[model id]]

                          (model-parents model)
                          (let [{parent :model column :key} (model-parents model)]
                            (for [row   [previous-object object]
                                  :let  [id (get row column)]
                                  :when id]
                              [parent id]))))
        rows          (if (some marks-all? events)
                        (do (models.remote-sync-object/mark-all-remote-sync-objects-stale!)
                            (mapcat own events))
                        (let [fks         (fk-columns model-parents)
                              deleted     (u/group-by :model (comp :id :previous-object) conj #{}
                                                      (filter #(= :delete (:operation %)) events))
                              fk-rows     (for [[model ids]        deleted
                                                [referrer column] (fks model)
                                                id                (dependencies.db/remote-sync-object-referencing-ids
                                                                   referrer column (vec ids))]
                                            [referrer id])
                              models      (into exported (keys model-parents))
                              type->model (dependencies/type->model)
                              dependents  (when-let [nodes (seq (keep dependency-node events))]
                                            (for [[entity-type id] (into #{}
                                                                         cat
                                                                         (vals (models.dependency/direct-dependents
                                                                                (vec nodes))))
                                                  :let             [model (type->model entity-type)]
                                                  :when            (models model)]
                                              [model id]))]
                          (concat (mapcat own events) fk-rows dependents)))
        model->ids    (u/group-by first second conj #{} rows)]
    (when (seq model->ids)
      (models.remote-sync-object/mark-remote-sync-objects-stale! (owner-ids model-parents model->ids)))))
