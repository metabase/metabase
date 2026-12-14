(ns metabase.metrics.core
  "Core namespace for metrics functionality including dimension hydration.
   Contains persistence multimethod and orchestration logic."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.metrics.db :as metrics.db]
   [metabase.metrics.dimension :as metrics.dimension]
   [metabase.metrics.permissions :as metrics.perms]
   [metabase.metrics.transforms :as metrics.transforms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.namespaces :as shared.ns]))

;;; ------------------------------------------------- Re-exports --------------------------------

(shared.ns/import-fns
 [metrics.dimension
  annotate-dimensions-with-field-data
  dimension-values
  dimension-search-values
  dimension-remapped-value
  ->api-dimension
  ->api-dimensions
  ->api-dimension-mapping
  ->api-dimension-mappings]
 [metrics.perms
  filter-dimensions-for-user
  filter-dimensions-for-user-batch
  sandbox-restricted-fields]
 [metrics.transforms
  normalize-curated-dimension
  normalize-dimension
  normalize-target-ref
  normalize-dimension-mapping
  transform-curated-dimensions
  transform-dimensions
  transform-dimension-mappings
  walk-import-dimensions
  walk-import-dimension-mappings])

;;; ------------------------------------------------- Re-exported schemas -------------------------------------------

;;; The wire-annotated dimension schemas, re-exported so other modules can reference them without
;;; reaching past this module's `:api` namespaces into `metabase.metrics.dimension`. Referencing
;;; these by keyword is what makes `defendpoint` apply the snake_case/kebab-case conversion at the
;;; edge, so a consumer must `require` this namespace to guarantee the definitions are registered.

(mr/def ::dimension
  "A metric dimension in its internal kebab-case shape, annotated with the rules that convert it to
   and from the snake_case wire shape. See [[metabase.metrics.dimension/dimension]]."
  ::metrics.dimension/dimension)

(mr/def ::dimension-mapping
  "A dimension mapping in its internal kebab-case shape, annotated with the rules that convert it to
   and from the snake_case wire shape. See [[metabase.metrics.dimension/dimension-mapping]]."
  ::metrics.dimension/dimension-mapping)

;;; ------------------------------------------------- Query Utilities -------------------------------------------------

(defn query-aggregation-column-name
  "Extract the result column name for the first aggregation in an already-built Lib `query`.
   Prefer this over [[aggregation-column-name]] when the caller already holds the query —
   normalizing a `dataset_query` into a Lib query is the expensive half."
  [query]
  (try
    (->> (lib/returned-columns query)
         (filter lib/aggregation-sourced?)
         first
         :name)
    (catch Exception _ nil)))

(defn aggregation-column-name
  "Extract the result column name for the first aggregation in a query.
   `database-id` is the ID of the database, `query-map` is the dataset_query or definition."
  [database-id query-map]
  (try
    (query-aggregation-column-name
     (lib/query (lib-be/application-database-metadata-provider database-id) query-map))
    (catch Exception _ nil)))

;;; ------------------------------------------------- Persistence Multimethod -------------------------------------------------

