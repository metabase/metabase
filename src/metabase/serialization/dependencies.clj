(ns metabase.serialization.dependencies
  "What an entity refers to: on import, what loads before it; on export, what an export must contain or find.

  - [[export-dependencies]]: the entities each of some rows depends on, which an export must contain or find.
  - [[import-dependencies]]: the entities each of some entities depends on, which an import loads first.
  - [[export-escapes]] and [[import-escapes]]: the dependencies of some entities that are not among them.

  Each names an entity by `[model id]` on export, the database id of its row, and by `[model ref]` on import, the
  way [[metabase.serialization.entity/key-of]] names an entity."
  (:require
   [clojure.set :as set]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.mbql :as mbql]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.serialization.util :as serialization.util]
   [metabase.serialization.visualization-settings :as viz]
   [metabase.util.json :as json]
   [metabase.util.match :as match]
   [metabase.visualization-settings.dynamic-goals :as dynamic-goals]))

(set! *warn-on-reflection* true)

(declare ^:private mbql-deps-map)

(def ^:private export-opts
  "How the walkers read a row: positive integers are database ids, and so are excluded timeline events."
  {:id-ref?    pos-int?
   :event-ref? pos-int?
   :event-id   identity})

(def ^:private import-opts
  "How the walkers read an entity: integers are stray values, and excluded timeline events are entity ids, or the
  `[timeline-eid eid]` of older exports."
  {:id-ref?    (constantly false)
   :event-ref? mbql/entity-id?
   :event-id   viz/owned-entity-id})

(def ^:private mbql-ref-tag->model
  "The serdes model that a `:metric`/`:segment`/`:measure` MBQL reference clause depends on."
  {:metric :model/Card,       "metric"  :model/Card
   :segment :model/Segment,    "segment" :model/Segment
   :measure :model/Measure,    "measure" :model/Measure})

