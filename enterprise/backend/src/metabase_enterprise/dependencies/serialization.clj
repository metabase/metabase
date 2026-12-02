(ns metabase-enterprise.dependencies.serialization
  "Keeps the SerializedEntity of each row remote sync syncs current: a write marks stale the rows whose YAML it changes,
  and the serialized entity job exports them again."
  (:require
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.models.serialized-entity :as models.serialized-entity]
   [metabase-enterprise.dependencies.settings :as deps.settings]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Exporting ----------------------------------------------------

(defn- stored-columns
  "The columns the SerializedEntity of the exported `entity` stores: its YAML, the JSON of its resources by path, nil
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
  (when (models.serialized-entity/record-serialized-entity-failure! model id (deps.settings/dependency-max-failures))
    (log/warnf "Giving up on serializing %s %s until it changes" (name model) id)))

(defn- export-model!
  "Export up to `batch-size` pending rows of `model`, after deleting the SerializedEntities of the rows it no longer
  syncs, returning how many it took."
  [model batch-size]
  (let [unsynced (dependencies.db/unsynced-serialized-entity-ids model batch-size)
        statuses (models.serialized-entity/take-pending-serialized-entities! model batch-size)]
    (when (seq unsynced)
      (models.serialized-entity/delete-serialized-entities! model unsynced))
    (when (seq statuses)
      (let [stale   (into {} (map (juxt :entity_id :stale)) statuses)
            columns (into {}
                          (keep (fn [[id x]]
                                  (if (instance? Exception x)
                                    (record-failure! model id x)
                                    [id x])))
                          (export-columns model (dependencies.db/serialized-rows model (vec (keys stale)))))]
        (when (seq columns)
          (models.serialized-entity/store-serialized-entities! model columns stale))))
    (+ (count unsynced) (count statuses))))

(mu/defn export-serialized-entities! :- ms/IntGreaterThanOrEqualToZero
  "Export up to `batch-size` rows remote sync syncs whose SerializedEntity counts a write, is missing or was exported by
  another version, clearing each one's `stale` count unless a write raised it meanwhile, or counting its failure, and
  delete the SerializedEntities of the rows it no longer syncs, returning how many rows it took."
  [batch-size :- ms/PositiveInt]
  (let [models (remote-sync/exported-models)]
    (models.serialized-entity/delete-unexported-serialized-entities! models)
    (reduce (fn [taken model]
              (if (< taken batch-size)
                (+ taken (export-model! model (- batch-size taken)))
                (reduced taken)))
            0
            models)))

(defn- decode-paths
  "The map by path the JSON `json` of a SerializedEntity holds, empty for nil."
  [json]
  (or (some-> json json/decode) {}))

(def ^:private Contents
  "The YAML of an entity and its resources by path, nil for each one its YAML names but it lacks."
  [:map {:closed true}
   [:yaml      :string]
   [:resources [:map-of :string [:maybe :string]]]])

(mu/defn synced-serialized-entities :- [:sequential [:map {:closed true}
                                                     [:row               :map]
                                                     [:blob-id           :string]
                                                     [:resource-blob-ids [:map-of :string [:maybe :string]]]
                                                     [:yaml              {:optional true} :string]
                                                     [:resources         {:optional true} [:map-of :string [:maybe :string]]]]]
  "Each row of `model` that remote sync syncs, in primary key order, with its primary key and `columns`, and the git
  blob ids of the YAML and of the resources by path, nil for each one its YAML names but it lacks, of its entity, read
  from its SerializedEntity when it is current, and exported here otherwise, with the YAML and resources too, throwing
  when that fails."
  [model   :- :keyword
   columns :- [:sequential :keyword]]
  (let [pk       (first (t2/primary-keys model))
        rows     (dependencies.db/synced-serialized-entities model columns models.serialized-entity/current-version)
        missing  (into [] (comp (remove :serialized_blob_id) (map #(get % pk))) rows)
        exported (when (seq missing)
                   (update-vals (export-columns model (dependencies.db/serialized-rows model missing))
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

(mu/defn serialized-contents :- [:map-of ms/PositiveInt Contents]
  "The YAML and resources of the entities of the rows of `model` that `id->blob-ids` maps from their id to the
  `{:blob-id :resource-blob-ids}` [[synced-serialized-entities]] gave them, read from their SerializedEntities, throwing
  when one was exported again since."
  [model       :- :keyword
   id->blob-ids :- [:map-of ms/PositiveInt [:map {:closed true}
                                            [:blob-id           :string]
                                            [:resource-blob-ids [:map-of :string [:maybe :string]]]]]]
  (into {}
        (map (fn [{:keys [entity_id] :as row}]
               (when-not (= (get id->blob-ids entity_id)
                            {:blob-id (:blob_id row) :resource-blob-ids (decode-paths (:resource_blob_ids row))})
                 (throw (ex-info (tru "The serialized {0} {1} changed while remote sync read it. Try again."
                                      (name model) entity_id)
                                 {:model model :id entity_id})))
               [entity_id {:yaml (:yaml row) :resources (decode-paths (:resources row))}]))
        (dependencies.db/serialized-entity-contents model (vec (keys id->blob-ids)))))

;;; -------------------------------------------------- Marking -----------------------------------------------------

(def ^:private reference-columns
  "The columns that exports refer to a row by, by model, which the app can change: a change of any changes the YAML of
  every row that refers to the row. The app never changes the names of Tables and Fields, which sync matches by name."
  {:model/Database #{:name}
   :model/User     #{:email}})

(defn- child-parents
  "The map from each model whose rows export nested in the entities of another model, at any depth, to the
  `{:model :key}` of its parent."
  []
  (loop [pending (remote-sync/exported-models) parents {}]
    (if-let [model (first pending)]
      (let [children (remove parents (vals (serialization/children model)))]
        (recur (into (rest pending) children)
               (into parents (map (juxt identity serialization/parent)) children)))
      parents)))

(mu/defn marked-events :- [:sequential :map]
  "Those of the row `events` that can change the YAML of a row remote sync syncs."
  [events :- [:sequential :map]]
  (let [models (-> (set (remote-sync/exported-models))
                   (into (keys (child-parents)))
                   (into (keys reference-columns)))]
    (filterv (comp models :model) events)))

(defn- marks-all?
  "Whether the row `event` changes a name that exports refer to, which makes every SerializedEntity stale."
  [{:keys [model operation] :as event}]
  (when-let [columns (reference-columns model)]
    (or (= :delete operation)
        (and (= :update operation) (boolean (some (:changed event) columns))))))

(defn- owner-ids
  "The map from each exported model to the ids of its rows that `rows`, a map from model to the ids of rows of an
  exported or child model, are or belong to, reading the parents of the rows of child models a level at a time."
  [parents rows]
  (loop [rows rows owners {}]
    (if (empty? rows)
      owners
      (let [{nested true own false} (group-by (comp boolean parents key) rows)]
        (recur (apply merge-with into {}
                      (for [[model ids] nested
                            :let        [{parent :model column :key} (parents model)]]
                        {parent (into #{} (remove nil?) (vals (dependencies.db/column-values model column (vec ids))))}))
               (merge-with into owners (into {} own)))))))

(mu/defn mark-events!
  "Mark stale the SerializedEntities whose YAML the row `events`, those [[marked-events]] keeps, change, with a number
  of statements that does not grow with the events."
  [events :- [:sequential :map]]
  (if (some marks-all? events)
    (models.serialized-entity/mark-all-serialized-entities-stale!)
    (let [parents  (child-parents)
          exported (set (remote-sync/exported-models))
          own      (fn [{:keys [model operation object previous-object]}]
                     (cond
                       (and (exported model) (= :update operation))
                       [[model (:id object)]]

                       (parents model)
                       (let [{parent :model column :key} (parents model)]
                         (for [row   [previous-object object]
                               :let  [id (get row column)]
                               :when id]
                           [parent id]))))
          rows     (reduce (fn [acc [model id]] (update acc model (fnil conj #{}) id)) {} (mapcat own events))]
      (when (seq rows)
        (models.serialized-entity/mark-serialized-entities-stale! (owner-ids parents rows))))))
