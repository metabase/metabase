(ns metabase.serialization.dependencies
  "What an entity refers to: on import, what loads before it; on export, what an export must contain or find.

  - [[export-dependencies]]: the entities each of some rows depends on, which an export must contain or find.
  - [[import-dependencies]]: the entities each of some entities depends on, which an import loads first.
  - [[export-escapes]] and [[import-escapes]]: the dependencies of some entities that are not among them.

  Each names an entity by `[model id]` on export, the database id of its row, and by `[model ref]` on import, the
  way [[metabase.serialization.entity/key-of]] names an entity."
  (:require
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.mbql :as mbql]
   [metabase.serialization.parameters :as parameters]
   [metabase.serialization.resolve :as resolve]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.serialization.util :as serialization.util]
   [metabase.serialization.visualization-settings :as viz]))

(set! *warn-on-reflection* true)

(defn walk-dependencies
  "The set of `[model x]` of every database id or reference `x` of a `model` row in `form` that `walk`, an export or an
  import walk, visits."
  [walk form]
  (into #{}
        (mapcat (fn [[model xs]] (map #(vector model %) xs)))
        (resolve/walk-inputs walk form)))

(defn export-mbql-dependencies
  "The `[model id]` of the cards, segments, measures, snippets, databases, tables and fields the `query` of a database
  row refers to by database id."
  [query]
  (walk-dependencies mbql/walk-export-query-refs query))

(defn import-mbql-dependencies
  "The `[model ref]` dependencies of the `query` of an entity."
  [query]
  (walk-dependencies mbql/walk-import-query-refs query))

(defn export-parameters-dependencies
  "The `[model id]` of what the `:parameters` of a database row refer to by database id."
  [parameters]
  (walk-dependencies parameters/walk-export-parameters parameters))

(defn import-parameters-dependencies
  "The `[model ref]` of what the `:parameters` of an entity refer to."
  [parameters]
  (walk-dependencies parameters/walk-import-parameters parameters))

(defn export-parameter-mappings-dependencies
  "The `[model id]` of what the `:parameter_mappings` of a database row refer to by database id."
  [mappings]
  (walk-dependencies parameters/walk-export-parameter-mappings mappings))

(defn import-parameter-mappings-dependencies
  "The `[model ref]` of what the `:parameter_mappings` of an entity refer to."
  [mappings]
  (walk-dependencies parameters/walk-import-parameter-mappings mappings))

(defn export-visualization-settings-dependencies
  "The `[model id]` of what the `:visualization_settings` of a database row refer to by database id, but for dashboard
  tabs and dashcards, which the export of their dashboard contains."
  [settings]
  (into #{}
        (remove (comp #{:model/DashboardTab :model/DashboardCard} first))
        (walk-dependencies viz/walk-export-visualization-settings settings)))

(defn import-visualization-settings-dependencies
  "The `[model ref]` of what the `:visualization_settings` of an entity refer to."
  [settings]
  (walk-dependencies viz/walk-import-visualization-settings settings))

(defn export-dependencies
  "For each of `rows`, database rows of `model`, the set of `[model id]` of the entities it depends on, which an export
  must contain or find, by the `:export-dependencies` of the spec of `model`, none by default."
  [model rows]
  (serialization.spec/export-dependencies model rows))

(defn import-dependencies
  "For each of `entities`, entities of `model`, the set of `[model ref]` it depends on."
  [model entities]
  (serialization.spec/import-dependencies model entities))

(defn child-entities
  "The `[child-model entity]` of each child entity that `entity`, an entity of `model`, nests (see
  [[metabase.serialization.spec]]), with its `:serdes/meta`. What isn't a list of maps in a malformed entity nests none."
  [model entity]
  (for [[k {child-model :model}] (serialization.spec/children model)
        :let  [xs (get entity k)]
        x     (when (sequential? xs) xs)
        :when (map? x)]
    [child-model (assoc x :serdes/meta (serialization.entity/meta-of child-model))]))

(defn child-keys
  "The `[model entity-id]` keys of the child entities that `entity`, an entity of `model`, nests."
  [model entity]
  (into [] (keep (fn [[child-model x]] (some->> (:entity_id x) (vector child-model)))) (child-entities model entity)))

(def data-models
  "The models whose missing rows an import creates."
  #{:model/Database :model/Table :model/Field})

(defn import-dependencies-with-children
  "For each of `entities`, entities of `model`, the set of `[model ref]` it and its child entities depend on, with the
  [[data-models]] only when `:data-model?` is set."
  ([model entities]
   (import-dependencies-with-children model entities nil))
  ([model entities {:keys [data-model?]}]
   (let [children   (mapv #(child-entities model %) entities)
         child-deps (into {}
                          (for [[child-model xs] (group-by first (apply concat children))]
                            [child-model (zipmap (map second xs) (import-dependencies child-model (mapv second xs)))]))]
     (mapv (fn [deps cs]
             (into #{}
                   (if data-model? identity (remove (comp data-models first)))
                   (concat deps (mapcat (fn [[m x]] (get-in child-deps [m x])) cs))))
           (import-dependencies model entities)
           children))))

(defn- escapes
  "The map from each dependency of the entities of `by-model`, a map of model to a reducible of them, that is not among
  them to the set of their keys depending on it. `batch-info` is a fn of a model and a batch of its entities, returning
  `{:seen keys :deps [[key dependencies] ...]}`."
  [by-model batch-info]
  (let [{:keys [seen deps]}
        (reduce-kv (fn [acc model entities]
                     (transduce (partition-all serialization.util/batch-size)
                                (completing
                                 (fn [acc batch]
                                   (let [{batch-seen :seen batch-deps :deps} (batch-info model batch)]
                                     (-> acc
                                         (update :seen into batch-seen)
                                         (update :deps (fn [m]
                                                         (reduce (fn [m [k ds]]
                                                                   (reduce #(update %1 %2 (fnil conj #{}) k) m ds))
                                                                 m
                                                                 batch-deps)))))))
                                acc
                                entities))
                   {:seen #{} :deps {}}
                   by-model)]
    (into {} (remove (comp seen key)) deps)))

(defn export-escapes
  "The map from each `[model id]` dependency of the rows of `rows-by-model`, a map of model to a reducible of its rows,
  that is not among them to the set of the `[model id]` of the rows depending on it."
  [rows-by-model]
  (escapes rows-by-model
           (fn [model rows]
             (let [pk  (serialization.spec/primary-key model)
                   ks  (mapv #(vector model (get % pk)) rows)]
               {:seen ks
                :deps (map vector ks (export-dependencies model rows))}))))

(defn import-escapes
  "The map from each `[model ref]` dependency that is not among the entities of `entities-by-model`, a map of model to a
  reducible, to the set of the keys of the entities depending on it. Takes the options of
  [[import-dependencies-with-children]]."
  ([entities-by-model]
   (import-escapes entities-by-model nil))
  ([entities-by-model opts]
   (escapes entities-by-model
            (fn [model entities]
              (let [ks (mapv #(vector model (serialization.entity/entity-ref model %)) entities)]
                {:seen (into ks (mapcat #(child-keys model %)) entities)
                 :deps (map vector ks (import-dependencies-with-children model entities opts))})))))
