(ns metabase.explorations.query-plan.context
  "Build the context map handed to the query planners, and the per-row
  contexts the runner uses to finalize pending `ExplorationQuery` rows at
  execution time (see [[build-row-context]]).

  Takes a thread plus its metric and dimension selections, hydrates them
  against the application metadata provider, and computes the per-pair
  applicability (dimension target resolves on the metric Card) so a planner
  doesn't emit pairs the variant builders would just reject.

  This namespace exists to keep `metabase.explorations.query-plan` (the
  orchestrator) focused on the plan/materialize loop — hydration and
  applicability are their own concern."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.explorations.blocks :as explorations.blocks]
   [metabase.explorations.db :as explorations.db]
   [metabase.explorations.models.exploration-block :as block]
   [metabase.explorations.query-plan.mbql :as qp.mbql]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.permissions.core :as perms]
   [metabase.util :as u]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(defn- aggregation-summary
  "Compact human label for a metric's aggregation — e.g. `count(*)`,
  `sum(revenue)`, `avg(latency_ms)`. Falls back to a generic `aggregation`
  string when `base-query` is nil (the dataset query couldn't be normalized) or
  carries no readable aggregation."
  [base-query]
  (or (when base-query
        (try
          (when-let [agg (first (lib/aggregations base-query))]
            (lib/display-name base-query agg))
          (catch Exception _ nil)))
      "aggregation"))

(defn- segment-blurbs
  "List of `{:id :name :description}` for the metric Card's available segments,
  resolved against `base-query`. Empty when none."
  [base-query]
  (if base-query
    (try
      (mapv (fn [seg]
              {:id          (:id seg)
               :name        (:name seg)
               :description (:description seg)})
            (lib/available-segments base-query))
      (catch Exception _ []))
    []))

(defn- column-fingerprint-for-target
  "Resolve `target` against `base-query`'s breakoutable columns and return the
  resolved column's `:fingerprint` (or nil). Thread-dim rows don't carry
  fingerprints — the metadata provider does, via the underlying Field. Without
  this lookup, categorical-dim cardinality probes (`effective-cardinality`)
  always come up nil for text dims, so cardinality-gated eligibility heuristics
  (`default-eligible?`, `time-facet-eligible?`) always disqualify and every
  categorical dim falls through to `top-n-other`."
  [base-query columns target]
  (try
    (let [ref-clause (qp.mbql/normalize-target-ref target)
          col        (lib/find-matching-column base-query -1 ref-clause columns)]
      (:fingerprint col))
    (catch Exception _ nil)))

(defn- applicability
  "For each chosen `dim`, decide whether it has a resolvable target on
  `card`'s `dimension_mappings`. Returns
  `{dimension_id {:target :dim}}` keyed by dim id. The dim
  is enriched with the resolved column's `:fingerprint`, looked up through
  the metadata provider — bare thread-dim rows don't store fingerprints, so
  categorical-cardinality probes have nothing to read without this lookup."
  [dim-by-id metric base-query]
  (let [mappings (:dimension_mappings metric)
        columns  (when base-query (lib/breakoutable-columns base-query))]
    (into {}
          (keep (fn [[dim-id dim]]
                  (when-let [target (qp.mbql/find-dimension-target dim-id mappings)]
                    (let [fp   (when base-query
                                 (column-fingerprint-for-target base-query columns target))
                          dim' (cond-> dim fp (assoc :fingerprint fp))]
                      [dim-id {:target target :dim dim'}]))))
          dim-by-id)))

(defn- metric-context
  "Per-metric entry for [[metric-and-dim-context]]'s `:metrics` list."
  [tm card mp dim-by-id]
  (let [base-query           (try (lib/query mp (:dataset_query card)) (catch Exception _ nil))
        appl                 (applicability dim-by-id tm base-query)
        default-temp         (when base-query
                               (qp.mbql/default-time-dimension-col base-query card))]
    {:metric-id                         (:card_id tm)
     :card                              card
     :mp                                mp
     :applicability                     appl
     :default-temporal-breakout-summary (when-let [[_col unit display-name] default-temp]
                                          {:column display-name
                                           :unit   (name unit)})
     :segments                          (segment-blurbs base-query)
     :name                              (:name card)
     :description                       (some-> (:description card) str/trim not-empty)
     :aggregation                       (aggregation-summary base-query)
     :result-column-name                (when base-query
                                          (metrics/query-aggregation-column-name base-query))}))

(defn- block-context
  "Per-block entry for [[metric-and-dim-context]]'s `:blocks` list. Hydrates this block's
  metrics + dims (against the shared `cards` / `mp-by-db` lookups so a Card chosen in more
  than one block is hydrated only once), snapshots per-(metric, dim) applicability, and
  builds the per-dim `:applicable-to` lists — all scoped to this block, so the planners
  only ever cross metrics with dimensions that co-occur in the same block.

  `block` is an `ExplorationBlock` row: `{:id :metrics [...] :dimensions [...]}`,
  where `:metrics` entries carry `{:card_id :dimension_mappings}` and `:dimensions` entries
  carry the dim snapshot."
  [block cards mp-by-db]
  (let [block-metrics (:metrics block)
        block-dims    (:dimensions block)
        dim-by-id     (u/index-by :dimension-id block-dims)
        metrics       (into []
                            (keep (fn [tm]
                                    (when-let [card (get cards (:card_id tm))]
                                      (metric-context tm card (mp-by-db (:database_id card)) dim-by-id))))
                            block-metrics)
        ;; Build per-dim applicable-to lists by inverting applicability.
        applicable-to (reduce (fn [acc m]
                                (reduce (fn [acc2 dim-id]
                                          (update acc2 dim-id (fnil conj []) (:metric-id m)))
                                        acc
                                        (keys (:applicability m))))
                              {}
                              metrics)
        ;; Take the per-dim enriched dim from the first metric whose applicability
        ;; resolves it — that copy carries the column `:fingerprint` looked up through
        ;; the metadata provider. Dims that resolve on no metric in this block are
        ;; dropped: nothing can be charted from them here, so surfacing them to a
        ;; planner would just be noise.
        enriched-by-id (into {}
                             (keep (fn [dim-id]
                                     (when-let [d (some #(get-in % [:applicability dim-id :dim]) metrics)]
                                       [dim-id d])))
                             (keys dim-by-id))
        dimensions    (vec
                       (for [td block-dims
                             :let [dim-id   (:dimension-id td)
                                   dim      (get enriched-by-id dim-id)
                                   [k _]    (qp.mbql/default-bucket-for-dim dim)
                                   binned?  (= k :binning)]
                             :when dim]
                         {:dimension-id   dim-id
                          :dim            dim
                          :display-name   (block/dimension-label dim)
                          :effective-type (:effective-type dim)
                          :semantic-type  (:semantic-type dim)
                          ;; effective-cardinality returns the bin count for auto-binned
                          ;; numerics (so a planner sees the chart-width number, not the
                          ;; raw fingerprint distinct-count which can be huge).
                          :distinct-count (qp.mbql/effective-cardinality dim)
                          :auto-binned?   binned?
                          :numeric-min    (get-in dim [:fingerprint :type :type/Number :min])
                          :numeric-max    (get-in dim [:fingerprint :type :type/Number :max])
                          :applicable-to  (vec (get applicable-to dim-id []))}))]
    {:block-id      (:id block)
     :name          (explorations.blocks/block-display-name
                     block (update-vals cards :name))
     :metrics       metrics
     :dimensions    dimensions
     :applicability (u/index-by :metric-id :applicability metrics)}))

(defn metric-and-dim-context
  "Hydrate the metric Cards once across all `blocks`, then snapshot per-block,
  per-(metric, dim) applicability and the lookup tables the orchestrator needs at
  materialization time. Each block is one Research-plan area; the planners cross a block's
  metrics only with that same block's dimensions.

  `blocks` is the thread's `ExplorationBlock` rows
  (`{:id :metrics [...] :dimensions [...]}`). Returns

    {:blocks [{:block-id      <id>
               :name          <block name>
               :metrics       [{:metric-id ... :card ... :mp ... :segments [...] ...} ...]
               :dimensions    [{:dimension-id ... :dim ... :applicable-to [metric-id ...]} ...]
               :applicability {metric-id {dimension-id {:target :dim}}}}
              ...]}

  The underlying Card is hydrated with the columns the variant builders need
  (`:id :name :description :database_id :dataset_query :dimensions :dimension_mappings`),
  once per Card even when it appears in several blocks."
  [blocks]
  (let [card-ids (distinct (mapcat #(map :card_id (:metrics %)) blocks))
        ;; The planners read only the default dimension off a Card: the other dimensions come from the block.
        cards    (when (seq card-ids)
                   (u/index-by :id (metrics/with-default-dimension
                                     (vals (explorations.db/metric-cards-by-id card-ids)))))
        mp-by-db (memoize (fn [db-id] (lib-be/application-database-metadata-provider db-id)))]
    {:blocks (mapv #(block-context % cards mp-by-db) blocks)}))

(defn- filter-ref-from-click
  "Given a normalized click ref and its resolved metric-query column, return a filter target with
  the click's temporal bucket or numeric binning applied so `= value` matches the clicked point."
  [ref-clause col]
  (let [target  (or col ref-clause)
        unit    (lib/raw-temporal-bucket ref-clause)
        ;; Use raw options from the click ref — [[lib/binning]] enriches with a :metadata-fn that
        ;; cannot be Nippy-frozen when the filtered query is cached.
        binning (:binning (lib/options ref-clause))]
    (cond
      unit    (lib/with-temporal-bucket target unit)
      binning (lib/with-binning target binning)
      :else   target)))

(defn- block-dims-by-field-id
  "Index block dimensions by the integer Field id of their mapping `:target`, given a
  prebuilt `{dimension_id → target}` index. Used to resolve an explore-filter `field_ref` to a
  dim without per-dim lib column matching."
  [block-dimensions target-by-dim-id]
  (into {}
        (for [dim block-dimensions
              :let [fid (some-> (get target-by-dim-id (:dimension-id dim))
                                qp.mbql/target-field-id)]
              :when fid]
          [fid dim])))

(defn- dimension-for-explore-filter
  "Match `filter-spec` to one of the block's dimensions via the metric's `:dimension_mappings`,
  comparing on Field id."
  [block-dims-by-fid {:keys [field_ref]}]
  (when-let [fid (qp.mbql/target-field-id field_ref)]
    (get block-dims-by-fid fid)))

(defn- explore-filter-column-display-name
  "Fallback label from the metric query column when no block dim matched the filter. Returns nil on
  `lib/query` and `lib/find-matching-column` exceptions to keep it best-effort."
  [mp card filter-spec]
  (try
    (let [base       (lib/query mp (:dataset_query card))
          ref-clause (qp.mbql/normalize-target-ref (:field_ref filter-spec))
          col        (lib/find-matching-column base -1 ref-clause
                                               (lib/breakoutable-columns base))]
      (when col (lib/display-name base col)))
    (catch Exception _ nil)))

(defn- explore-filter-dimension-name
  "Resolve the dimension label for one explore filter given a prebuilt field-id → dim index."
  [mp card block-dims-by-fid filter-spec]
  (or (some-> (dimension-for-explore-filter block-dims-by-fid filter-spec)
              block/dimension-label)
      (explore-filter-column-display-name mp card filter-spec)))

(defn- expression-ref-name
  "The expression name of `field-ref` when it is an `:expression` ref, else nil. `normalize-target-ref`
  is total (nil/value, never throws) and `nth` has a default, so a malformed ref yields nil."
  [field-ref]
  (let [ref-clause (qp.mbql/normalize-target-ref field-ref)]
    (when (and (vector? ref-clause) (= :expression (first ref-clause)))
      (nth ref-clause 2 nil))))

(defn- explore-filter-dimension-target
  "Map a `top-n-other` bar's synthetic CASE-expression click ref back to its dimension's real
  `:target`, so the drilled filter scopes the actual column. Returns `nil` when `field-ref` isn't such
  an expression.

  - `block-dimensions`: the block's dimension selections, with `:dimension-id` and `:display-name`
                        (when set)
  - `target-by-dim-id`: a map `{dimension-id target}`."
  [block-dimensions target-by-dim-id field-ref]
  (when-let [expr-name (expression-ref-name field-ref)]
    (some (fn [dim]
            (when (= expr-name (or (block/dimension-label dim) "value"))
              (get target-by-dim-id (:dimension-id dim))))
          block-dimensions)))

(defn enrich-explore-filters
  "Normalize and label each request filter. A `top-n-other` bucket's click ref is a synthetic
  expression that exists only on the variant query; remap it to its underlying dimension target
  first, so the drill scopes the real column and the Field-id label lookup below can resolve it.
  Then stamp the BE-computed `:dimension_name` (the dim's curated [[block/dimension-label]],
  falling back to the metric query column display name), preserving the FE-supplied
  `:display_value` when present."
  [mp card block metric-selection explore-filters]
  (let [block-dims        (or (:dimensions block) [])
        target-by-dim-id  (qp.mbql/index-dimension-targets (:dimension_mappings metric-selection))
        block-dims-by-fid (block-dims-by-field-id block-dims target-by-dim-id)]
    (mapv (fn [filter-spec]
            (let [target         (explore-filter-dimension-target block-dims target-by-dim-id
                                                                  (:field_ref filter-spec))
                  filter-spec    (cond-> filter-spec
                                   target (assoc :field_ref target))
                  dimension-name (explore-filter-dimension-name mp card
                                                                block-dims-by-fid filter-spec)]
              (cond-> filter-spec
                dimension-name (assoc :dimension_name dimension-name))))
          explore-filters)))

(defn- explore-filter-clause
  "Build the Lib filter clause for one explore-filter spec. Equality filters use `lib/=`;
  range filters use `lib/between` with ordered bounds."
  [fref {:keys [operator value values] :as filter-spec}]
  (case operator
    "="
    (lib/= fref value)

    "between"
    (let [[min-v max-v] (sort values)]
      (lib/between fref min-v max-v))

    (throw (ex-info "Unknown explore filter operator"
                    {:operator operator :filter-spec filter-spec}))))

(defn- apply-single-explore-filter
  "Apply one explore-filter spec to `card`'s `dataset_query`."
  [mp card {:keys [field_ref] :as filter-spec}]
  (when-not field_ref
    (throw (ex-info "Explore filter missing :field_ref" {:filter-spec filter-spec})))
  (let [base       (lib/query mp (:dataset_query card))
        ref-clause (qp.mbql/normalize-target-ref field_ref)
        col        (or (lib/find-matching-column base -1 ref-clause
                                                 (lib/breakoutable-columns base))
                       (throw (ex-info "Could not resolve explore filter field ref on metric query"
                                       {:field-ref field_ref})))
        fref       (filter-ref-from-click ref-clause col)
        filtered   (lib/filter base (explore-filter-clause fref filter-spec))]
    (assoc card :dataset_query filtered)))

(defn- apply-explore-filters
  "When the block's metric selection carries `:explore_filters` (added by the \"Explore further\"
  chart drill), scope the metric Card's `dataset_query` to each explore filter in order so
  *every* variant built from it inherits the segment — a single injection point, since all the
  variant builders re-wrap `(lib/query mp (:dataset_query card))`. Returns `card` untouched when
  there are no filters."
  [mp card explore-filters]
  (reduce (fn [card' ef]
            (apply-single-explore-filter mp card' ef))
          card
          explore-filters))

(mu/defn- apply-required-filter-default :- [:map
                                            [:card           [:map [:dataset_query :map]]]
                                            [:default-filter [:maybe ::lib.schema.expression/boolean]]]
  "The metric `:card` with the default of the starting Table's required filter added to its `dataset_query`, and that
  `:default-filter`, which is nil when the query needs none. Throws a 400 when the rule has no default value that fits
  the field, or when the current user's column sandbox hides the field, which the default would show."
  [mp   :- ::lib.schema.metadata/metadata-provider
   card :- [:map [:dataset_query :map]]]
  (let [query (lib/query mp (:dataset_query card))]
    (if-let [violation (lib/required-filter-violation query)]
      (let [visible?                    (perms/sandbox-keeps-field? (:field violation))
            {:keys [query needs-value]} (lib/apply-required-filter-default query)]
        (when (or needs-value (not visible?))
          (throw (lib/required-filter-violation-error violation visible?)))
        {:card           (assoc card :dataset_query query)
         :default-filter (m/find-first #(lib/required-filter-clause? query 0 %) (lib/filters query 0))})
      {:card card, :default-filter nil})))

(mu/defn default-filter-name :- [:maybe :string]
  "The display name, in the current user's locale, of the default filter that was added to an ExplorationQuery, or nil
  when none was added."
  [{:keys [database_id dataset_query params]} :- [:map [:params {:optional true} [:maybe :map]]]]
  (when-let [default-filter (:default_filter params)]
    (lib/display-name (lib/query (lib-be/application-database-metadata-provider database_id) dataset_query)
                      (lib/normalize ::lib.schema.expression/boolean default-filter))))

(defn build-row-context
  "Resolve everything the variant multimethods need to finalize a single
  pending `ExplorationQuery` row at execution time. Returns the ctx map
  consumed by `qp.variants/query-name` and `qp.variants/dataset-query`,
  or `nil` when a required dependency (Card / thread metric / thread dim)
  can't be loaded.

  Looks up the metric Card, derives the metadata provider, finds the dim's
  target via the row's block's metric `:dimension_mappings`, and resolves any
  selected segment. The metric selection + dim snapshot are read from the row's
  `ExplorationBlock`, reached via the row's `ExplorationPage`, not from
  per-thread metric/dimension tables. The runner calls this per claimed row."
  [{:keys [card_id dimension_id segment_id params page_id]}]
  (let [card       (some-> (explorations.db/card card_id) vector metrics/with-default-dimension first)
        block      (when page_id
                     (explorations.db/block-for-page page_id))
        metric     (some #(when (= card_id (:card_id %)) %) (:metrics block))
        dim-by-id  (u/index-by :dimension-id (:dimensions block))
        thread-dim (get dim-by-id dimension_id)]
    (when (and card block metric thread-dim)
      (let [mp              (lib-be/application-database-metadata-provider (:database_id card))
            mappings        (:dimension_mappings metric)
            explore-filters (:explore_filters metric)
            ;; "Explore further" drills persist their clicked segments as `:explore_filters` on
            ;; the block's metric selection; bake them into the Card query so all variants inherit.
            ;; An unresolvable filter throws out of here — the runner records a row-level error
            ;; rather than render an unfiltered chart the title still labels with the segment.
            {:keys [card default-filter]} (->> (apply-explore-filters mp card explore-filters)
                                               (apply-required-filter-default mp))
            target          (qp.mbql/find-dimension-target dimension_id mappings)
            segment         (when segment_id
                              (try
                                (let [q (lib/query mp (:dataset_query card))]
                                  (some #(when (= segment_id (:id %)) %)
                                        (lib/available-segments q)))
                                (catch Exception _ nil)))]
        {:mp              mp
         :card            card
         :target          target
         :dim             thread-dim
         :dim-label       (or (block/dimension-label thread-dim) dimension_id)
         :segment         segment
         :params          (cond-> params default-filter (assoc :default_filter default-filter))
         :explore-filters explore-filters}))))
