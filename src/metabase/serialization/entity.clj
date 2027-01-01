(ns metabase.serialization.entity
  "Rows of a model as entities and back, by its spec, and the model and ref of an entity.

  An entity's `:serdes/meta` names only its model, `[{:model \"Card\"}]`. Its ref, which other entities refer to it
  by, comes from its own keys: the exported values of its spec's identity columns, like the entity id of a Card, the
  name of a Database, or the `[db-name schema table-name]` of a Table."
  (:require
   [clojure.string :as str]
   [malli.util :as mut]
   [medley.core :as m]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.serialization.error :as serialization.error]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.malli.humanize :as mu.humanize]))

(set! *warn-on-reflection* true)

(defn meta-of
  "The `:serdes/meta` of an entity of `model`."
  [model]
  [{:model (name model)}])

(defn model-of
  "The model of `entity`, named by its `:serdes/meta`."
  [entity]
  (some->> entity :serdes/meta last :model (keyword "model")))

(declare entity-ref)

(defn external-keys
  "The keys an entity of `model` holds as serialization writes it: its `:serdes/meta`, the keys of the columns its spec
  copies or transforms, but the parent column a loader sets, and the keys its children nest under."
  [model]
  (let [parent-key (:key (serialization.spec/parent model))]
    (-> #{:serdes/meta}
        (into (serialization.spec/copy-columns model))
        (into (keep (fn [[k transform]]
                      (when-not (and (= k parent-key) (not (:export transform)))
                        (:as transform k))))
              (serialization.spec/transforms model))
        (into (keys (serialization.spec/children model))))))

