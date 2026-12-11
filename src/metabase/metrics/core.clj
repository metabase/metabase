(ns metabase.metrics.core
  "Core namespace for metrics functionality including dimension hydration.
   Contains persistence multimethod and orchestration logic."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.metrics.dimension :as metrics.dimension]
   [metabase.metrics.permissions :as metrics.perms]
   [metabase.metrics.transforms :as metrics.transforms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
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
  normalize-dimension
  normalize-target-ref
  normalize-dimension-mapping
  transform-dimensions
  transform-dimension-mappings
  walk-export-dimensions
  walk-import-dimensions
  walk-export-dimension-mappings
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

(defmulti save-dimensions!
  "Persists dimensions and dimension-mappings to the entity's storage.
   This is the only impure operation - it writes to the database."
  {:arglists '([entity dimensions dimension-mappings])}
  (fn [entity _dimensions _dimension-mappings] (:lib/type entity)))

(defmulti dimensions-initialized?
  "Whether an entity stores a dimension list. A metric that stores none has its default list, which is computed when
  the metric is read and never stored (see [[metabase.lib-metric.core/default-dimensions]])."
  {:arglists '([entity])}
  :lib/type)

(defmethod dimensions-initialized? :default
  [entity]
  (some? (lib-metric/get-persisted-dimensions entity)))

(defmulti ids-to-sync
  "The set of those `ids` whose stored dimensions [[sync-dimensions!]] keeps up to date, where `ids` are ids of
  entities of `metadata-type`. By default, all of them."
  {:arglists '([metadata-type ids])}
  (fn [metadata-type _ids] metadata-type))

(defmethod ids-to-sync :default
  [_metadata-type ids]
  (set ids))

(defmulti save-all-dimensions!
  "Persists `changes`, each `[entity dimensions dimension-mappings]` of an entity of `metadata-type`."
  {:arglists '([metadata-type changes])}
  (fn [metadata-type _changes] metadata-type))

(defmethod save-all-dimensions! :default
  [_metadata-type changes]
  (doseq [[entity dimensions dimension-mappings] changes]
    (save-dimensions! entity dimensions dimension-mappings)))

(defn- dimension-owner-key
  "The salt that scopes an entity's computed dimension ids to that entity; see
   [[metabase.lib-metric.dimension.jvm/compute-dimension-pairs]].

   Metrics are Cards and use their `:entity-id`, which survives an export/import round trip. Measures have no
   `:entity-id` on their metadata (`:metabase.lib.schema.metadata/measure` is closed), so they fall back to their
   local id — enough, since these ids are never required to agree across instances."
  [entity]
  (case (:lib/type entity)
    :metadata/measure (str "measure/" (:id entity))
    (:entity-id entity)))

;;; ------------------------------------------------- Hydration -------------------------------------------------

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
          dimensions               (lib-metric/set-default-dimension dimensions dimension-id)]
      (if (lib-metric/valid-temporal-unit-for-type? effective-type unit)
        (:dimensions (lib-metric/update-dimension dimensions dimension-mappings dimension-id
                                                  {:default-temporal-unit unit}))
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

(defn- refresh-metric-dimensions
  "A metric that stores a dimension list: the stored dimensions/mappings are authoritative
   (never re-added, overwritten, or auto-extended); only `:status` is refreshed (a dimension whose
   column disappeared becomes `:status/orphaned`, and back to `:status/active` if it returns)."
  [computed-pairs persisted-dims persisted-mappings]
  (let [{:keys [dimensions dimension-mappings]}
        (lib-metric/reconcile-existing-dimensions computed-pairs persisted-dims persisted-mappings)]
    (changed-dimensions persisted-dims persisted-mappings dimensions dimension-mappings)))

(defn compute-dimensions
  "The dimensions of an entity as a read shows them, without writing anything — the read-only sibling of
   [[sync-dimensions!]]. Returns `{:dimensions … :dimension_mappings …}` in the shape [[sync-dimensions!]] persists
   (and [[filter-dimensions-for-user]] consumes), or nil when the entity has no dimensionable query.

   - A measure's computed dimensions are reconciled with the stored ones, as [[sync-dimensions!]] stores them.
   - A metric that stores a list keeps it, with the `:status` of each dimension refreshed.
   - A metric that stores none has its default list, which the metadata provider computed.

   `metadata-type` is `:metadata/metric` or `:metadata/measure`; `id` is the entity id."
  [metadata-type id]
  (let [mp (lib-metric/metadata-provider)]
    (when-let [entity (first (lib.metadata.protocols/metadatas mp {:lib/type metadata-type :id #{id}}))]
      (when-let [query (lib-metric/dimensionable-query entity)]
        (let [persisted-dims     (lib-metric/get-persisted-dimensions entity)
              persisted-mappings (lib-metric/get-persisted-dimension-mappings entity)
              computed-pairs     #(lib-metric/compute-dimension-pairs mp (dimension-owner-key entity) query)

              {:keys [dimensions dimension-mappings]}
              (cond
                (= metadata-type :metadata/measure)
                (lib-metric/reconcile-dimensions-and-mappings (computed-pairs) persisted-dims persisted-mappings)

                ;; A stored list is authoritative. Reconciling it the way a measure's is would add back the
                ;; dimensions its owner removed.
                (dimensions-initialized? entity)
                (lib-metric/reconcile-existing-dimensions (computed-pairs) persisted-dims persisted-mappings)

                :else
                {:dimensions persisted-dims :dimension-mappings persisted-mappings})]
          {:dimensions         (lib-metric/extract-persisted-dimensions dimensions)
           :dimension_mappings dimension-mappings})))))

(defn- dimension-changes
  "The `[dimensions dimension-mappings]` that a sync of `entity` persists, computed with `metadata-provider`, or nil
   when nothing changes. `entity` is a measure, or a metric that stores a dimension list."
  [metadata-provider entity]
  (when-let [query (lib-metric/dimensionable-query entity)]
    (let [computed-pairs     (lib-metric/compute-dimension-pairs metadata-provider (dimension-owner-key entity) query)
          persisted-dims     (lib-metric/get-persisted-dimensions entity)
          persisted-mappings (lib-metric/get-persisted-dimension-mappings entity)]
      (case (:lib/type entity)
        :metadata/measure (measure-dimension-changes computed-pairs persisted-dims persisted-mappings)
        :metadata/metric  (refresh-metric-dimensions computed-pairs persisted-dims persisted-mappings)))))

(defn- sync-dimensions-together!
  "Sync the dimensions of the entities of `metadata-type` whose id is among those [[ids-to-sync]] returns for `ids`.
   The entities are read together and saved with one [[save-all-dimensions!]]."
  [metadata-type ids]
  (when-let [ids (not-empty (ids-to-sync metadata-type ids))]
    (let [mp       (lib-metric/metadata-provider)
          entities (lib.metadata.protocols/metadatas mp {:lib/type metadata-type :id ids})
          changes  (into []
                         (keep (fn [entity]
                                 (when-let [[dimensions dimension-mappings] (dimension-changes mp entity)]
                                   [entity dimensions dimension-mappings])))
                         entities)]
      (when (seq changes)
        (save-all-dimensions! metadata-type changes)))))

(defn sync-dimensions!
  "Sync to the database the stored dimensions of the entities of `metadata-type`, `:metadata/metric` or
   `:metadata/measure`, with `ids`, all together: measures are fully synced on every load (see
   [[measure-dimension-changes]]); a metric that stores a dimension list keeps it, with the `:status` of each
   dimension refreshed (see [[refresh-metric-dimensions]]); a metric that stores none is left alone (see
   [[metabase.lib-metric.core/default-dimensions]]). When the sync of one entity throws, the exception propagates and
   nothing is saved."
  [metadata-type ids]
  (when (seq ids)
    (sync-dimensions-together! metadata-type ids)))

(mr/def ::dimension-list
  "The dimension list of a metric as its Card row holds it, in the `:dimensions` and `:dimension_mappings` columns."
  [:map
   [:dimensions         [:maybe [:sequential ::lib-metric.schema/persisted-dimension]]]
   [:dimension_mappings [:maybe [:sequential ::lib-metric.schema/dimension-mapping]]]])

(mr/def ::metric-card
  "A row of a metric Card, with any of its columns: the ones named here are those [[with-dimensions]] reads."
  [:map
   [:id         ::lib.schema.id/card]
   [:dimensions {:optional true} [:maybe [:sequential ::lib-metric.schema/persisted-dimension]]]])

(mu/defn- default-dimension-lists :- [:map-of ::lib.schema.id/card ::dimension-list]
  "The default dimension list of each of the metrics with `ids`, by id, computed together with one metadata provider;
   with `skip-failures?`, a computation that throws is repeated one metric at a time, logging and leaving out each
   metric whose own list cannot be computed."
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
                            (log/warnf e "Failed to compute the default dimensions of metric %d" id)
                            nil))))
              ids)))))

(mu/defn with-dimensions :- [:maybe [:sequential ::metric-card]]
  "`cards`, rows of metric Cards, each with the dimension list that its readers see under `:dimensions` and
   `:dimension_mappings`: the list the card stores, or else its default list (see
   [[metabase.lib-metric.core/default-dimensions]]), which is computed here and not stored.

   With `:skip-failures?` in `opts`, a card whose default list cannot be computed is logged and returned as it is."
  ;; Computing a default list takes time in proportion to the columns of the metric's table and joins, so call this
  ;; only for a reader that uses the lists. A reader of a metric's default dimension needs none: a default list marks
  ;; no default dimension.
  ([cards :- [:maybe [:sequential ::metric-card]]]
   (with-dimensions cards nil))
  ([cards                    :- [:maybe [:sequential ::metric-card]]
    {:keys [skip-failures?]} :- [:maybe [:map [:skip-failures? {:optional true} [:maybe :boolean]]]]]
   (let [ids (into [] (comp (filter #(nil? (:dimensions %))) (map :id)) cards)]
     (if (empty? ids)
       cards
       (let [id->list (default-dimension-lists ids skip-failures?)]
         (mapv #(merge % (get id->list (:id %))) cards))))))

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
;;; Each public function below whose name ends in `!` loads the dimensionable entity (measure / metric) by its
;;; metadata-type + id, edits its dimension list (the stored list, or a metric's default list), saves the result when
;;; it differs from the list before the edit, and returns API-shaped dimensions. [[list-dimensions]] only reads.
;;; None of these functions performs authorization checks.

(defn- dimension-entity
  "Fetch the dimensionable entity metadata (`:metadata/metric` or `:metadata/measure`) by id."
  [metadata-type id]
  (or (first (lib.metadata.protocols/metadatas
              (lib-metric/metadata-provider)
              {:lib/type metadata-type :id #{id}}))
      (throw (ex-info (tru "Not found.") {:status-code 404}))))

(mu/defn- save-changed-dimensions!
  "Save `dimensions` and `dimension-mappings`, the list of `entity` after an edit, unless they equal `old-dimensions`
   and `old-mappings`, the list before it. For a metric that stores no list, the list before an edit is its default
   list, so an edit that changes nothing leaves it storing none."
  [entity             :- [:map [:lib/type [:enum :metadata/metric :metadata/measure]]]
   old-dimensions     :- [:sequential ::lib-metric.schema/persisted-dimension]
   old-mappings       :- [:sequential ::lib-metric.schema/dimension-mapping]
   dimensions         :- [:sequential ::lib-metric.schema/persisted-dimension]
   dimension-mappings :- [:sequential ::lib-metric.schema/dimension-mapping]]
  (when-not (and (= old-dimensions dimensions)
                 (= old-mappings dimension-mappings))
    (save-dimensions! entity dimensions dimension-mappings)))

(defn- entity-computed-pairs
  "All computed dimension pairs (main + connection groups) for an entity's query, or `[]`."
  [entity]
  (if-let [query (lib-metric/dimensionable-query entity)]
    (lib-metric/compute-dimension-pairs (lib-metric/metadata-provider) (dimension-owner-key entity) query)
    []))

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
  "Perm-filter a dimension list (stored or default) for the current user and return it as API dimensions."
  [dims mappings]
  (->> (metrics.perms/filter-dimensions-for-user {:dimensions (vec dims) :dimension_mappings (vec mappings)})
       :dimensions
       (mapv metrics.dimension/->api-dimension)))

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
  "List the dimensions of a metric or measure (`:added`): the list it stores, or a metric's default list when it
   stores none; and, when `with-addable?`, the columns that can still be added (`:addable`, grouped by source table).
   Both are filtered by `query`, a name substring, and by the current user's permissions. Orphaned dimensions are
   omitted unless `include-orphaned?` is true."
  [metadata-type id {:keys [query with-addable? include-orphaned?]}]
  (let [entity             (dimension-entity metadata-type id)
        persisted-dims     (or (lib-metric/get-persisted-dimensions entity) [])
        persisted-mappings (or (lib-metric/get-persisted-dimension-mappings entity) [])
        visible            (cond-> {:dimensions         persisted-dims
                                    :dimension_mappings persisted-mappings}
                             (not include-orphaned?) without-orphaned-dimensions)
        addable-pairs      (when with-addable?
                             (->> (lib-metric/addable-pairs (entity-computed-pairs entity) persisted-mappings)
                                  (filterv #(search-matches? query (:dimension %)))))
        ;; One filter call for both lists, so that its permission lookups run once.
        [added addable]    (metrics.perms/filter-dimensions-for-user-batch
                            [(update visible :dimensions (fn [dims] (filterv #(search-matches? query %) dims)))
                             {:dimensions         (mapv :dimension addable-pairs)
                              :dimension_mappings (mapv :mapping addable-pairs)}])
        addable-id?        (into #{} (map :id) (:dimensions addable))]
    {:added   (mapv metrics.dimension/->api-dimension (:dimensions added))
     :addable (addable-groups (filterv #(addable-id? (-> % :dimension :id)) addable-pairs))}))

(defn add-dimensions!
  "Add the given dimensions to a metric/measure. The column-derived fields and mapping are recomputed
   server-side from the submitted mapping target; only the UUID, display name, and description come
   from the request. Returns the updated `:added` list."
  [metadata-type id api-dims]
  (let [entity             (dimension-entity metadata-type id)
        persisted-dims     (or (lib-metric/get-persisted-dimensions entity) [])
        persisted-mappings (or (lib-metric/get-persisted-dimension-mappings entity) [])
        pair-by-target     (into {}
                                 (map (fn [pair]
                                        [(lib-metric/field-ref->key (-> pair :mapping :target)) pair]))
                                 (lib-metric/addable-pairs
                                  (entity-computed-pairs entity)
                                  persisted-mappings))
        pairs              (keep (fn [d]
                                   (when-let [pair (get pair-by-target
                                                        (lib-metric/field-ref->key
                                                         (metrics.transforms/normalize-target-ref
                                                          (:mapping_target d))))]
                                     {:dimension (cond-> (assoc (:dimension pair) :id (:id d))
                                                   (:display_name d)             (assoc :display-name (:display_name d))
                                                   (contains? d :description)    (assoc :description (:description d)))
                                      :mapping   (assoc (:mapping pair) :dimension-id (:id d))}))
                                 api-dims)
        {:keys [dimensions dimension-mappings]}
        (lib-metric/add-dimensions persisted-dims persisted-mappings pairs)]
    (save-changed-dimensions! entity persisted-dims persisted-mappings dimensions dimension-mappings)
    (added-dimensions dimensions dimension-mappings)))

(defn remove-dimensions!
  "Remove dimensions (by UUID) from a metric/measure. Returns the updated `:added` list."
  [metadata-type id dimension-ids]
  (let [entity             (dimension-entity metadata-type id)
        persisted-dims     (or (lib-metric/get-persisted-dimensions entity) [])
        persisted-mappings (or (lib-metric/get-persisted-dimension-mappings entity) [])
        {:keys [dimensions dimension-mappings]}
        (lib-metric/remove-dimensions persisted-dims persisted-mappings dimension-ids)]
    (save-changed-dimensions! entity persisted-dims persisted-mappings dimensions dimension-mappings)
    (added-dimensions dimensions dimension-mappings)))

(defn reorder-dimensions!
  "Persist a new ordering for a metric/measure's dimensions. `dimension-ids` is the desired order;
   dimensions not listed keep their relative order after the listed ones. Mappings are untouched.
   Returns the updated `:added` list."
  [metadata-type id dimension-ids]
  (let [entity             (dimension-entity metadata-type id)
        persisted-dims     (or (lib-metric/get-persisted-dimensions entity) [])
        persisted-mappings (or (lib-metric/get-persisted-dimension-mappings entity) [])
        dimensions         (lib-metric/reorder-dimensions persisted-dims dimension-ids)]
    (save-changed-dimensions! entity persisted-dims persisted-mappings dimensions persisted-mappings)
    (added-dimensions dimensions persisted-mappings)))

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
  "Update a single dimension's `display_name`, `description`, `default_temporal_unit`, and/or source
   column (`source` is a `{:type :field-id}`). Changing the source column is only allowed to a column
   of the same effective type. Returns the updated API dimension."
  [metadata-type id dimension-id {:keys [display_name default_temporal_unit source] :as body}]
  (let [entity             (dimension-entity metadata-type id)
        persisted-dims     (or (lib-metric/get-persisted-dimensions entity) [])
        persisted-mappings (or (lib-metric/get-persisted-dimension-mappings entity) [])
        current            (or (u/seek #(= dimension-id (:id %)) persisted-dims)
                               (throw (ex-info (tru "Dimension not found.") {:status-code 404})))
        temporal-unit      (some-> default_temporal_unit keyword)
        _                  (when (contains? body :default_temporal_unit)
                             (validate-default-temporal-unit! current temporal-unit))
        source-pair        (when source
                             (let [pair (u/seek #(= (:field-id source) (pair->field-id %))
                                                (entity-computed-pairs entity))]
                               (when-not pair
                                 (throw (ex-info (tru "Source column is not available for this metric.")
                                                 {:status-code 400})))
                               (when (and (:effective-type current)
                                          (not= (:effective-type current)
                                                (-> pair :dimension :effective-type)))
                                 (throw (ex-info (tru "Cannot change a dimension''s source column to one of a different type.")
                                                 {:status-code 400})))
                               pair))
        updates            (cond-> {}
                             (some? display_name)                    (assoc :display-name display_name)
                             (contains? body :description)           (assoc :description (:description body))
                             (contains? body :default_temporal_unit) (assoc :default-temporal-unit temporal-unit)
                             source-pair                             (assoc :source-pair source-pair))
        {:keys [dimensions dimension-mappings]}
        (lib-metric/update-dimension persisted-dims persisted-mappings dimension-id updates)]
    (save-changed-dimensions! entity persisted-dims persisted-mappings dimensions dimension-mappings)
    (some-> (u/seek #(= dimension-id (:id %)) dimensions)
            metrics.dimension/->api-dimension)))

(defn set-default-dimension!
  "Mark `dimension-id` as the entity's sole default dimension, clearing any previous default. A nil
   `dimension-id` clears the default without setting a new one, leaving the entity to render as a
   scalar. Throws a 404 when the dimension does not exist and a 400 when it is orphaned.
   Returns the updated `:added` list."
  [metadata-type id dimension-id]
  (let [entity             (dimension-entity metadata-type id)
        persisted-dims     (or (lib-metric/get-persisted-dimensions entity) [])
        persisted-mappings (or (lib-metric/get-persisted-dimension-mappings entity) [])]
    (when dimension-id
      (let [current (or (u/seek #(= dimension-id (:id %)) persisted-dims)
                        (throw (ex-info (tru "Dimension not found.") {:status-code 404})))]
        (when (= :status/orphaned (:status current))
          (throw (ex-info (tru "Cannot set an orphaned dimension as the default.")
                          {:status-code 400})))))
    (let [dimensions (lib-metric/set-default-dimension persisted-dims dimension-id)]
      (save-changed-dimensions! entity persisted-dims persisted-mappings dimensions persisted-mappings)
      (added-dimensions dimensions persisted-mappings))))