(defmulti save-curated-dimensions!
  "Stores `curated-dimensions` as the curated dimension list of `metric`, a `:metadata/metric`: the whole list, in
   order. This writes to the app DB."
  {:arglists '([metric curated-dimensions])}
  (fn [metric _curated-dimensions] (:lib/type metric)))

(defmulti save-dimensions!
  "Persists dimensions and dimension-mappings to the storage of `entity`, a measure.
   This writes to the app DB."
  {:arglists '([entity dimensions dimension-mappings])}
  (fn [entity _dimensions _dimension-mappings] (:lib/type entity)))

(defmulti save-all-dimensions!
  "Persists `changes`, each `[entity dimensions dimension-mappings]` of an entity of `metadata-type`."
  {:arglists '([metadata-type changes])}
  (fn [metadata-type _changes] metadata-type))

(defmethod save-all-dimensions! :default
  [_metadata-type changes]
  (doseq [[entity dimensions dimension-mappings] changes]
    (save-dimensions! entity dimensions dimension-mappings)))

(mu/defn- measure-owner-key :- :string
  "The salt that scopes the computed dimension ids of `measure` to it; see
   [[metabase.lib-metric.dimension.jvm/compute-dimension-pairs]].

   A measure has no `:entity-id` on its metadata (`:metabase.lib.schema.metadata/measure` is closed), so the salt is
   its local id — enough, since these ids are never required to agree across instances."
  [measure :- ::lib.schema.metadata/measure]
  (str "measure/" (:id measure)))

;;; A measure stores its dimension list in the `dimensions` and `dimension_mappings` columns of its row, with a copy
;;; of each column's properties, and the list is synced with the columns of its query on every load.

(defn- changed-dimensions
  "`[new-dims new-mappings]` when they differ from the currently stored set, else nil."
  [old-dims old-mappings new-dims new-mappings]
  (when (or (lib-metric/dimensions-changed? old-dims new-dims)
            (lib-metric/mappings-changed? old-mappings new-mappings))
    [new-dims new-mappings]))

(defn- measure-dimension-changes
  "Measures are fully synced on every load: recompute from the visible columns and reconcile with the
   persisted set — preserving the UUIDs (and user edits) of dimensions that already existed, adding
   new columns, and marking removed columns `:status/orphaned`. Measures have no curation API."
  [computed-pairs persisted-dims persisted-mappings]
  (let [{:keys [dimensions dimension-mappings]}
        (lib-metric/reconcile-dimensions-and-mappings computed-pairs persisted-dims persisted-mappings)]
    (changed-dimensions (lib-metric/extract-persisted-dimensions (or persisted-dims []))
                        persisted-mappings
                        (lib-metric/extract-persisted-dimensions dimensions)
                        dimension-mappings)))

(mu/defn- measure-pairs :- [:maybe [:sequential ::lib-metric.schema/computed-pair]]
  "The computed dimension pairs of the query of `measure`, or nil when it has none."
  [metadata-provider :- ::lib.schema.metadata/metadata-provider
   measure           :- ::lib.schema.metadata/measure]
  (when-let [query (lib-metric/dimensionable-query measure)]
    (lib-metric/compute-dimension-pairs metadata-provider (measure-owner-key measure) query)))

(mu/defn sync-dimensions!
  "Sync to the app DB the stored dimension lists of the measures with `ids`, all together: each is recomputed from the
   columns of its query and reconciled with the stored one (see [[measure-dimension-changes]]). When the sync of one
   measure throws, the exception propagates and nothing is saved.

   `metadata-type` is `:metadata/measure`. A metric has nothing to sync: it stores only what a user or an import
   chose, and the rest of its dimension list, the status of each dimension included, is computed when it is read. So
   with `:metadata/metric` this does nothing."
  [metadata-type :- [:enum :metadata/metric :metadata/measure]
   ids           :- [:maybe [:sequential [:or ::lib.schema.id/card ::lib.schema.id/measure]]]]
  (when (and (= metadata-type :metadata/measure) (seq ids))
    (let [mp       (lib-metric/metadata-provider)
          measures (lib.metadata.protocols/metadatas mp {:lib/type :metadata/measure :id (set ids)})
          changes  (into []
                         (keep (fn [measure]
                                 (when-let [pairs (measure-pairs mp measure)]
                                   (when-let [[dimensions dimension-mappings]
                                              (measure-dimension-changes
                                               pairs
                                               (lib-metric/get-persisted-dimensions measure)
                                               (lib-metric/get-persisted-dimension-mappings measure))]
                                     [measure dimensions dimension-mappings]))))
                         measures)]
      (when (seq changes)
        (save-all-dimensions! :metadata/measure changes)))))

;;; A metric can store its dimension list in the earlier format, the way a measure does. The functions here modernize
;;; such a list as the `:card_schema` upgrade to version 24 needs, and convert it to a curated list.

(defn- table-prefixed-dimension
  [dimension]
  (if (= "connection" (get-in dimension [:group :type]))
    (assoc dimension :display-name (str (get-in dimension [:group :display-name])
                                        " - "
                                        (or (:display-name dimension) (:name dimension))))
    dimension))

(defn- breakout-default-match
  "Returns `{:dimension-id ..., :breakout ...}` for the first of the `breakouts` that is mapped to a dimension.

  The matching ignores the temporal bucketing or binning of the breakouts, since the dimension mappings don't
  set those options. **However**, note that the *original* breakout is returned, so it still has its temporal unit
  and binning attached (if any)."
  [dimension-mappings breakouts]
  (let [key->dimension-id (into {} (map (juxt #(-> % :target lib-metric/field-ref->key)
                                              :dimension-id))
                                dimension-mappings)]
    (some (fn [breakout]
            (when-let [dimension-id (-> breakout
                                        (lib/with-temporal-bucket nil)
                                        (lib/with-binning nil)
                                        lib-metric/field-ref->key
                                        key->dimension-id)]
              {:dimension-id dimension-id
               :breakout     breakout}))
          breakouts)))

(defn- recover-pre-curation-default-dimension*
  "Recover the `:default` dimension for a pre-curation metric. The default used to be the dimension mapped to
  the same column as the first breakout on the query. That breakout is passed as `the-breakout`, and this function
  works backwards to figure out which dimension is mapped to that breakout column.

  Returns `dimensions` (the seq of dimensions on this metric) with the `:default` marked accordingly. Returns the
  `dimensions` unchanged if there is no breakout, or the first breakout was not mapped to a dimension.

  **Precondition:** None of the `dimensions` currently has a `:default`."
  [dimensions dimension-mappings query]
  (if-let [{:keys [dimension-id breakout]} (breakout-default-match dimension-mappings (lib/breakouts query))]
    (let [{:keys [effective-type]} (m/find-first #(= dimension-id (:id %)) dimensions)
          unit                     (lib/raw-temporal-bucket breakout)
          unit?                    (lib-metric/valid-temporal-unit-for-type? effective-type unit)]
      (mapv (fn [dimension]
              (if (= dimension-id (:id dimension))
                (cond-> (assoc dimension :default true)
                  unit? (assoc :default-temporal-unit unit))
                (dissoc dimension :default)))
            dimensions))
    dimensions))

(defn modernize-pre-curation-dimensions
  "Given the `:dimensions` of an old `:type :metric` card from schema <= 23, modernize it to schema 24.

  In practice this means that implicitly joined dimensions (those with `:group {:type \"connection\"}`) need to use
  a `:display-name` that includes the group's `:display-name`, not just the base field's name."
  [dimensions]
  (mapv table-prefixed-dimension dimensions))

(defn recover-pre-curation-default-dimension
  "Prior to the Metric Dimensions project that shipped in 64, the `:dimensions` were automatically populated and
  could not be edited. The *default* dimension was set implicitly as the single *breakout* on the metric card's
  `:dataset_query`.

  This function will modernize a metric card from before 64 into the 64+ style.

  **Code Health: Single-use.** This is intended to be called only from the `:card_schema` upgrade to version 24."
  [dimensions dimension-mappings query]
  (if (or (empty? query)
          (some :default dimensions))
    dimensions
    (recover-pre-curation-default-dimension* dimensions dimension-mappings
                                             (lib/query (lib-metric/metadata-provider) query))))

(mr/def ::stored-list-card
  "A row of a metric Card, or what an import deserializes to one, with a dimension list in the earlier format."
  [:map
   [:entity_id          {:optional true} [:maybe ms/NanoIdString]]
   [:dataset_query      {:optional true} [:maybe ::lib-be.schema/maybe-legacy-or-empty-query]]
   [:dimensions         {:optional true} [:maybe [:sequential ::lib-metric.schema/persisted-dimension]]]
   [:dimension_mappings {:optional true} [:maybe [:sequential ::lib-metric.schema/dimension-mapping]]]])

(mu/defn stored-lists->curated-dimensions :- [:sequential [:maybe ::lib-metric.schema/curated-dimensions]]
  "The curated dimension list for each of `cards`, in order: the same dimensions as the list in the earlier format
   that the card holds under `:dimensions` and `:dimension_mappings`, in the same order and with the same ids (see
   [[metabase.lib-metric.core/stored-curated-dimensions]]), or nil for a card with nil `:dimensions`, which holds no
   such list.

   When the columns of a card's query cannot be computed, as when its table is gone, its list is converted from the
   names of the Fields in its mappings alone."
  [cards :- [:sequential ::stored-list-card]]
  (let [mp (when (some :dimensions cards)
             (lib-metric/metadata-provider))]
    (mapv (fn [{entity-id :entity_id, query :dataset_query, :keys [dimensions], mappings :dimension_mappings}]
            (when (some? dimensions)
              (let [metric {:lib/type           :metadata/metric
                            :entity-id          entity-id
                            :dimensions         dimensions
                            :dimension-mappings mappings}]
                (or (when (seq query)
                      (try
                        (lib-metric/stored-curated-dimensions
                         mp (assoc metric :dataset-query (lib-be/normalize-query query)))
                        (catch Throwable e
                          (log/warnf e "Converting the dimension list of metric %s without the columns of its query"
                                     entity-id)
                          nil)))
                    (lib-metric/stored-curated-dimensions mp metric)))))
          cards)))

(defn compute-dimensions
  "The dimensions of an entity as a read shows them, without writing anything. Returns
   `{:dimensions … :dimension_mappings …}` in the shape [[filter-dimensions-for-user]] consumes, or nil when the
   entity has no dimension list.

   - A measure's computed dimensions are reconciled with the stored ones, as [[sync-dimensions!]] stores them.
   - A metric has its curated list resolved against the columns of its query, or its default list when it has no
     curated list, as the metadata provider computed it.

   `metadata-type` is `:metadata/metric` or `:metadata/measure`; `id` is the entity id."
  [metadata-type id]
  (let [mp (lib-metric/metadata-provider)]
    (when-let [entity (first (lib.metadata.protocols/metadatas mp {:lib/type metadata-type :id #{id}}))]
      (let [persisted-dims     (lib-metric/get-persisted-dimensions entity)
            persisted-mappings (lib-metric/get-persisted-dimension-mappings entity)]
        (case metadata-type
          :metadata/measure
          (when-let [pairs (measure-pairs mp entity)]
            (let [{:keys [dimensions dimension-mappings]}
                  (lib-metric/reconcile-dimensions-and-mappings pairs persisted-dims persisted-mappings)]
              {:dimensions         (lib-metric/extract-persisted-dimensions dimensions)
               :dimension_mappings dimension-mappings}))

          :metadata/metric
          (when persisted-dims
            {:dimensions         persisted-dims
             :dimension_mappings (or persisted-mappings [])}))))))

(mr/def ::dimension-list
  "The dimension list of a metric as its readers see it, under the keys a Card row has for it."
  [:map
   [:dimensions         [:maybe [:sequential ::lib-metric.schema/persisted-dimension]]]
   [:dimension_mappings [:maybe [:sequential ::lib-metric.schema/dimension-mapping]]]])

(mr/def ::metric-card
  "A row of a metric Card, with any of its columns."
  [:map
   [:id ::lib.schema.id/card]])

(mu/defn- dimension-lists :- [:map-of ::lib.schema.id/card ::dimension-list]
  "The dimension list of each of the metrics with `ids`, by id, computed together with one metadata provider; with
   `skip-failures?`, a computation that throws is repeated one metric at a time, logging and leaving out each metric
   whose own list cannot be computed."
  [ids            :- [:sequential ::lib.schema.id/card]
   skip-failures? :- [:maybe :boolean]]
  (let [mp    (lib-metric/metadata-provider)
        lists (fn [metric-ids]
                (into {}
                      (map (fn [metric]
                             [(:id metric)
                              {:dimensions         (lib-metric/get-persisted-dimensions metric)
                               :dimension_mappings (lib-metric/get-persisted-dimension-mappings metric)}]))
                      (lib.metadata.protocols/metadatas mp {:lib/type :metadata/metric :id (set metric-ids)})))]
    (try
      (lists ids)
      (catch Throwable e
        (when-not skip-failures?
          (throw e))
        (into {}
              (mapcat (fn [id]
                        (try
                          (lists [id])
                          (catch Throwable e
                            (log/warnf e "Failed to compute the dimensions of metric %d" id)
                            nil))))
              ids)))))

(mu/defn with-dimensions :- [:maybe [:sequential ::metric-card]]
  "`cards`, rows of metric Cards, each with the dimension list that its readers see under `:dimensions` and
   `:dimension_mappings`: its curated list resolved against the columns of its query, or else its default list (see
   [[metabase.lib-metric.core/metric-dimensions]]). The list is computed here and not stored.

   With `:skip-failures?` in `opts`, a card whose list cannot be computed is logged and returned with no list."
  ;; Computing a list takes time in proportion to the columns of the metric's table and joins, so call this only for
  ;; a reader that uses the lists.
  ([cards :- [:maybe [:sequential ::metric-card]]]
   (with-dimensions cards nil))
  ([cards                    :- [:maybe [:sequential ::metric-card]]
    {:keys [skip-failures?]} :- [:maybe [:map [:skip-failures? {:optional true} [:maybe :boolean]]]]]
   (if (empty? cards)
     cards
     (let [id->list (dimension-lists (mapv :id cards) skip-failures?)]
       ;; A row can hold a list in the earlier format, which no reader uses as it is.
       (mapv #(merge % {:dimensions nil, :dimension_mappings nil} (get id->list (:id %))) cards)))))

(mu/defn curated-dimension-table-ids :- [:map-of ::lib.schema.id/card [:set ::lib.schema.id/table]]
  "The ids of the Tables that the dimensions of a metric with a curated dimension list map to, by the id of the
   metric, for the metrics among the Cards with `card-ids`. A metric with no curated list is left out: its default
   list maps to the Tables that its query reads."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (let [curated (into []
                      ;; `:dimensions` is set on a row that stores a list in the earlier format.
                      (filter #(or (some? (:curated_dimensions %)) (some? (:dimensions %))))
                      (metrics.db/metric-cards-by-ids card-ids))]
    (into {}
          (map (fn [{:keys [id], mappings :dimension_mappings}]
                 [id (into #{} (keep :table-id) mappings)]))
          (with-dimensions curated {:skip-failures? true}))))

(mu/defn with-default-dimension :- [:maybe [:sequential ::metric-card]]
  "`cards`, rows of metric Cards with their `:curated_dimensions`, for a reader that uses only the default dimension of
   a metric. A card that marks a default dimension has its dimension list under `:dimensions` and
   `:dimension_mappings`, as [[with-dimensions]] gives it, and every other card has no list.

   Only a curated list marks a default dimension, so no default list is computed here."
  ;; A row selected without `:curated_dimensions` would silently count as marking none, so the key is required.
  [cards :- [:maybe [:sequential [:merge
                                  ::metric-card
                                  [:map
                                   [:curated_dimensions [:maybe ::lib-metric.schema/curated-dimensions]]]]]]]
  (let [marks-default? (fn [card]
                         ;; `:dimensions` holds a default only on a row that stores a list in the earlier format.
                         (some :default (or (:curated_dimensions card) (:dimensions card))))
        id->card       (into {}
                             (map (juxt :id identity))
                             (with-dimensions (filterv marks-default? cards) {:skip-failures? true}))]
    (mapv #(or (get id->card (:id %))
               (assoc % :dimensions nil, :dimension_mappings nil))
          cards)))

(defn without-orphaned-dimensions
  "Remove orphaned dimensions and their mappings from an API response without changing persistence."
  [entity]
  (if (nil? (:dimensions entity))
    entity
    (let [dimensions    (filterv #(not= :status/orphaned (:status %)) (:dimensions entity))
          dimension-ids (into #{} (map :id) dimensions)]
      (assoc entity
             :dimensions dimensions
             :dimension_mappings
             (filterv #(contains? dimension-ids (:dimension-id %))
                      (:dimension_mappings entity))))))

;;; ------------------------------------------------- Dimension CRUD -------------------------------------------------
;;; Each public function below whose name ends in `!` loads a metric by id, edits its curated dimension list, saves the
;;; result when it differs from the list before the edit, and returns API-shaped dimensions. The list before the
;;; first edit of a metric with no curated list is its default list, so that edit stores the whole list.
;;; [[list-dimensions]] only reads. None of these functions performs authorization checks.

(mu/defn- metric-metadata :- ::lib.schema.metadata/metric
  "The metadata of the metric with `id` from `metadata-provider`, a lib-metric one, with its dimension list."
  [metadata-provider :- ::lib.metadata.protocols/metadata-provider
   id                :- ::lib.schema.id/card]
  (or (first (lib.metadata.protocols/metadatas metadata-provider {:lib/type :metadata/metric :id #{id}}))
      (throw (ex-info (tru "Not found.") {:status-code 404}))))

(mu/defn- curated-dimensions-before-edit :- ::lib-metric.schema/curated-dimensions
  "The curated dimension list that an edit of `metric` starts from: the list it has, or else its default list as a
   curated list."
  [metadata-provider :- ::lib.metadata.protocols/metadata-provider
   metric            :- ::lib.schema.metadata/metric]
  (or (:curated-dimensions metric)
      (lib-metric/default-curated-dimensions metadata-provider metric)
      []))

(mu/defn- save-edited-dimensions!
  "Store `curated-dimensions`, the list of `metric` after an edit, unless it equals `before`, the list the edit
   started from. So an edit that changes nothing leaves a metric with no curated list without one."
  [metric             :- ::lib.schema.metadata/metric
   before             :- ::lib-metric.schema/curated-dimensions
   curated-dimensions :- ::lib-metric.schema/curated-dimensions]
  (when-not (= before curated-dimensions)
    (save-curated-dimensions! metric curated-dimensions)))

(mu/defn- every-pair :- [:sequential ::lib-metric.schema/computed-pair]
  "The computed dimension pairs of every column the query of `metric` can reach, those reachable through a foreign
   key included, or `[]` when it has no query."
  [metadata-provider :- ::lib.schema.metadata/metadata-provider
   metric            :- ::lib.schema.metadata/metric]
  (if-let [query (lib-metric/dimensionable-query metric)]
    (lib-metric/compute-dimension-pairs metadata-provider (:entity-id metric) query)
    []))

(mu/defn- addable-pairs :- [:sequential ::lib-metric.schema/computed-pair]
  "Those of `pairs` whose column is not in `curated-dimensions`: the columns that can still be added to the list."
  [pairs              :- [:sequential ::lib-metric.schema/computed-pair]
   curated-dimensions :- [:maybe ::lib-metric.schema/curated-dimensions]]
  (let [listed? (into #{} (map lib-metric/curated-dimension-key) curated-dimensions)]
    (into [] (remove #(listed? (:column-key %))) pairs)))

(defn- pair->field-id
  "Field id targeted by a computed pair's mapping, if any."
  [pair]
  (let [target (-> pair :mapping :target)]
    (when (and (vector? target) (= :field (first target)) (>= (count target) 3))
      (let [id (nth target 2)]
        (when (pos-int? id) id)))))

(defn- search-matches?
  "True when `query` is blank or appears (case-insensitively) in the dimension's display/name."
  [query dim]
  (or (str/blank? query)
      (let [q (u/lower-case-en query)]
        (boolean (some #(and % (str/includes? (u/lower-case-en %) q))
                       [(:display-name dim) (:name dim)])))))

(defn- added-dimensions
  "The dimension list that `curated-dimensions` of `metric` resolve to, as API dimensions, without those the current
   user may not see."
  [metadata-provider metric curated-dimensions]
  (let [{:keys [dimensions dimension-mappings]}
        (lib-metric/curated-dimension-list metadata-provider metric curated-dimensions)]
    (->> (metrics.perms/filter-dimensions-for-user {:dimensions dimensions :dimension_mappings dimension-mappings})
         :dimensions
         (mapv metrics.dimension/->api-dimension))))

(defn- addable-groups
  "Group addable computed pairs by their column group, assigning each a fresh random UUID, and
   return the API `[{:group ... :dimensions [...]}]` shape."
  [pairs]
  (->> pairs
       (map (fn [{:keys [dimension] :as pair}]
              (assoc pair :dimension (assoc dimension :id (str (random-uuid))))))
       (group-by (comp :group :dimension))
       (mapv (fn [[group dimension-pairs]]
               {:group      (metrics.dimension/->api-group group)
                :dimensions (mapv metrics.dimension/->api-addable-dimension dimension-pairs)}))))

(defn list-dimensions
  "List the dimensions of the metric with `id` (`:added`): its curated list, or its default list when it has none;
   and, when `with-addable?`, the columns that can still be added (`:addable`, grouped by source table). Both are
   filtered by `query`, a name substring, and by the current user's permissions. Orphaned dimensions are omitted
   unless `include-orphaned?` is true."
  [id {:keys [query with-addable? include-orphaned?]}]
  (let [mp            (lib-metric/metadata-provider)
        metric        (metric-metadata mp id)
        visible       (cond-> {:dimensions         (or (lib-metric/get-persisted-dimensions metric) [])
                               :dimension_mappings (or (lib-metric/get-persisted-dimension-mappings metric) [])}
                        (not include-orphaned?) without-orphaned-dimensions)
        addable       (when with-addable?
                        (->> (addable-pairs (every-pair mp metric) (curated-dimensions-before-edit mp metric))
                             (filterv #(search-matches? query (:dimension %)))))
        ;; One filter call for both lists, so that its permission lookups run once.
        [added addable-list] (metrics.perms/filter-dimensions-for-user-batch
                              [(update visible :dimensions (fn [dims] (filterv #(search-matches? query %) dims)))
                               {:dimensions         (mapv :dimension addable)
                                :dimension_mappings (mapv :mapping addable)}])
        addable-id?   (into #{} (map :id) (:dimensions addable-list))]
    {:added   (mapv metrics.dimension/->api-dimension (:dimensions added))
     :addable (addable-groups (filterv #(addable-id? (-> % :dimension :id)) addable))}))

(defn add-dimensions!
  "Add the given dimensions to the metric with `id`. The column of each is looked up again from the submitted mapping
   target, among the columns that can still be added; only the UUID, display name, and description come from the
   request. Returns the updated `:added` list."
  [id api-dims]
  (let [mp             (lib-metric/metadata-provider)
        metric         (metric-metadata mp id)
        before         (curated-dimensions-before-edit mp metric)
        pair-by-target (into {}
                             (map (fn [pair]
                                    [(lib-metric/field-ref->key (-> pair :mapping :target)) pair]))
                             (addable-pairs (every-pair mp metric) before))
        additions      (into []
                             (keep (fn [d]
                                     (when-let [pair (get pair-by-target
                                                          (lib-metric/field-ref->key
                                                           (metrics.transforms/normalize-target-ref
                                                            (:mapping_target d))))]
                                       (cond-> (assoc (lib-metric/pair->curated-dimension pair) :id (:id d))
                                         (:display_name d) (assoc :display-name (:display_name d))
                                         (:description d)  (assoc :description (:description d))))))
                             api-dims)
        after          (lib-metric/add-curated-dimensions before additions)]
    (save-edited-dimensions! metric before after)
    (added-dimensions mp metric after)))

(defn remove-dimensions!
  "Remove dimensions (by UUID) from the metric with `id`. Returns the updated `:added` list."
  [id dimension-ids]
  (let [mp     (lib-metric/metadata-provider)
        metric (metric-metadata mp id)
        before (curated-dimensions-before-edit mp metric)
        after  (lib-metric/remove-curated-dimensions before dimension-ids)]
    (save-edited-dimensions! metric before after)
    (added-dimensions mp metric after)))

(defn reorder-dimensions!
  "Persist a new ordering for the dimensions of the metric with `id`. `dimension-ids` is the desired order;
   dimensions not listed keep their relative order after the listed ones. Returns the updated `:added` list."
  [id dimension-ids]
  (let [mp     (lib-metric/metadata-provider)
        metric (metric-metadata mp id)
        before (curated-dimensions-before-edit mp metric)
        after  (lib-metric/reorder-curated-dimensions before dimension-ids)]
    (save-edited-dimensions! metric before after)
    (added-dimensions mp metric after)))

(defn- validate-default-temporal-unit!
  "Throw a 400 unless `unit` is a bucket the picker offers for `dimension`'s column type. Guards against
   persisting a `:default-temporal-unit` that the dimension's own bucket list would not contain."
  [dimension unit]
  (when-not (lib-metric/valid-temporal-unit-for-type? (:effective-type dimension) unit)
    ;; Names the rejected value: this fires both for a non-unit ("not-a-unit") and for a real unit the
    ;; column cannot take (`:hour` on a date), and the generic phrasing made the first case baffling.
    (throw (ex-info (tru "{0} is not a temporal unit this dimension can be bucketed by."
                         (pr-str unit))
                    {:status-code 400}))))

(defn update-dimension!
  "Update the `display_name`, `description`, `default_temporal_unit`, and/or source column of one dimension of the
   metric with `id` (`source` is a `{:field-id}`). Changing the source column is only allowed to a column of the same
   effective type. Returns the updated API dimension."
  [id dimension-id {:keys [display_name default_temporal_unit source] :as body}]
  (let [mp            (lib-metric/metadata-provider)
        metric        (metric-metadata mp id)
        before        (curated-dimensions-before-edit mp metric)
        current       (or (u/seek #(= dimension-id (:id %)) (lib-metric/get-persisted-dimensions metric))
                          (throw (ex-info (tru "Dimension not found.") {:status-code 404})))
        temporal-unit (some-> default_temporal_unit keyword)
        _             (when (contains? body :default_temporal_unit)
                        (validate-default-temporal-unit! current temporal-unit))
        source-pair   (when source
                        (let [pair (u/seek #(= (:field-id source) (pair->field-id %))
                                           (every-pair mp metric))]
                          (when-not pair
                            (throw (ex-info (tru "Source column is not available for this metric.")
                                            {:status-code 400})))
                          (when (and (:effective-type current)
                                     (not= (:effective-type current)
                                           (-> pair :dimension :effective-type)))
                            (throw (ex-info
                                    (tru "Cannot change a dimension''s source column to one of a different type.")
                                    {:status-code 400})))
                          pair))
        updates       (cond-> {}
                        (some? display_name)                    (assoc :display-name display_name)
                        (contains? body :description)           (assoc :description (:description body))
                        (contains? body :default_temporal_unit) (assoc :default-temporal-unit temporal-unit)
                        source-pair                             (assoc :pair source-pair))
        after         (lib-metric/update-curated-dimension before dimension-id updates)]
    (save-edited-dimensions! metric before after)
    (some->> (lib-metric/curated-dimension-list mp metric after)
             :dimensions
             (u/seek #(= dimension-id (:id %)))
             metrics.dimension/->api-dimension)))

(defn set-default-dimension!
  "Mark `dimension-id` as the sole default dimension of the metric with `id`, clearing any previous default. A nil
   `dimension-id` clears the default without setting a new one, leaving the metric to render as a scalar. Throws a
   404 when the dimension does not exist and a 400 when it is orphaned. Returns the updated `:added` list."
  [id dimension-id]
  (let [mp     (lib-metric/metadata-provider)
        metric (metric-metadata mp id)
        before (curated-dimensions-before-edit mp metric)]
    (when dimension-id
      (let [current (or (u/seek #(= dimension-id (:id %)) (lib-metric/get-persisted-dimensions metric))
                        (throw (ex-info (tru "Dimension not found.") {:status-code 404})))]
        (when (= :status/orphaned (:status current))
          (throw (ex-info (tru "Cannot set an orphaned dimension as the default.")
                          {:status-code 400})))))
    (let [after (lib-metric/set-default-curated-dimension before dimension-id)]
      (save-edited-dimensions! metric before after)
      (added-dimensions mp metric after))))
