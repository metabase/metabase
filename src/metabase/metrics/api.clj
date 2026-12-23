(ns metabase.metrics.api
  "/api/metric endpoints."
  (:require
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.ref :as lib.schema.ref]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.db :as metrics.db]
   [metabase.metrics.dimension :as metrics.dimension]
   [metabase.metrics.permissions :as metrics.perms]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.interface :as qp.i]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.streaming :as qp.streaming]
   [metabase.request.core :as request]
   [metabase.server.core :as server]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(mr/def ::Metric
  "Schema for a Metric in list responses (without hydrated dimensions)."
  [:map
   [:id            ms/PositiveInt]
   [:name          :string]
   [:description   [:maybe :string]]
   [:collection_id [:maybe ms/PositiveInt]]
   [:collection    {:optional true} [:maybe [:map
                                             [:id [:maybe ms/PositiveInt]]
                                             [:name :string]]]]])

(mr/def ::MetricWithDimensions
  "Schema for a Metric with hydrated dimensions (returned from GET /:id). Dimensions and mappings
  reference the wire-annotated schemas in [[metabase.metrics.dimension]]: the handler returns them
  in the internal kebab-case shape, is validated against it, and `defendpoint` encodes them to the
  snake_case wire shape on the way out."
  [:merge
   ::Metric
   [:map
    [:dimensions           [:sequential ::metrics.dimension/dimension]]
    [:dimension_mappings   [:sequential ::metrics.dimension/dimension-mapping]]
    [:dataset_query        {:optional true} [:maybe ::lib-be.schema/maybe-legacy-or-empty-query]]
    [:database_id          {:optional true} [:maybe ms/PositiveInt]]
    [:result_column_name   {:optional true} [:maybe :string]]]])

(defn- count-metrics []
  (metrics.db/visible-metric-card-count))

(defn- select-metrics [limit offset]
  (-> (metrics.db/visible-metric-cards-page limit offset)
      (t2/hydrate :collection)))

