(ns metabase-enterprise.dependencies.serialization
  "Keeps the SerializedEntity of each row remote sync syncs current: a write marks stale the rows whose YAML it changes,
  and the serialized entity job exports them again."
  (:require
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.models.serialized-entity :as models.serialized-entity]
   [metabase-enterprise.dependencies.settings :as deps.settings]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security MessageDigest)
   (java.util HexFormat)))

(set! *warn-on-reflection* true)

(mu/defn blob-id :- :string
  "The id git gives a file with the content `content`: the SHA-1 of its header and its UTF-8 bytes."
  [content :- :string]
  (let [bytes  (.getBytes ^String content StandardCharsets/UTF_8)
        digest (MessageDigest/getInstance "SHA-1")]
    (.update digest (.getBytes (str "blob " (alength bytes) "\u0000") StandardCharsets/UTF_8))
    (.update digest bytes)
    (.formatHex (HexFormat/of) (.digest digest))))

;;; ------------------------------------------------- Exporting ----------------------------------------------------

(defn- exported-update
  "What the SerializedEntity of the exported `entity` stores."
  [entity]
  (let [yaml (ee.serialization/entity-yaml entity)]
    {:yaml      yaml
     :resources (some-> (not-empty (:serdes/resources entity)) json/encode)
     :blob_id   (blob-id yaml)}))

(defn- handle-failure!
  "Count the failure `e` to export the row of `model` with `id`, rethrowing an Error."
  [model id ^Throwable e]
  (dependencies.db/throw-unless-app-db-reachable! e)
  (log/warnf "Failed to serialize %s %s: %s" (name model) id (ex-message e))
  (when (dependencies.db/record-serialized-entity-failure! model id (deps.settings/dependency-max-failures))
    (log/warnf "Giving up on serializing %s %s until it changes" (name model) id))
  (when-not (instance? Exception e)
    (throw e)))

(defn- exported-rows
  "The map from each id of `id->row`, rows of `model` by id, to its exported entity or the exception that failed it,
  exported together, or one at a time when that fails."
  [model id->row]
  (let [export (fn [id->row] (zipmap (keys id->row) (serialization/export-batch model (vec (vals id->row)))))]
    (try
      (export id->row)
      (catch Exception _
        (into {} (map (fn [[id row]]
                        (try
                          (export {id row})
                          (catch Exception e
                            {id e}))))
              id->row)))))

(defn- export-model!
  "Export up to `batch-size` pending rows of `model`, after deleting the SerializedEntities of the rows it no longer
  syncs, returning how many it took."
  [model batch-size]
  (let [unsynced (dependencies.db/unsynced-serialized-entity-ids model batch-size)
        statuses (dependencies.db/take-pending-serialized-entities!
                  model batch-size models.serialized-entity/current-version)]
    (when (seq unsynced)
      (dependencies.db/delete-serialized-entities! model unsynced))
    (when (seq statuses)
      (let [stale   (into {} (map (juxt :entity_id :stale)) statuses)
            updates (into {}
                          (keep (fn [[id entity]]
                                  (try
                                    (when (instance? Throwable entity)
                                      (throw entity))
                                    [id (exported-update entity)]
                                    (catch Throwable e
                                      (handle-failure! model id e)
                                      nil))))
                          (exported-rows model (dependencies.db/serialized-rows model (vec (keys stale)))))]
        (when (seq updates)
          (dependencies.db/store-serialized-entities!
           model updates stale models.serialized-entity/current-version))))
    (+ (count unsynced) (count statuses))))

(mu/defn export-serialized-entities! :- ms/IntGreaterThanOrEqualToZero
  "Export up to `batch-size` rows remote sync syncs whose SerializedEntity counts a write, is missing or was exported by
  another version, clearing each one's `stale` count unless a write raised it meanwhile, or counting its failure, and
  delete the SerializedEntities of the rows it no longer syncs, returning how many rows it took."
  [batch-size :- ms/PositiveInt]
  (reduce (fn [taken model]
            (if (< taken batch-size)
              (+ taken (export-model! model (- batch-size taken)))
              (reduced taken)))
          0
          (remote-sync/exported-models)))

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
      (let [children (remove parents (vals (:children (serialization/spec-of model))))]
        (recur (into (rest pending) children)
               (into parents (map (fn [child] [child (select-keys (serialization/spec-of child) [:model :key])])) children)))
      parents)))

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

(mu/defn mark-events! :- :boolean
  "Mark stale the SerializedEntities whose YAML the row `events` of one lifecycle event change, with a number of
  statements that does not grow with the events, returning whether any of them is of a model the job exports."
  [events :- [:sequential :map]]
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
        relevant (filterv #(or (exported (:model %)) (parents (:model %)) (reference-columns (:model %))) events)]
    (if (some marks-all? relevant)
      (dependencies.db/mark-all-serialized-entities-stale!)
      (let [rows (reduce (fn [acc [model id]] (update acc model (fnil conj #{}) id)) {} (mapcat own relevant))]
        (when (seq rows)
          (dependencies.db/mark-serialized-entities-stale! (owner-ids parents rows)))))
    (boolean (some #(or (exported (:model %)) (parents (:model %))) relevant))))
