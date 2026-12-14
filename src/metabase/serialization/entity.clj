(ns metabase.serialization.entity
  "Rows of a model as entities and back, by its spec, and the model and ref of an entity.

  An entity's `:serdes/meta` names its model, and its schema version (see [[meta-of]]) when that is above 0:
  `[{:model \"Card\"}]`, or `[{:model \"Card\" :schema_version 2}]`. Its ref, which other entities refer to it
  by, comes from its own keys: the exported values of its spec's identity columns, like the entity id of a Card, the
  name of a Database, or the `[db-name schema table-name]` of a Table."
  (:require
   [clojure.string :as str]
   [malli.util :as mut]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.humanize :as mu.humanize]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn- schema-version
  "The `:schema-version` of the spec of `model`, 0 when it has none or `model` has no spec."
  [model]
  (:schema-version (serialization.spec/spec model) 0))

(defn- legible-version
  "The lowest version in the `:version-schemas` of `model`'s spec whose schema matches `entity` normalized by the
  spec's `:schema`; else the model's schema version."
  [model entity]
  (let [{:keys [schema version-schemas]} (serialization.spec/spec model)]
    (or (when (seq version-schemas)
          (let [normalized (lib/normalize schema entity)]
            (some (fn [[version version-schema]] (when (mr/validate version-schema normalized) version))
                  (sort-by key version-schemas))))
        (schema-version model))))

(defn- versioned-meta
  [model version]
  [(cond-> {:model (name model)}
     (pos? version) (assoc :schema_version version))])

(defn meta-of
  "The `:serdes/meta` of an entity of `model` at the model's schema version, or, given the exported `entity`, at the
  lowest version in the spec's `:version-schemas` whose schema matches it, else the model's. Version 0 is not
  written."
  ([model]
   (versioned-meta model (schema-version model)))
  ([model entity]
   (versioned-meta model (legible-version model entity))))

(defn- entity-meta
  [entity]
  (-> entity :serdes/meta last))

(defn model-of
  "The model of `entity`, named by its `:serdes/meta`."
  [entity]
  (some->> (entity-meta entity) :model (keyword "model")))

(defn- schema-version-of
  "The `schema_version` in the `:serdes/meta` of `entity`, 0 when it has none. Throws when it has one that is not a
  positive integer."
  [entity]
  (let [{:keys [model] :as m} (entity-meta entity)
        version               (:schema_version m)]
    (cond
      (not (contains? m :schema_version)) 0
      (and (integer? version) (pos? version)) version
      :else (throw (ex-info (tru "The schema_version of {0} is {1}, not a positive integer" model (pr-str version))
                            {:schema_version version})))))

(mu/defn too-new? :- :boolean
  "Whether the `schema_version` of `entity` is greater than the schema version of its model on this instance, which is
  0 when the model's spec declares none or this instance does not know the model: a versioned entity of an unknown
  model is too new, an unversioned one is not. Throws when the entity has a `schema_version` that is not a positive
  integer."
  [entity :- :map]
  (> (schema-version-of entity) (schema-version (model-of entity))))

(mu/defn too-new-message :- :string
  "The message that the file at `path`, whose entity `entity` is [[too-new?]], is skipped."
  [path :- :string entity :- :map]
  (format "Skipping %s: it is %s schema version %d, and this Metabase reads up to %d"
          (pr-str path) (pr-str (:model (entity-meta entity)))
          (schema-version-of entity) (schema-version (model-of entity))))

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
           (throw (ex-info (format "Invalid %s %s: %s" (name model) (pr-str (entity-ref model entity))
                                   (pr-str (or error (ex-message e))))
                           {:model model :error error}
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
                   (let [entity (reduce (fn [entity [k values]]
                                          (let [v (nth values i)]
                                            (cond-> entity
                                              (exported? defaults k v) (assoc k v))))
                                        (-> (into {}
                                                  (filter (fn [[k v]] (exported? defaults k v)))
                                                  (select-keys row (serialization.spec/copy-columns model)))
                                            (assoc :serdes/meta (versioned-meta model 0)))
                                        columns)]
                     (assoc entity :serdes/meta (meta-of model entity))))]
    (vec (map-indexed exported rows))))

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

(mr/def ::ref
  "The ref of an entity: a string, or a vector of refs and nils."
  [:or :string [:sequential [:maybe [:ref ::ref]]]])

(mr/def ::key
  "The `[model ref]` key of an entity."
  [:tuple :keyword ::ref])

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