(defn- mbql-deps-vector [entity {:keys [id-ref?] :as opts}]
  (match/match-one entity
    [#{:field "field"} #'map? #'vector?]
    nil

    [(tag :guard #{:metric "metric" :segment "segment" :measure "measure"})
     (opts-map :guard map?)
     (field :guard mbql/entity-id?)]
    (into #{[(mbql-ref-tag->model tag) field]}
          (mbql-deps-map opts-map opts))

    [#{:field "field" :field-id "field-id"} (_ref :guard vector?) _opts]
    nil

    [(tag :guard #{:metric "metric" :segment "segment" :measure "measure"}) (field :guard mbql/entity-id?)]
    #{[(mbql-ref-tag->model tag) field]}

    [#{:field "field"} #'map? (id :guard (id-ref? id))]
    #{[:model/Field id]}

    [(tag :guard #{:metric "metric" :segment "segment" :measure "measure"})
     (opts-map :guard map?)
     (id :guard (id-ref? id))]
    (into #{[(mbql-ref-tag->model tag) id]}
          (mbql-deps-map opts-map opts))

    [#{:field "field" :field-id "field-id"} (id :guard (id-ref? id)) _opts]
    #{[:model/Field id]}

    [(tag :guard #{:metric "metric" :segment "segment" :measure "measure"}) (id :guard (id-ref? id))]
    #{[(mbql-ref-tag->model tag) id]}

    _ (reduce #(cond
                 (map? %2)    (into %1 (mbql-deps-map %2 opts))
                 (vector? %2) (into %1 (mbql-deps-vector %2 opts))
                 :else %1)
              #{}
              entity)))

(defn- mbql-deps-map [m {:keys [id-ref?] :as opts}]
  (into #{}
        (mapcat (fn [[k v]]
                  (cond
                    (and (= k :database) (string? v))               nil
                    (and (= k :source-table) (vector? v))           nil
                    (and (= k :source-table) (mbql/entity-id? v)) #{[:model/Card v]}
                    (and (= k :source-card)  (mbql/entity-id? v)) #{[:model/Card v]}
                    (and (#{:source-field :field-id} k) (vector? v)) nil
                    (and (= k :snippet-id)   (mbql/entity-id? v)) #{[:model/NativeQuerySnippet v]}
                    (and (= k :table-id)     (vector? v))           nil
                    (and (#{:card_id :card-id} k) (string? v))      #{[:model/Card v]}
                    (and (= k :database)     (id-ref? v))           #{[:model/Database v]}
                    (and (= k :source-table) (id-ref? v))           #{[:model/Table v]}
                    (and (= k :source-card)  (id-ref? v))           #{[:model/Card v]}
                    (and (#{:source-field :field-id} k) (id-ref? v)) #{[:model/Field v]}
                    (and (= k :snippet-id)   (id-ref? v))           #{[:model/NativeQuerySnippet v]}
                    (and (= k :table-id)     (id-ref? v))           #{[:model/Table v]}
                    (and (#{:card_id :card-id} k) (id-ref? v))      #{[:model/Card v]}
                    (map? v)                                        (mbql-deps-map v opts)
                    (vector? v)                                     (mbql-deps-vector v opts))))
        m))

(defn- mbql-deps
  "The `[model id]` of what an MBQL form refers to, read as [[export-opts]] or [[import-opts]] say."
  [entity opts]
  (cond
    (map? entity)     (mbql-deps-map entity opts)
    (seqable? entity) (mbql-deps-vector entity opts)
    :else             (mbql-deps-vector [entity] opts)))

(defn- parameters-deps
  "The `[model id]` of what `:parameters` refer to, read as [[export-opts]] or [[import-opts]] say."
  [parameters opts]
  (reduce set/union #{}
          (for [parameter parameters
                :when (= (keyword (:values_source_type parameter)) :card)
                :let  [config (:values_source_config parameter)]]
            (set/union #{[:model/Card (:card_id config)]}
                       (mbql-deps-vector (:value_field config) opts)))))

(defn- viz-link-card-deps
  [settings {:keys [id-ref?]}]
  (when-let [{:keys [model id]} (get-in settings [:link :entity])]
    (when (or (not (#{"table" "database"} model)) (id-ref? id))
      #{[(viz/link-card-model->toucan-model model) id]})))

(defn- viz-click-behavior-deps
  "The `[model id]` of what the click behavior in `settings` links to. A dashboard tab is one only in an entity, since
  an export of its dashboard contains it."
  [settings]
  (let [{:keys [linkType targetId tabId type]} (:click_behavior settings)
        model  (when linkType (viz/link-card-model->toucan-model linkType))
        tab-id (viz/owned-entity-id tabId)]
    (when (and (= type "link") model)
      (cond-> #{[model targetId]}
        (mbql/entity-id? tab-id) (conj [:model/DashboardTab tab-id])))))

(defn- timeline-events-deps
  [settings {:keys [id-ref? event-ref? event-id]}]
  (let [selected-ids (viz/timeline-setting-ids (:timeline.selected_timeline_ids settings))
        excluded-ids (viz/timeline-setting-ids (:timeline.excluded_timeline_event_ids settings))]
    (into (into #{} (comp (filter #(or (id-ref? %) (mbql/entity-id? %))) (map (fn [id] [:model/Timeline id])))
                selected-ids)
          (comp (map event-id) (filter event-ref?) (map (fn [id] [:model/TimelineEvent id])))
          excluded-ids)))

(defn- dynamic-goals-deps
  "The `[model id]` of the entities the dynamic goals in `settings` reference, nested visualizer settings included."
  [settings {:keys [id-ref?]}]
  (into #{}
        (keep (fn [goal-value]
                (let [{:keys [type id]} (dynamic-goals/goal-source goal-value)]
                  (when-let [model (dynamic-goals/goal-entity-models type)]
                    (when (or (mbql/entity-id? id) (id-ref? id))
                      [model id])))))
        (dynamic-goals/dashcard-goal-values settings)))

(defn- visualization-settings-deps
  "The `[model id]` of what `:visualization_settings` refer to, read as [[export-opts]] or [[import-opts]] say."
  [viz opts]
  (let [column-settings-keys-deps (some->> viz
                                           :column_settings
                                           keys
                                           (map (comp #(mbql-deps % opts) json/decode name)))
        column-settings-vals-deps (some->> viz
                                           :column_settings
                                           vals
                                           (map viz-click-behavior-deps))]
    (->> (concat column-settings-keys-deps
                 column-settings-vals-deps
                 [(mbql-deps viz opts)
                  (viz-link-card-deps viz opts)
                  (viz-click-behavior-deps viz)
                  (timeline-events-deps viz opts)
                  (dynamic-goals-deps viz opts)])
         (filter some?)
         (reduce set/union #{}))))

(defn export-mbql-dependencies
  "The `[model id]` of the cards, segments, measures, snippets, databases, tables and fields an MBQL form of a
  database row refers to by database id."
  [form]
  (mbql-deps form export-opts))

(defn import-mbql-dependencies
  "The `[model ref]` of the cards, segments, measures and snippets an MBQL form of an entity refers
  to."
  [form]
  (mbql-deps form import-opts))

(defn export-parameters-dependencies
  "The `[model id]` of what the `:parameters` of a database row refer to by database id."
  [parameters]
  (parameters-deps parameters export-opts))

(defn import-parameters-dependencies
  "The `[model ref]` of what the `:parameters` of an entity refer to."
  [parameters]
  (parameters-deps parameters import-opts))

(defn export-visualization-settings-dependencies
  "The `[model id]` of what the `:visualization_settings` of a database row refer to by database id."
  [settings]
  (visualization-settings-deps settings export-opts))

(defn import-visualization-settings-dependencies
  "The `[model ref]` of what the `:visualization_settings` of an entity refer to."
  [settings]
  (visualization-settings-deps settings import-opts))

(defn export-dependencies
  "For each of `rows`, database rows of `model`, the set of `[model id]` of the entities it depends on, which an export
  must contain or find, by the `:export-dependencies` of the spec of `model`, none by default."
  [model rows]
  (serialization.spec/export-dependencies model rows))

(defn import-dependencies
  "For each of `entities`, entities of `model`, the set of `[model ref]` of the entities it depends on, which an import
  loads first, by the `:import-dependencies` of the spec of `model`, none by default."
  [model entities]
  (serialization.spec/import-dependencies model entities))

(defn child-entities
  "The `[child-model entity]` of each child entity that `entity`, an entity of `model`, nests (see
  [[metabase.serialization.spec]]), with its `:serdes/meta`."
  [model entity]
  (for [[k child-model] (serialization.spec/children model)
        x (get entity k)]
    [child-model (assoc x :serdes/meta (serialization.entity/meta-of child-model))]))

(defn child-keys
  "The `[model entity-id]` keys of the child entities that `entity`, an entity of `model`, nests."
  [model entity]
  (into [] (keep (fn [[child-model x]] (some->> (:entity_id x) (vector child-model)))) (child-entities model entity)))

(defn import-dependencies-with-children
  "For each of `entities`, entities of `model`, the set of `[model ref]` of the entities it and its child entities
  depend on."
  [model entities]
  (let [children   (mapv #(child-entities model %) entities)
        child-deps (into {}
                         (for [[child-model xs] (group-by first (apply concat children))]
                           [child-model (zipmap (map second xs) (import-dependencies child-model (mapv second xs)))]))]
    (mapv (fn [deps cs]
            (into (set deps) (mapcat (fn [[m x]] (get-in child-deps [m x]))) cs))
          (import-dependencies model entities)
          children)))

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

(def ^:private database-ref-keys
  "The keys nested in the columns of an entity that hold the ref of a Database."
  #{:database :database_id :source-database})

(def ^:private row-ref-keys
  "The keys nested in the columns of an entity that hold the ref of a Table or Field."
  #{:checkpoint-filter-field-id :field-id :fk_target_field_id :id :source-field :source-table :source_table :table-id
    :table_id})

(defn- data-model-path
  "The keys of the Database, the Table and the Fields that lead to the Table or Field with the ref `row-ref`, itself
  last, or nil when `row-ref` is no such ref."
  [row-ref]
  (when (and (vector? row-ref) (<= 3 (count row-ref)))
    (into [[:model/Database (first row-ref)]
           [:model/Table (subvec row-ref 0 3)]]
          (map #(vector :model/Field (subvec row-ref 0 %)))
          (range 4 (inc (count row-ref))))))

(defn- nested-data-model-keys
  "The `[model ref]` keys of the Databases, Tables and Fields that `x`, the value of a column of an entity or a part of
  it, refers to."
  [x]
  (cond
    (map? x)
    (mapcat (fn [[k v]]
              (cond
                (and (database-ref-keys k) (string? v)) [[:model/Database v]]
                (and (row-ref-keys k) (vector? v))      (data-model-path v)
                (= :column_settings k)                  (concat (mapcat (comp nested-data-model-keys json/decode name) (keys v))
                                                                (nested-data-model-keys (vals v)))
                :else                                   (nested-data-model-keys v)))
            x)

    (and (vector? x) (#{:field "field" :field-id "field-id"} (first x)))
    (mapcat #(or (data-model-path %) (nested-data-model-keys %)) (rest x))

    (sequential? x)
    (mapcat nested-data-model-keys x)))

(defn- data-model-keys
  "The `[model ref]` keys of the Databases, Tables and Fields that the exported columns of `entity`, an entity of
  `model`, refer to."
  [model entity]
  (into #{}
        (comp (mapcat (fn [[column {:keys [as fk export]}]]
                        (let [x (get entity (or as column))]
                          (cond
                            (nil? x)                          nil
                            (= :model/Database fk)            [[fk x]]
                            (#{:model/Table :model/Field} fk) (data-model-path x)
                            (and export (nil? fk))            (nested-data-model-keys x)))))
              (remove #{[:model/Database "database/__virtual"]}))
        (serialization.spec/transforms model)))

(defn- outermost-data-model-keys
  "`escapes` without the Tables and Fields whose Database, Table or parent Field is among them too."
  [escapes]
  (into {}
        (remove (fn [[[model row-ref]]]
                  (when (#{:model/Table :model/Field} model)
                    (contains? escapes (peek (pop (data-model-path row-ref)))))))
        escapes))

(defn import-escapes
  "The map from each `[model ref]` dependency of the entities of `entities-by-model`, a map of model to a reducible of
  them, and of their child entities, that is not among them to the set of the keys of the entities depending on it.
  With `:data-model?`, the dependencies include the Databases, Tables and Fields that the entities refer to, which an
  import creates when they are missing. A Table or Field whose Database or Table is missing too is left out."
  ([entities-by-model]
   (import-escapes entities-by-model nil))
  ([entities-by-model {:keys [data-model?]}]
   (cond-> (escapes entities-by-model
                    (fn [model entities]
                      (let [ks   (mapv #(vector model (serialization.entity/entity-ref model %)) entities)
                            deps (import-dependencies-with-children model entities)]
                        {:seen (into ks (mapcat #(child-keys model %)) entities)
                         :deps (map vector ks (cond->> deps
                                                data-model?
                                                (mapv (fn [entity deps]
                                                        (into deps
                                                              (mapcat (fn [[model x]] (data-model-keys model x)))
                                                              (cons [model entity] (child-entities model entity))))
                                                      entities)))})))
     data-model? outermost-data-model-keys)))
