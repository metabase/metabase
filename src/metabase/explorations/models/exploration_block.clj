(ns metabase.explorations.models.exploration-block
  "A block is one Research-plan area the user assembled in the data picker — a set of
   metrics to be crossed with a set of dimensions. (\"Block\" is the frontend's word; it's
   also the sidebar group.) Each block is persisted verbatim, 1:1, as one of these rows,
   with no merging or dedup across the thread. The planners iterate blocks and only cross a
   block's metrics with that same block's dimensions. Immutable after create.

   `:metrics` and `:dimensions` are JSON snapshots of the user's selection — `:metrics`
   entries carry their `dimension_mappings`, `:dimensions` entries carry the dim type
   snapshot — so a block is self-contained for both planning and per-row materialization."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.explorations.db :as explorations.db]
   [metabase.explorations.models.exploration :as exploration]
   [metabase.explorations.schema :as explorations.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.metrics.core :as metrics]
   [metabase.models.interface :as mi]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/ExplorationBlock [_model] :exploration_block)

(doto :model/ExplorationBlock
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?))

(defn- keywordize-dim-types
  "The dim snapshot stores `effective-type`/`semantic-type` as JSON strings (`\"type/Date\"`),
   but every reader (the variant planner, the LLM context, `dim-type-isa?`) needs them as
   fully-qualified keywords. Normalize at the model boundary so downstream code can trust the
   shape."
  [dimensions]
  (when dimensions
    (mapv (fn [dim]
            (cond-> dim
              (:effective-type dim) (update :effective-type keyword)
              (:semantic-type dim)  (update :semantic-type keyword)))
          dimensions)))

(def ^:private transform-dimensions
  {:in  (:in mi/transform-json)
   :out (comp keywordize-dim-types (:out mi/transform-json))})

(defn- normalize-explore-filters
  "The explore filters on a metric selection store the legacy `field_ref` of the chart column that was clicked; read
  it back as the normalized reference the API validates and hands out. A reference that will not normalize is left as
  it is stored."
  [metrics]
  (when metrics
    (mapv (fn [metric]
            (cond-> metric
              (seq (:explore_filters metric))
              (update :explore_filters
                      (fn [explore-filters]
                        (mapv (fn [{:keys [field_ref] :as explore-filter}]
                                (cond-> explore-filter
                                  field_ref (assoc :field_ref
                                                   (try
                                                     (lib/normalize ::lib.schema.parameter/dimension.target field_ref)
                                                     (catch Exception _ field_ref)))))
                              explore-filters)))))
          metrics)))

(defn- normalize-dimension-mappings
  "Normalize the `:dimension_mappings` of each metric selection read back from JSON."
  [metrics]
  (when metrics
    (mapv (fn [metric]
            (cond-> metric
              (seq (:dimension_mappings metric))
              (update :dimension_mappings
                      (fn [mappings]
                        (mapv (fn [mapping]
                                (cond-> mapping
                                  (:target mapping) (update :target metrics/normalize-target-ref)
                                  (:type mapping)   (update :type keyword)))
                              mappings)))))
          metrics)))

(def ^:private transform-metrics
  {:in  (:in mi/transform-json)
   :out (comp normalize-dimension-mappings normalize-explore-filters (:out mi/transform-json))})

(t2/deftransforms :model/ExplorationBlock
  {:metrics    transform-metrics
   :dimensions transform-dimensions})

(methodical/defmethod t2/batched-hydrate [:model/ExplorationBlock :can_read]
  "Add whether the current user can read each ExplorationBlock, which is whether they can read its parent."
  [_model k instances]
  (exploration/hydrate-can-read-from-parents k instances :exploration_thread_id :model/ExplorationThread))

(methodical/defmethod t2/batched-hydrate [:model/ExplorationBlock :can_write]
  "Add whether the current user can write each ExplorationBlock, which is whether they can write its parent."
  [_model k instances]
  (exploration/hydrate-can-write-from-parents k instances :exploration_thread_id :model/ExplorationThread))

(defn dimension-label
  "User-facing label for a dimension: the curated `:display-name` when set, else the raw
  `:dimension-id` (block snapshots) or `:name` (metric Card dimensions). Returns nil when
  none of those are present."
  [dim]
  (or (:display-name dim) (:dimension-id dim) (:name dim)))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn create-blocks! :- [:sequential (ms/InstanceOf :model/ExplorationBlock)]
  "Insert the ExplorationBlock `rows` and return the new instances, in the order of `rows`."
  [rows :- [:sequential ::explorations.schema/exploration-block.create]]
  (explorations.db/insert-blocks! rows))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/ExplorationBlock [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/ExplorationBlock [_model]
  nil)
