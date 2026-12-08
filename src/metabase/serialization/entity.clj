(ns metabase.serialization.entity
  "Rows of a model as entities and back, by its spec, and the model and ref of an entity.

  An entity's `:serdes/meta` names only its model, `[{:model \"Card\"}]`. Its ref, which other entities refer to it
  by, comes from its own keys: the exported values of its spec's identity columns, like the entity id of a Card, the
  name of a Database, or the `[db-name schema table-name]` of a Table."
  (:require
   [clojure.string :as str]
   [malli.util :as mut]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.serialization.problems :as serialization.problems]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.resolve :as resolve]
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
                 (sequential? (get entity k)) (update k (partial mapv #(external-entity child-model %)))))
             (select-keys entity (external-keys model))
             (serialization.spec/children model)))

(def ^:private never-serialized-columns
  "The columns no spec serializes."
  #{:id :created_at :updated_at})

(defn- ignored-key-paths
  "The path of each key of `entity`, an entity of `model`, and of the entities nested in it, that serialization does
  not read."
  [model entity]
  (let [known? (-> (external-keys model)
                   (into (serialization.spec/skip-columns model))
                   (into never-serialized-columns))]
    (concat (for [k (keys entity)
                  :when (not (or (known? k) (and (keyword? k) (= "serdes" (namespace k)))))]
              [k])
            (for [[k child-model] (serialization.spec/children model)
                  :let  [children (get entity k)]
                  :when (sequential? children)
                  [i child] (map-indexed vector children)
                  :when (map? child)
                  path (ignored-key-paths child-model child)]
              (into [k i] path)))))

(defn ignored-keys
  "The key path (see [[serialization.problems/key-path]]) of each key of `entity`, an entity of `model`, and of the
  entities nested in it, that serialization does not read: neither an [[external-keys]] key of its spec, a `serdes/`
  key, nor a column its spec does not serialize."
  [model entity]
  (mapv serialization.problems/key-path (ignored-key-paths model entity)))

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
         (let [explanation (some-> (ex-data e) :error :explain)
               error       (some-> explanation mu.humanize/humanize)]
           (throw (ex-info (format "Invalid %s %s: %s" (name model) (pr-str (entity-ref model entity))
                                   (pr-str (or error (ex-message e))))
                           (cond-> {:model model :error error ::type :schema-error}
                             explanation (assoc :errors (serialization.problems/explanation-errors explanation)))
                           e))))))))

(defn schema-error?
  "Whether `e` is the error of an entity [[check-entity]] refuses, whose ex-data has the `:errors` of its places, each
  `{:key-path :message}`, when the schema explains them."
  [e]
  (= :schema-error (::type (ex-data e))))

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

(declare serialize-rows)

(defn- serialize-children
  "For each of `rows`, rows of `model`, the vector of the exported rows of `child-model` whose parent it is, sorted by
  the `:order` of its parent, or by entity id."
  [model child-model store rows]
  (let [pk                    (serialization.spec/primary-key model)
        {k :key order :order} (serialization.spec/parent child-model)
        parent-pks            (into #{} (keep #(get % pk)) rows)
        children              (when (seq parent-pks)
                                (sort-by (or order :entity_id)
                                         (protocol/select-by-parent-pks store child-model parent-pks nil)))
        exported              (serialize-rows child-model store (vec children))
        by-parent             (group-by #(get (nth children %) k) (range (count children)))]
    (mapv (fn [row] (mapv exported (get by-parent (get row pk)))) rows)))

(defn serialize-rows
  "The `rows` of `model` exported as entities by its spec, with their database ids resolved to references in `store`
  all at once, leaving out the columns that are nil or at their default, and with their children nested under the keys
  of its spec's `:children`, but those that are `:import-only?`."
  [model store rows]
  (let [defaults (serialization.spec/defaults model)
        columns  (concat (for [[k transform] (serialization.spec/transforms model)
                               :when (:export transform)]
                           [(:as transform k) (transformed store rows k {} (:export transform))])
                         (for [[k child-model] (serialization.spec/children model)
                               :when (not (:import-only? (serialization.spec/parent child-model)))]
                           [k (serialize-children model child-model store rows)]))
        exported (fn [i row]
                   (reduce (fn [entity [k values]]
                             (let [v (nth values i)]
                               (cond-> entity
                                 (exported? defaults k v) (assoc k v))))
                           (-> (into {} (filter (fn [[k v]] (exported? defaults k v))) (select-keys row (serialization.spec/copy-columns model)))
                               (assoc :serdes/meta (meta-of model)))
                           columns))]
    (vec (map-indexed exported rows))))

(defn column-error?
  "Whether `e` is the error of the import of a column of the entities of a batch, whose ex-data has the `:key` of the
  column in the entities, and whose cause is what the import threw."
  [e]
  (= :column-error (::type (ex-data e))))

(defn- imported-columns
  "The `[k exported? values]` of each column that `transforms`, the transforms of a spec, import, with the values
  imported from `entities` in `store` with `opts`. Once every column is imported, throws a
  [[resolve/targets-not-found]] error naming each reference of the columns that resolves to nothing, or else the error
  of the first column that failed, as a [[column-error?]] unless `opts` has `:nested?`."
  [transforms store entities opts]
  (let [results  (into []
                       (keep (fn [[k transform]]
                               (when-let [import-fn (:import transform)]
                                 (let [entity-key (:as transform k)]
                                   (try
                                     [k (some? (:export transform)) (transformed store entities entity-key opts import-fn)]
                                     (catch Exception e
                                       {:key entity-key :error e}))))))
                       transforms)
        failures (filter map? results)
        missing  (into [] (comp (map :error) (filter resolve/target-not-found?) (mapcat resolve/targets) (distinct))
                       failures)]
    (cond
      (seq missing)
      (throw (resolve/targets-not-found missing))

      (seq failures)
      (let [{k :key e :error} (first failures)]
        (throw (if (:nested? opts)
                 e
                 (ex-info (ex-message e) {::type :column-error :key k} e))))

      :else
      results)))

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
                       (apply dissoc (check-entity model (apply dissoc entity query-keys) query-keys) raw-keys))))
        entities (mapv #(merge (check %) (select-keys % raw-keys)) entities)
        columns  (concat (for [k (serialization.spec/copy-columns model)]
                           [k true (mapv #(get % k) entities)])
                         (imported-columns transforms store entities opts))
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
  of its one identity column, or the vector of the values of several, with keywords as their names."
  [model entity]
  (serialization.spec/entity-ref
   model entity
   (fn [entity]
     (let [transforms (serialization.spec/transforms model)
           values     (for [k (serialization.spec/identity-columns model)]
                        (let [v (get entity (get-in transforms [k :as] k))]
                          (cond-> v
                            (string? v)  str/trim
                            (keyword? v) u/qualified-name)))]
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
