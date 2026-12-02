(ns metabase.metrics.core
  "Core namespace for metrics functionality including dimension hydration.
   Contains persistence multimethod and orchestration logic."
  (:require
   [clojure.string :as str]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.metrics.dimension :as metrics.dimension]
   [metabase.metrics.permissions :as metrics.perms]
   [metabase.metrics.transforms :as metrics.transforms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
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

(defn- store-dimensions!
  "Store `dimensions` and `dimension-mappings` of `entity` as skeletons over the columns computed with `mp`."
  [mp entity dimensions dimension-mappings]
  (let [{:keys [dimensions dimension-mappings]}
        (lib-metric/dimension-skeletons (lib-metric/entity-dimension-pairs mp entity) dimensions dimension-mappings)]
    (save-dimensions! entity dimensions dimension-mappings)))

;;; ------------------------------------------------- Hydration -------------------------------------------------

(defn- hydrate-dimensions
  "`entities` of `metadata-type` with the `:dimensions` and `:dimension_mappings` the lib-metric provider computes,
   without writing them."
  [metadata-type entities]
  (if (empty? entities)
    entities
    (let [id->entity (u/index-by :id (lib.metadata.protocols/metadatas (lib-metric/metadata-provider)
                                                                       {:lib/type metadata-type
                                                                        :id       (into #{} (map :id) entities)}))]
      (mapv (fn [entity]
              (if-let [{:keys [dimensions dimension-mappings]} (id->entity (:id entity))]
                (assoc entity :dimensions dimensions :dimension_mappings dimension-mappings)
                entity))
            entities))))

(defn hydrate-metric-dimensions
  "`cards` with the `:dimensions` and `:dimension_mappings` of the metrics among them computed, without writing them."
  [cards]
  (hydrate-dimensions :metadata/metric cards))

(defn hydrate-measure-dimensions
  "`measures` with their `:dimensions` and `:dimension_mappings` computed, without writing them."
  [measures]
  (hydrate-dimensions :metadata/measure measures))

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
;;; Each function loads the dimensionable entity (measure / metric) by its metadata-type + id, mutates
;;; the curated dimension set, persists via `store-dimensions!`, and returns API-shaped dimensions.
;;; None of these functions performs authorization checks.

(defn- dimension-entity
  "Fetch the dimensionable entity metadata (`:metadata/metric` or `:metadata/measure`) by id with `mp`."
  [mp metadata-type id]
  (or (first (lib.metadata.protocols/metadatas mp {:lib/type metadata-type :id #{id}}))
      (throw (ex-info (tru "Not found.") {:status-code 404}))))

(defn- current-dimensions
  "The `[dimensions dimension-mappings]` an edit of `entity` fetched from the lib-metric provider starts from, its
   computed ones, so that its first edit saves them with the edit."
  [entity]
  [(or (:dimensions entity) []) (or (:dimension-mappings entity) [])])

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
  "Perm-filter persisted dims/mappings for the current user and return them as API dimensions."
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
  "List a metric/measure's curated (`:added`) dimensions and, when `with-addable?`, the columns still
   available to add (`:addable`, grouped by source table). Both are filtered by `query` (a name
   substring) and by the current user's permissions. Orphaned dimensions are omitted unless
   `include-orphaned?` is true."
  [metadata-type id {:keys [query with-addable? include-orphaned?]}]
  (let [mp                 (lib-metric/metadata-provider)
        entity             (dimension-entity mp metadata-type id)
        [current-dims current-mappings] (current-dimensions entity)
        visible            (cond-> {:dimensions         current-dims
                                    :dimension_mappings current-mappings}
                             (not include-orphaned?) without-orphaned-dimensions)
        added              (added-dimensions
                            (filterv #(search-matches? query %) (:dimensions visible))
                            (:dimension_mappings visible))]
    {:added   added
     :addable (if with-addable?
                (->> (lib-metric/addable-pairs (lib-metric/entity-dimension-pairs mp entity) current-mappings)
                     (filter #(search-matches? query (:dimension %)))
                     addable-groups)
                [])}))

(defn add-dimensions!
  "Add the given dimensions to a metric/measure. The column-derived fields and mapping are recomputed
   server-side from the submitted mapping target; only the UUID, display name, and description come
   from the request. Returns the updated `:added` list."
  [metadata-type id api-dims]
  (let [mp                 (lib-metric/metadata-provider)
        entity             (dimension-entity mp metadata-type id)
        [current-dims current-mappings] (current-dimensions entity)
        pair-by-target     (into {}
                                 (map (fn [pair]
                                        [(lib-metric/field-ref->key (-> pair :mapping :target)) pair]))
                                 (lib-metric/addable-pairs
                                  (lib-metric/entity-dimension-pairs mp entity)
                                  current-mappings))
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
        (lib-metric/add-dimensions current-dims current-mappings pairs)]
    (store-dimensions! mp entity dimensions dimension-mappings)
    (added-dimensions dimensions dimension-mappings)))

(defn remove-dimensions!
  "Remove dimensions (by UUID) from a metric/measure. Returns the updated `:added` list."
  [metadata-type id dimension-ids]
  (let [mp                 (lib-metric/metadata-provider)
        entity             (dimension-entity mp metadata-type id)
        [current-dims current-mappings] (current-dimensions entity)
        {:keys [dimensions dimension-mappings]}
        (lib-metric/remove-dimensions current-dims current-mappings dimension-ids)]
    (store-dimensions! mp entity dimensions dimension-mappings)
    (added-dimensions dimensions dimension-mappings)))

(defn reorder-dimensions!
  "Persist a new ordering for a metric/measure's dimensions. `dimension-ids` is the desired order;
   dimensions not listed keep their relative order after the listed ones. Mappings are untouched.
   Returns the updated `:added` list."
  [metadata-type id dimension-ids]
  (let [mp                 (lib-metric/metadata-provider)
        entity             (dimension-entity mp metadata-type id)
        [current-dims current-mappings] (current-dimensions entity)
        dimensions         (lib-metric/reorder-dimensions current-dims dimension-ids)]
    (store-dimensions! mp entity dimensions current-mappings)
    (added-dimensions dimensions current-mappings)))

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
  (let [mp                 (lib-metric/metadata-provider)
        entity             (dimension-entity mp metadata-type id)
        [current-dims current-mappings] (current-dimensions entity)
        current            (or (u/seek #(= dimension-id (:id %)) current-dims)
                               (throw (ex-info (tru "Dimension not found.") {:status-code 404})))
        temporal-unit      (some-> default_temporal_unit keyword)
        _                  (when (contains? body :default_temporal_unit)
                             (validate-default-temporal-unit! current temporal-unit))
        source-pair        (when source
                             (let [pair (u/seek #(= (:field-id source) (pair->field-id %))
                                                (lib-metric/entity-dimension-pairs mp entity))]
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
        (lib-metric/update-dimension current-dims current-mappings dimension-id updates)]
    (store-dimensions! mp entity dimensions dimension-mappings)
    (some-> (u/seek #(= dimension-id (:id %)) dimensions)
            metrics.dimension/->api-dimension)))

(defn set-default-dimension!
  "Mark `dimension-id` as the entity's sole default dimension, clearing any previous default. A nil
   `dimension-id` clears the default without setting a new one, leaving the entity to render as a
   scalar. Throws a 404 when the dimension does not exist and a 400 when it is orphaned.
   Returns the updated `:added` list."
  [metadata-type id dimension-id]
  (let [mp                 (lib-metric/metadata-provider)
        entity             (dimension-entity mp metadata-type id)
        [current-dims current-mappings] (current-dimensions entity)]
    (when dimension-id
      (let [current (or (u/seek #(= dimension-id (:id %)) current-dims)
                        (throw (ex-info (tru "Dimension not found.") {:status-code 404})))]
        (when (= :status/orphaned (:status current))
          (throw (ex-info (tru "Cannot set an orphaned dimension as the default.")
                          {:status-code 400})))))
    (let [dimensions (lib-metric/set-default-dimension current-dims dimension-id)]
      (store-dimensions! mp entity dimensions current-mappings)
      (added-dimensions dimensions current-mappings))))