(api.macros/defendpoint :get "/"
  :- [:map
      [:total  ms/IntGreaterThanOrEqualToZero]
      [:limit  ms/PositiveInt]
      [:offset ms/IntGreaterThanOrEqualToZero]
      [:data   [:sequential ::Metric]]]
  "Get a list of metrics.

  Returns metrics (Cards with type='metric') that the current user has read access to,
  filtered by collection visibility permissions."
  {:paging [:limit :offset]}
  []
  (let [limit   (or (request/limit) 500)
        offset  (or (request/offset) 0)
        total   (count-metrics)
        metrics (->> (select-metrics limit offset)
                     (mapv #(select-keys % [:id :name :description :collection_id :collection])))]
    {:total  total
     :limit  limit
     :offset offset
     :data   metrics}))

(mu/defn- hydrated-metric [id :- ms/PositiveInt
                           include-orphaned? :- :boolean]
  (let [card (api/read-check (metrics.db/metric-card id))]
    (cond-> (-> (first (metrics/with-dimensions [card]))
                ;; The stored list is not part of the response: `:dimensions` holds what it resolves to.
                (dissoc :curated_dimensions)
                metrics.perms/filter-dimensions-for-user
                (update :dimensions #(or % []))
                (update :dimension_mappings #(or % [])))
      (not include-orphaned?) metrics/without-orphaned-dimensions)))

(api.macros/defendpoint :get "/:id" :- ::MetricWithDimensions
  "Fetch a `Metric` with ID.

  Returns the metric with hydrated dimensions and dimension mappings; the `::MetricWithDimensions`
  schema encodes them to the snake_case wire shape at the `defendpoint` edge."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   {:keys [include-orphaned]} :- [:map {:closed true}
                                  [:include-orphaned {:optional true} [:maybe ms/BooleanValue]]]]
  (let [metric (hydrated-metric id (boolean include-orphaned))]
    (assoc metric :result_column_name (metrics/aggregation-column-name (:database_id metric) (:dataset_query metric)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          POST /api/metric/dataset                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

;;; ------------------------------------------------- Expression Helpers --------------------------------------------------

(defn- collect-expression-uuids
  "Collect all :lib/uuid values from leaf nodes in an expression tree."
  [expr]
  (mapv lib-metric/expression-leaf-uuid (lib-metric/expression-leaves expr)))

(defn- collect-expression-leaves
  "Collect [type id] pairs from leaf nodes in an expression tree."
  [expr]
  (mapv (juxt lib-metric/expression-leaf-type lib-metric/expression-leaf-id)
        (lib-metric/expression-leaves expr)))

(mr/def ::Definition
  "Schema for the definition object within a dataset request.
   Uses expression-based contract for metric math support."
  [:and
   [:map {:closed true}
    [:expression  ::lib-metric.schema/metric-math-expression]
    [:filters     {:optional true} [:maybe ::lib-metric.schema/instance-filters]]
    [:projections {:optional true} [:maybe ::lib-metric.schema/typed-projections]]]
   [:fn {:error/message "Expression must contain at least one metric or measure"}
    (fn [{:keys [expression]}]
      (seq (collect-expression-leaves expression)))]
   [:fn {:error/message "All :lib/uuid values in expression must be unique"}
    (fn [{:keys [expression]}]
      (let [uuids (collect-expression-uuids expression)]
        (= (count uuids) (count (set uuids)))))]
   [:fn {:error/message "Filter :lib/uuid values must reference UUIDs from expression"}
    (fn [{:keys [expression filters]}]
      (let [expr-uuids (set (collect-expression-uuids expression))]
        (every? #(contains? expr-uuids (:lib/uuid %)) (or filters []))))]
   [:fn {:error/message "Projection :lib/uuid values must reference UUIDs from expression"}
    (fn [{:keys [expression projections]}]
      (let [expr-uuids (set (collect-expression-uuids expression))]
        (every? #(contains? expr-uuids (:lib/uuid %)) (or projections []))))]])

(mr/def ::DatasetRequest
  "Schema for POST /dataset request body."
  [:map {:closed true}
   [:definition ::Definition]])

(mr/def ::RemappedValueResponse
  "Response schema for dimension remapping endpoint.
   Returns [value] if no remapping, or [value, display-name] if remapped."
  [:or
   [:tuple :any]
   [:tuple :any :string]])

(mr/def ::DatasetResponse
  "Schema for POST /dataset response."
  [:map
   [:status    [:enum :completed "completed"]]
   [:data      [:map
                [:cols [:sequential :any]]
                [:rows [:sequential :any]]]]
   [:row_count ms/IntGreaterThanOrEqualToZero]])

(mu/defn- measure-pre-existing? :- :boolean
  "Whether `measure` was created before the required filter of its Table was set."
  [{:keys [definition], table-id :table_id, created-at :created_at} :- (ms/InstanceOf :model/Measure)]
  (lib-be/pre-existing-question? (lib.metadata/table definition table-id) created-at definition))

(defn- check-expression-permissions
  "Verify permissions for each expression leaf and return how its query runs, keyed by UUID: `{:card-id id}` for a
  metric, `{:skip-required-filter-check? boolean}` for a measure."
  [expression]
  (let [leaves         (lib-metric/expression-leaves expression)
        leaf-ids       (fn [leaf-type]
                         (into [] (comp (filter #(= leaf-type (lib-metric/expression-leaf-type %)))
                                        (map lib-metric/expression-leaf-id)
                                        (distinct))
                               leaves))
        id->metric     (into {} (map (juxt :id identity))
                             (t2/hydrate (metrics.db/metric-cards-by-ids (leaf-ids :metric)) :can_read))
        id->measure    (into {} (map (juxt :id identity))
                             (t2/hydrate (metrics.db/measures-by-ids (leaf-ids :measure)) :can_query))]
    (into {}
          (map (fn [leaf]
                 (let [source-type (lib-metric/expression-leaf-type leaf)
                       source-id   (lib-metric/expression-leaf-id leaf)]
                   [(lib-metric/expression-leaf-uuid leaf)
                    (case source-type
                      :metric  (do
                                 (api/read-check (get id->metric source-id))
                                 {:card-id source-id})
                      :measure (let [measure (api/query-check (get id->measure source-id))]
                                 {:skip-required-filter-check? (measure-pre-existing? measure)}))])))
          leaves)))

(mu/defn- definition-metadata-provider :- ::lib.schema.metadata/metadata-provider
  "The metadata provider to plan `definition` with. A definition with no filters and no projections uses no dimension,
  so its provider computes no dimension list for the metrics of its expression."
  [{:keys [filters projections]} :- ::Definition]
  (lib-metric/metadata-provider {:dimension-lists? (boolean (or (seq filters) (seq projections)))}))

(defn- from-api-definition
  "Create a MetricDefinition from API definition parameters.

   The definition map is passed through directly as the internal MetricDefinition,
   since the API format and internal format now match.

   Referenced entities must be permission-checked before calling this function."
  [provider definition]
  (let [{:keys [expression filters projections]} definition]
    {:lib/type          :metric/definition
     :expression        expression
     :filters           (or filters [])
     :projections       (or projections [])
     :metadata-provider provider}))

(defn- with-metric-exec-info
  "Attach `:executed-by`/`:context` to a metric-plan MBQL query so that
  [[metabase.query-processor.middleware.process-userland-query]] will write a
  `QueryExecution` row. Without this, the middleware logs
  \"Cannot save QueryExecution, missing :context\" and skips the insert."
  [query]
  (update query :info merge {:executed-by api/*current-user-id*
                             :context     :metric}))

(defn- process-leaf-query
  ([query {:keys [card-id skip-required-filter-check?]}]
   (binding [qp.perms/*card-id*                card-id
             qp.i/*check-required-filter*      true
             qp.i/*skip-required-filter-check* skip-required-filter-check?]
     (qp/process-query (qp/userland-query (with-metric-exec-info query)))))
  ([query {:keys [card-id skip-required-filter-check?]} rff]
   (binding [qp.perms/*card-id*                card-id
             qp.i/*check-required-filter*      true
             qp.i/*skip-required-filter-check* skip-required-filter-check?]
     (qp/process-query (qp/userland-query (with-metric-exec-info query)) rff))))

(defn- execute-leaf-queries
  "Execute all leaf queries in parallel, collecting results eagerly.
   Must be called OUTSIDE streaming context to avoid JSON writer conflicts.
  Returns {uuid -> qp-result}."
  [leaves uuid->run-info]
  (letfn [(run-leaf [[uuid leaf-plan]]
            (process-leaf-query (:leaf/mbql leaf-plan) (get uuid->run-info uuid)))]
    (if (mdb/in-transaction?)
      ;; A transaction owns one connection, and `future` conveys that binding to each thread. Parallel leaves
      ;; would therefore interleave app DB writes and savepoints on the same session; one thread's rollback can
      ;; invalidate its siblings' savepoints. Only tests run this code within a transaction. During a request,
      ;; each future obtains its own pooled connection.
      (into {} (map (fn [leaf] [(first leaf) (run-leaf leaf)])) leaves)
      (let [uuid->future (into {}
                               (map (fn [leaf] [(first leaf) (future (run-leaf leaf))]))
                               leaves)]
        (into {}
              (map (fn [[uuid f]] [uuid @f]))
              uuid->future)))))

(mu/defn- first-rejected-result :- [:maybe :map]
  "The first of the results of `uuids`, in their order, that failed with a 400, or nil."
  [uuids        :- [:sequential :string]
   uuid->result :- [:map-of :string :map]]
  (m/find-first #(and (= :failed (:status %))
                      (= 400 (get-in % [:ex-data :status-code])))
                (map uuid->result uuids)))

(defn- stream-arithmetic-results
  "Join leaf results and stream the computed output through the QP reduce pipeline.
   Called INSIDE streaming context with the rff."
  [{:keys [plan/expression plan/breakout-count]} uuid->result rff]
  (let [{:keys [cols rows]} (lib-metric/join-and-compute expression uuid->result breakout-count)
        reducible (reify clojure.lang.IReduceInit
                    (reduce [_ rf init]
                      (reduce rf init rows)))]
    (qp.pipeline/*reduce* (qp.pipeline/count-success-rff rff false) {:cols cols} reducible)))

(api.macros/defendpoint :post "/dataset"
  :- (server/streaming-response-schema ::DatasetResponse)
  "Execute a metric or measure-based query and stream the results.

   Request body requires a `definition` object containing:
   - expression: A metric math expression tree (leaf reference or arithmetic)
     Examples: [:metric {:lib/uuid \"a\"} 42], [:- {} [:metric {:lib/uuid \"a\"} 1] [:metric {:lib/uuid \"b\"} 2]]
   - filters (optional): Per-instance filters keyed by :lib/uuid from the expression
   - projections (optional): Typed projections keyed by source type and ID"
  [_route-params
   _query-params
   {:keys [definition]} :- ::DatasetRequest]
  (let [uuid->run-info (check-expression-permissions (:expression definition))
        definition     (from-api-definition (definition-metadata-provider definition) definition)
        plan           (lib-metric/->query-plan definition {:limit 10000})]
    (if (= :leaf (:plan/type plan))
      (qp.streaming/streaming-response [rff :api]
        (process-leaf-query (:plan/mbql plan) (some-> uuid->run-info vals first) rff))
      ;; Arithmetic: execute leaf queries BEFORE streaming to avoid JSON writer conflicts
      (let [uuid->result (execute-leaf-queries (:plan/leaves plan) uuid->run-info)]
        (qp.streaming/streaming-response [rff :api]
          ;; a returned failed result is written with its status code
          (or (first-rejected-result (collect-expression-uuids (:expression definition)) uuid->result)
              (stream-arithmetic-results plan uuid->result rff)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Dimension Value Endpoints                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(mr/def ::BreakoutValuesResponse
  [:map
   [:values [:sequential :any]]
   [:col    :map]])

(api.macros/defendpoint :post "/breakout-values" :- ::BreakoutValuesResponse
  "Fetch distinct breakout dimension values for a metric or measure definition.
   Accepts the same definition format as POST /dataset.
   Returns extracted values and column metadata for the breakout dimension."
  [_route-params
   _query-params
   {:keys [definition]} :- ::DatasetRequest]
  (let [uuid->run-info (check-expression-permissions (:expression definition))
        definition     (from-api-definition (definition-metadata-provider definition) definition)
        plan           (lib-metric/->query-plan definition {:limit 100 :values-only true})
        result         (process-leaf-query (:plan/mbql plan) (some-> uuid->run-info vals first))
        col        (first (get-in result [:data :cols]))
        values     (mapv first (get-in result [:data :rows]))]
    {:values values
     :col    (or col {})}))

(api.macros/defendpoint :get "/:id/dimension/:dimension-key/values"
  :- ms/FieldValuesResult
  "Fetch values for a dimension of a metric.

   Returns field values in the same format as the field values API:
   - values: list of [value] or [value, display-name] tuples
   - field_id: the underlying field ID
   - has_more_values: boolean indicating if there are more values"
  [{:keys [id dimension-key]} :- [:map {:closed true}
                                  [:id            ms/PositiveInt]
                                  [:dimension-key ms/UUIDString]]]
  (let [metric (hydrated-metric id false)]
    (metrics/dimension-values
     (:dimensions metric)
     (:dimension_mappings metric)
     dimension-key)))

(api.macros/defendpoint :get "/:id/dimension/:dimension-key/search"
  :- [:sequential [:vector :string]]
  "Search for values of a dimension that contain the query string.

   Returns field values matching the search query in the same format as the field values API."
  [{:keys [id dimension-key]} :- [:map {:closed true}
                                  [:id            ms/PositiveInt]
                                  [:dimension-key ms/UUIDString]]
   {:keys [query]}            :- [:map {:closed true} [:query ms/NonBlankString]]]
  (let [metric (hydrated-metric id false)]
    (metrics/dimension-search-values
     (:dimensions metric)
     (:dimension_mappings metric)
     dimension-key
     query)))

(api.macros/defendpoint :get "/:id/dimension/:dimension-key/remapping"
  :- ::RemappedValueResponse
  "Fetch remapped value for a specific dimension value.

   Returns a pair [value, display-name] if remapping exists, or [value] otherwise."
  [{:keys [id dimension-key]} :- [:map {:closed true}
                                  [:id            ms/PositiveInt]
                                  [:dimension-key ms/UUIDString]]
   {:keys [value]}             :- [:map {:closed true} [:value :string]]]
  (let [metric (hydrated-metric id false)]
    (metrics/dimension-remapped-value
     (:dimensions metric)
     (:dimension_mappings metric)
     dimension-key
     value)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Dimension CRUD Endpoints                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- read-check-metric! [id]
  (api/read-check (metrics.db/metric-card id)))

(defn- write-check-metric! [id]
  (api/write-check (metrics.db/metric-card id)))

(api.macros/defendpoint :get "/:id/dimension"
  :- [:map
      [:added   [:sequential :map]]
      [:addable [:sequential :map]]]
  "List a metric's dimensions: its curated list, or its default list when it has none. With
  `with-addable=true`, also list the columns that can still be added, grouped by source table. Both lists leave out
  what the current user may not see, and both can be filtered with a `query` name substring."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   {:keys [query with-addable include-orphaned]} :- [:map {:closed true}
                                                     [:query            {:optional true} [:maybe :string]]
                                                     [:with-addable     {:optional true} [:maybe ms/BooleanValue]]
                                                     [:include-orphaned {:optional true} [:maybe ms/BooleanValue]]]]
  (read-check-metric! id)
  (metrics/list-dimensions id {:query             query
                               :with-addable?     (boolean with-addable)
                               :include-orphaned? (boolean include-orphaned)}))

(api.macros/defendpoint :post "/:id/dimension/add"
  :- [:sequential :map]
  "Add dimensions to a metric. Each entry carries its UUID and mapping target; the column-derived fields and mapping
  are recomputed server-side.

  Returns the updated list of dimensions."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   {:keys [dimensions]} :- [:map {:closed true}
                            [:dimensions [:sequential [:map {:closed true}
                                                       [:id             ::lib-metric.schema/dimension-id]
                                                       [:display_name   {:optional true} ms/NonBlankString]
                                                       [:description    {:optional true} [:maybe :string]]
                                                       ;; This is not `::lib-metric.schema/dimension-mapping.target`
                                                       ;; because `field-ref->key` strips `:base-type`, which is
                                                       ;; required for name-based refs (#85634).
                                                       [:mapping_target [:tuple
                                                                         [:= {:decode/normalize lib.schema.common/normalize-keyword} :field]
                                                                         [:ref ::lib.schema.ref/field.options]
                                                                         [:or ::lib.schema.common/non-blank-string ::lib.schema.id/field]]]]]]]]
  (write-check-metric! id)
  (metrics/add-dimensions! id dimensions))

(api.macros/defendpoint :post "/:id/dimension/remove"
  :- [:sequential :map]
  "Remove dimensions (by UUID) from a metric. Returns the updated list of added dimensions."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   {:keys [dimension_ids]} :- [:map {:closed true} [:dimension_ids [:sequential ms/NonBlankString]]]]
  (write-check-metric! id)
  (metrics/remove-dimensions! id dimension_ids))

(api.macros/defendpoint :post "/:id/dimension/set-default"
  :- [:sequential :map]
  "Mark exactly one dimension as the metric's default, clearing any previous default. A null
  `dimension_id` clears the default without setting a new one, so the metric renders as a scalar.
  Returns the updated list of added dimensions."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   {:keys [dimension_id]} :- [:map {:closed true} [:dimension_id [:maybe ms/NonBlankString]]]]
  (write-check-metric! id)
  (metrics/set-default-dimension! id dimension_id))

(api.macros/defendpoint :post "/:id/dimension/reorder"
  :- [:sequential :map]
  "Persist a new ordering for a metric's dimensions. `dimension_ids` is the desired order; dimensions
  not listed keep their relative order after the listed ones. Returns the updated list of added
  dimensions."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   {:keys [dimension_ids]} :- [:map {:closed true} [:dimension_ids [:sequential ms/NonBlankString]]]]
  (write-check-metric! id)
  (metrics/reorder-dimensions! id dimension_ids))

(api.macros/defendpoint :post "/:id/dimension/:dimension-key"
  :- :map
  "Update a metric dimension's `display_name`, `description`, `default_temporal_unit`, and/or source
  column.

  `source` is a `{type, field-id}`; the new column must have the same effective type."
  [{:keys [id dimension-key]} :- [:map {:closed true}
                                  [:id            ms/PositiveInt]
                                  [:dimension-key ms/UUIDString]]
   _query-params
   body :- [:map {:closed true}
            [:display_name {:optional true} ms/NonBlankString]
            [:description  {:optional true} [:maybe :string]]
            [:default_temporal_unit {:optional true} ms/NonBlankString]
            [:source       {:optional true} [:maybe [:map {:closed true} [:field-id ms/PositiveInt]]]]]]
  (write-check-metric! id)
  (metrics/update-dimension! id dimension-key body))