(defn external-entity
  "`entity`, an entity of `model`, and its nested children with only their [[external-keys]], dropping the keys their
  specs do not read."
  [model entity]
  (reduce-kv (fn [entity k child-model]
               (cond-> entity
                 (sequential? (get entity k)) (update k (partial mapv #(cond->> % (map? %) (external-entity child-model))))))
             (select-keys entity (external-keys model))
             (serialization.spec/children model)))

(def ^:private with-optional-keys
  "`schema` with the keys `ks` optional, compiled once for each schema and keys."
  (memoize (fn [schema ks] (mut/optional-keys schema ks))))

(defn check-entity
  "`entity`, an entity of `model` as serialization writes it, normalized by the `:schema` of its spec and throwing when
  it still does not match, with the `unchecked-keys` the schema takes as optional."
  ([model entity]
   (check-entity model entity #{}))
  ([model entity unchecked-keys]
   (let [schema (cond-> (serialization.spec/schema model)
                  (seq unchecked-keys) (with-optional-keys (vec unchecked-keys)))]
     (try
       (lib/normalize schema entity {:throw? true})
       (catch Exception e
         (let [error (some-> (ex-data e) :error :explain mu.humanize/humanize)]
           (throw (serialization.error/schema-error
                   (format "Invalid %s %s: %s" (name model) (pr-str (entity-ref model entity))
                           (pr-str (or error (ex-message e))))
                   error
                   {:model model :id (entity-ref model entity)}
                   e))))))))

(defn validate-export
  "In dev and test, throws when `entity`, exported from a row of `model`, does not match the schema of its spec."
  [model entity]
  (when (or config/is-dev? config/is-test?)
    (check-entity model entity)
    nil))

(defn- transformed
  "The values of column `k` of the rows or entities `batch` transformed by `f`, a fn of `store`, the batch, the
  values and `opts`."
  [store batch k opts f]
  (let [values (mapv #(get % k) batch)
        result (vec (f store batch values opts))]
    (when-not (= (count values) (count result))
      (throw (ex-info (format "The transform of %s returned %d values for %d" k (count result) (count values))
                      {:key k})))
    result))

(defn- exported?
  "Whether the value `v` of the column `k` goes in an export: when it is neither nil nor its default in `defaults`."
  [defaults k v]
  (and (some? v) (not= v (get defaults k))))

(defn refused-child-keys
  "A function giving, for an entity or a row of `model`, the keys of the children of `model` whose `:when` refuses it.
  It reads the spec of `model` when it is built, so a caller builds it once for a batch."
  [model]
  (let [conditional (into {} (keep (fn [[k {applies? :when}]] (when applies? [k applies?])))
                          (:children (serialization.spec/spec model)))]
    (fn [entity]
      (into #{} (keep (fn [[k applies?]] (when-not (applies? entity) k))) conditional))))

(declare serialize-rows)

(defn- serialize-children
  "For each of `parents`, rows of `model` or nils, the vector of the exported rows of `child-model` whose parent it
  is, sorted by the `:order` of its parent, or by entity id; or nil for a nil."
  [model child-model store parents]
  (let [pk                    (serialization.spec/primary-key model)
        {k :key order :order} (serialization.spec/parent child-model)
        parent-pks            (into #{} (keep #(get % pk)) parents)
        children              (when (seq parent-pks)
                                (sort-by (or order :entity_id)
                                         (protocol/select-by-parent-pks store child-model parent-pks nil)))
        exported              (serialize-rows child-model store (vec children))
        by-parent             (group-by #(get (nth children %) k) (range (count children)))]
    (mapv (fn [row] (when row (mapv exported (get by-parent (get row pk))))) parents)))

(defn serialize-rows
  "The `rows` of `model` exported as entities by its spec, with their database ids resolved to references in `store`
  all at once, leaving out the columns that are nil or at their default, and with their children nested under the keys
  of its spec's `:children`, but those that are `:import-only?` and the [[refused-child-keys]] of the row."
  [model store rows]
  (let [defaults (serialization.spec/defaults model)
        refused  (mapv (refused-child-keys model) rows)
        columns  (concat (for [[k transform] (serialization.spec/transforms model)
                               :when (:export transform)]
                           [(:as transform k) (transformed store rows k {} (:export transform))])
                         (for [[k child-model] (serialization.spec/children model)
                               :when (not (:import-only? (serialization.spec/parent child-model)))
                               :let  [parents (mapv #(when-not (contains? %2 k) %1) rows refused)]]
                           [k (serialize-children model child-model store parents)]))
        exported (fn [i row]
                   (reduce (fn [entity [k values]]
                             (let [v (nth values i)]
                               (cond-> entity
                                 (exported? defaults k v) (assoc k v))))
                           (-> (into {} (filter (fn [[k v]] (exported? defaults k v))) (select-keys row (serialization.spec/copy-columns model)))
                               (assoc :serdes/meta (meta-of model)))
                           columns))]
    (vec (map-indexed exported rows))))

(defn without-defaults
  "`entity`, an entity of `model`, and its nested children without the keys that are nil or at their default, which an
  export leaves out."
  [model entity]
  (let [defaults (serialization.spec/defaults model)]
    (reduce-kv (fn [entity k child-model]
                 (m/update-existing entity k (partial mapv (partial without-defaults child-model))))
               (m/filter-kv (partial exported? defaults) entity)
               (serialization.spec/children model))))

(defn deserialize-entities
  "The `entities` of `model` as the rows to insert, each cut to its [[external-entity]] and passed through
  [[check-entity]], or only normalized by the `:schema` of its spec when `opts` has `:skip-schema-validation?` or
  `:nested?`, with their references resolved to database ids in `store` with `opts` all at once, setting each column the
  spec copies or exports to the value of the entity, else its default, else nil, a column it only imports only when the
  entity holds a value, and leaving out the columns imported after insert."
  [model store entities opts]
  (let [defaults   (serialization.spec/defaults model)
        transforms (serialization.spec/transforms model)
        raw-keys   (into [] (keep (fn [[k transform]] (when (:import transform) (:as transform k)))) transforms)
        query-keys (into #{} (keep (fn [[k transform]] (when (:validates-query? transform) (:as transform k)))) transforms)
        check    (fn [entity]
                   (let [entity (external-entity model entity)]
                     (if (or (:nested? opts) (:skip-schema-validation? opts))
                       (lib/normalize (serialization.spec/schema model) (apply dissoc entity raw-keys))
                       (check-entity model (apply dissoc entity query-keys) query-keys))))
        entities (mapv #(into (check %) (filter (comp some? val)) (select-keys % raw-keys)) entities)
        columns  (concat (for [k (serialization.spec/copy-columns model)]
                           [k true (mapv #(get % k) entities)])
                         (for [[k transform] transforms
                               :when (:import transform)]
                           [k (some? (:export transform))
                            (transformed store entities (:as transform k) opts (:import transform))]))
        row      (fn [i]
                   (reduce (fn [row [k exported values]]
                             (let [v (nth values i)
                                   v (if (some? v) v (get defaults k))]
                               (cond-> row
                                 (or (some? v) exported) (assoc k v))))
                           {}
                           columns))]
    (mapv row (range (count entities)))))

(defn- table-ref
  "The `[db-name schema table-name]` ref of the Table on a full `:serdes/meta` `path`, with a nil schema for a
  schemaless Table."
  [path]
  (let [id-of (fn [model] (some #(when (= model (:model %)) (:id %)) path))]
    [(id-of "Database") (id-of "Schema") (id-of "Table")]))

(defn- field-ref
  "The `[db-name schema table-name & field-names]` ref of the Field on a full `:serdes/meta` `path`."
  [path]
  (into (table-ref path) (keep #(when (= "Field" (:model %)) (:id %))) path))

(def ^:private path-identity
  "For each model whose files kept their identity only in a full `:serdes/meta` path up to release 64, a fn of the path
  of its parent to its identity columns."
  {"Dimension"         (fn [parent] {:field_id (field-ref parent)})
   "FieldValues"       (fn [parent] {:field_id (field-ref parent)})
   "FieldUserSettings" (fn [parent] {:field_id (field-ref parent)})
   "TableUserSettings" (fn [parent] {:table_id (table-ref parent)})
   "OsiAiContext"      (fn [parent]
                         (let [{:keys [model id]} (peek parent)]
                           (if (= "Table" model)
                             {:entity_type "table" :entity_local_id (table-ref parent)}
                             {:entity_type     (get {"Card" "card" "Measure" "measure" "Segment" "segment"} model model)
                              :entity_local_id id})))})

(defn restore-identity
  "`entity` with the identity columns that an export up to release 64 kept only in its full `:serdes/meta` path filled
  in from that path."
  [entity]
  (let [path (vec (:serdes/meta entity))]
    (if-let [identity-of (and (next path) (path-identity (:model (peek path))))]
      (reduce-kv (fn [entity k v] (cond-> entity (nil? (get entity k)) (assoc k v)))
                 entity
                 (identity-of (pop path)))
      entity)))

(defn entity-ref
  "The ref of `entity`, an entity of `model`, by the `:entity-ref` of the spec of `model`, by default the exported value
  of its one identity column, or the vector of the values of several, with keywords as their names. Only an entity id is
  trimmed: names that differ by surrounding whitespace are names of different rows."
  [model entity]
  (serialization.spec/entity-ref
   model entity
   (fn [entity]
     (let [transforms (serialization.spec/transforms model)
           values     (for [k (serialization.spec/identity-columns model)]
                        (let [v (get entity (get-in transforms [k :as] k))]
                          (cond-> v
                            (and (= :entity_id k) (string? v)) str/trim
                            (keyword? v)                       u/qualified-name)))]
       (if (next values) (vec values) (first values))))))

(defn row-keys
  "The `[model ref]` key of the entity each of `rows`, rows of `model` holding at least its identity columns, exports
  to, with their database ids resolved in `store` all at once."
  [model store rows]
  (let [defaults (serialization.spec/defaults model)
        columns  (for [k (serialization.spec/identity-columns model)
                       :let [{:keys [export as]} (get (serialization.spec/transforms model) k)]]
                   [(or as k) (if export (transformed store rows k {} export) (mapv #(get % k) rows))])]
    (mapv (fn [i]
            [model (entity-ref model (into {}
                                           (keep (fn [[k values]]
                                                   (let [v (nth values i)]
                                                     (when (exported? defaults k v) [k v]))))
                                           columns))])
          (range (count rows)))))

(defn key-of
  "The `[model ref]` key of `entity`, which the dependencies of other entities name."
  [entity]
  (let [model (model-of entity)]
    [model (entity-ref model entity)]))

(defn log-str
  "`entity` as a string for logs and errors."
  [entity]
  (let [[model ref] (key-of entity)]
    (str (name model) " " (pr-str ref))))
