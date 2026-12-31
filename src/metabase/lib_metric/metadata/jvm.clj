(ns metabase.lib-metric.metadata.jvm
  "JVM implementation of MetricMetadataProvider.

   This provider enables building metric queries that span multiple databases.
   It fetches metrics from the Card table (type='metric') without database scoping,
   and routes table/column metadata requests to database-specific providers."
  (:require
   [medley.core :as m]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.db :as lib-metric.db]
   [metabase.lib-metric.dimension :as lib-metric.dimension]
   [metabase.lib-metric.dimension.jvm :as lib-metric.dimension.jvm]
   [metabase.lib-metric.metadata.provider :as provider]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.settings.core :as setting]
   [metabase.util.malli :as mu]
   [metabase.util.memoize :as memoize]
   [metabase.util.performance :as perf]))

(set! *warn-on-reflection* true)

(defn- table->database-id
  "Memoized lookup of database-id for a table-id."
  []
  (memoize/lru
   (fn [table-id]
     (lib-metric.db/table-database-id table-id))
   :lru/threshold 1000))

(mu/defn- with-dimensions :- ::lib.schema.metadata/metric
  "`metric` as its readers see it, with its dimension list under `:dimensions` and `:dimension-mappings`: its curated
  list resolved against the columns of its query, or its default list when it has no curated list (see
  [[metabase.lib-metric.dimension.jvm/metric-dimensions]])."
  [metadata-provider :- ::lib.metadata.protocols/cached-metadata-provider-with-cache
   metric            :- ::lib.schema.metadata/metric]
  ;; Computed once for each provider, so every reader of the metric from one provider sees the same list.
  (merge metric (lib/general-cached-value
                 metadata-provider
                 [::dimensions (:id metric)]
                 #(lib-metric.dimension.jvm/metric-dimensions metadata-provider metric))))

(mu/defn- without-dimensions :- ::lib.schema.metadata/metric
  "`metric` with no dimension list: for a reader that uses none."
  [metric :- ::lib.schema.metadata/metric]
  (assoc metric :dimensions nil, :dimension-mappings nil))

(defn- fetch-metrics
  "Fetch metrics matching spec, not scoped to any database, each with its dimension list computed with
   `metadata-provider` (see [[with-dimensions]]), or with none when `dimension-lists?` is false.
   Returns metrics as metadata objects with :lib/type :metadata/metric."
  [metadata-provider dimension-lists? metadata-spec]
  (try
    (perf/mapv (if dimension-lists?
                 #(with-dimensions metadata-provider %)
                 without-dimensions)
               (lib-metric.db/metrics metadata-spec))
    (catch Throwable e
      (throw (ex-info "Error fetching metrics with spec"
                      {:metadata-spec metadata-spec}
                      e)))))

(mu/defn- with-measure-dimensions :- ::lib.schema.metadata/measure
  "`measure` with its dimension list under `:dimensions` and `:dimension-mappings` (see
  [[metabase.lib-metric.dimension.jvm/measure-dimensions]])."
  [metadata-provider :- ::lib.metadata.protocols/cached-metadata-provider-with-cache
   measure           :- ::lib.schema.metadata/measure]
  (merge measure (lib/general-cached-value
                  metadata-provider
                  [::measure-dimensions (:id measure)]
                  #(lib-metric.dimension.jvm/measure-dimensions metadata-provider measure))))

(defn- fetch-measures
  "Fetch measures matching spec, not scoped to any database, each with its dimension list computed with
   `metadata-provider` (see [[with-measure-dimensions]]), or with none when `dimension-lists?` is false."
  [metadata-provider dimension-lists? metadata-spec]
  (try
    (cond->> (lib-metric.db/measures metadata-spec)
      dimension-lists? (perf/mapv #(with-measure-dimensions metadata-provider %)))
    (catch Throwable e
      (throw (ex-info "Error fetching measures with spec"
                      {:metadata-spec metadata-spec}
                      e)))))

;;; ------------------------------------------------- Dimension Fetching -------------------------------------------------

(defn- extract-dimensions-from-entity
  "Extract dimensions from a metric or measure, annotating with source info.
   Each dimension is enriched with its corresponding dimension-mapping if available.
   Dimensions are normalized after DB read to fix JSON round-trip artifacts
   (e.g. string enum values for :has-field-values, :status, :sources)."
  [entity source-type]
  (let [dims         (:dimensions entity)
        mappings     (:dimension-mappings entity)
        mappings-by-dim-id (m/index-by :dimension-id mappings)]
    (for [dim dims]
      (-> dim
          lib-metric.dimension/normalize-persisted-dimension
          (assoc :lib/type :metadata/dimension
                 :source-type source-type
                 :source-id (:id entity))
          (cond->
           (get mappings-by-dim-id (:id dim))
            (assoc :dimension-mapping (get mappings-by-dim-id (:id dim))))))))

(defn- fetch-dimensions
  "Fetch dimensions by aggregating from metrics, read with `fetch-metrics-fn`, and measures, read with
   `fetch-measures-fn`. Dimensions are extracted from their parent entities and annotated with source info."
  [fetch-metrics-fn fetch-measures-fn {id-set :id, :keys [metric-id measure-id table-ids]}]
  (let [;; Fetch from metrics if not a measure-specific query
        metric-dims (when-not measure-id
                      (let [metric-spec (cond-> {:lib/type :metadata/metric}
                                          metric-id (assoc :id #{metric-id})
                                          table-ids (assoc :table-ids table-ids))
                            metrics (fetch-metrics-fn metric-spec)]
                        (mapcat #(extract-dimensions-from-entity % :metric) metrics)))
        ;; Fetch from measures if not a metric-specific query
        measure-dims (when-not metric-id
                       (let [measure-spec (cond-> {:lib/type :metadata/measure}
                                            measure-id (assoc :id #{measure-id})
                                            table-ids  (assoc :table-ids table-ids))
                             measures (fetch-measures-fn measure-spec)]
                         (mapcat #(extract-dimensions-from-entity % :measure) measures)))
        all-dims (concat metric-dims measure-dims)]
    (cond->> all-dims
      id-set (filter #(contains? id-set (:id %)))
      true   vec)))

(mu/defn metadata-provider :- ::lib.metadata.protocols/metadata-provider
  "Create a MetricMetadataProvider for the JVM.

   This provider:
   - Has no single database context (database returns nil)
   - Fetches metrics from the Card table across all databases, each with its dimension list: its curated list
     resolved against the columns of its query, or its default list
   - Fetches measures from the Measure table across all databases, each with its dimension list
   - Fetches dimensions extracted from metrics and measures
   - Routes table/column metadata to database-specific providers
   - Uses global Metabase settings

   With `:dimension-lists?` false in `options`, metrics and measures come with no dimension list, and none is
   computed; the provider then finds no dimension either.

   `:database-provider-fn` in `options` makes the metadata provider of a Database from its id. By default, that is
   [[metabase.lib-be.core/application-database-metadata-provider]].

   Example usage:
   ```clojure
   (def mp (metadata-provider))

   ;; Returns nil - no single database
   (lib.metadata.protocols/database mp)

   ;; Fetches metrics across all databases
   (lib.metadata.protocols/metadatas mp {:lib/type :metadata/metric})

   ;; Fetches dimensions from metrics/measures
   (lib.metadata.protocols/metadatas mp {:lib/type :metadata/dimension :metric-id 1})

   ;; Routes to correct database provider for table 1
   (lib.metadata.protocols/metadatas mp {:lib/type :metadata/column :table-ids #{1}})
   ```"
  ([]
   (metadata-provider nil))
  ([{:keys [dimension-lists? database-provider-fn]
     :or   {dimension-lists?     true
            database-provider-fn lib-be/application-database-metadata-provider}} :- [:maybe
                                                                                     [:map
                                                                                      [:dimension-lists?     {:optional true} :boolean]
                                                                                      [:database-provider-fn {:optional true} fn?]]]]
   (let [table->db (table->database-id)
         db-provider-fn (memoize/lru
                         database-provider-fn
                         :lru/threshold 50)
         ;; The provider computes the dimension list of a metric or a measure with its own table and column metadata,
         ;; so its fetchers refer back to it.
         provider          (promise)
         fetch-metrics-fn  (fn [metadata-spec]
                             (fetch-metrics @provider dimension-lists? metadata-spec))
         fetch-measures-fn (fn [metadata-spec]
                             (fetch-measures @provider dimension-lists? metadata-spec))]
     (deliver provider
              (provider/metric-context-metadata-provider
               fetch-metrics-fn
               fetch-measures-fn
               (fn [metadata-spec]            ; dimension-fetcher-fn
                 (fetch-dimensions fetch-metrics-fn fetch-measures-fn metadata-spec))
               table->db
               db-provider-fn
               setting/get
               lib-metric.dimension.jvm/enrich-columns-with-has-field-values))
     @provider)))
