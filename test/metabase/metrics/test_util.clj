(ns metabase.metrics.test-util
  "Helpers for tests of the dimensions of metrics."
  (:require
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.metrics.core :as metrics]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(defn count-metric-query
  "An MBQL 5 query that counts the rows of the table `table-kw`, such as `:orders`: a minimal query for a metric."
  [table-kw]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id table-kw)))
        (lib/aggregate (lib/count)))))

(defn make-old-metric!
  "Put the Card with `card-id` in the state of a metric created before v64 that never stored a dimension list, after
  an upgrade to a release with `curated_dimensions`: no curated list, and the `card_schema` from before curated
  dimensions in the renamed column that only a downgrade reads."
  [card-id]
  (t2/query-one {:update (t2/table-name :model/Card)
                 :set    {:card_schema_for_downgrade        23
                          :curated_dimensions               nil
                          :dimensions_for_downgrade         nil
                          :dimension_mappings_for_downgrade nil}
                 :where  [:= :id card-id]}))

(defn metric-metadata
  "The metadata that `mp`, a lib-metric metadata provider, returns for the metric with `card-id`."
  [mp card-id]
  (first (lib.metadata.protocols/metadatas mp {:lib/type :metadata/metric, :id #{card-id}})))

(defn store-curated-dimensions!
  "Store `curated-dimensions` as the curated dimension list of the metric Card with `card-id`."
  [card-id curated-dimensions]
  (t2/update! :model/Card :id card-id {:curated_dimensions curated-dimensions}))

(defn curated-dimensions
  "The curated dimension list that the metric Card with `card-id` stores, nil when it stores none."
  [card-id]
  (t2/select-one-fn :curated_dimensions :model/Card :id card-id))

(defn orphan-first-dimension!
  "Name, in the first entry of the curated dimension list of the metric Card with `card-id`, a column that no query
  has, as after the column was dropped or renamed. Returns the id of that entry."
  [card-id]
  (let [[orphan & others] (curated-dimensions card-id)]
    (store-curated-dimensions! card-id (into [(assoc orphan :column "NO_SUCH_COLUMN")] others))
    (:id orphan)))

(defn store-default-dimensions!
  "Store the default dimension list of the metric Card with `card-id` as its curated dimensions, and return the list
  as its readers see it, `{:dimensions … :dimension_mappings …}`.

  Reading a metric does not store its list: a metric with no curated list has its default list computed when it is
  read. A test of what happens to a curated list starts here, with the list the first edit of a user would store."
  [card-id]
  (let [mp (lib-metric/metadata-provider)]
    (store-curated-dimensions! card-id (lib-metric/default-curated-dimensions mp (metric-metadata mp card-id)))
    (metrics/compute-dimensions :metadata/metric card-id)))

(defn every-reachable-dimension-list
  "A dimension for every column `query` can reach: those of its own table and joins, and those reachable through a
  foreign key, as `{:dimensions … :dimension-mappings …}`. `owner-key` seeds the dimension ids; pass the metric's
  `:entity_id`, as [[metabase.lib-metric.core/default-dimensions]] does.

  It holds the columns that a metric created before v64 stored, without their table-prefixed names and without the
  default dimension taken from the breakout. It is also the list a user gets by adding every column that can be
  added."
  [owner-key query]
  (let [pairs (lib-metric/compute-dimension-pairs (lib-metric/metadata-provider) owner-key query)
        {:keys [dimensions dimension-mappings]} (lib-metric/reconcile-dimensions-and-mappings pairs nil nil)]
    {:dimensions         (lib-metric/extract-persisted-dimensions dimensions)
     :dimension-mappings dimension-mappings}))

(defn every-reachable-dimension-list-of-card
  "[[every-reachable-dimension-list]] of the query of the metric Card with `card-id`, with its `:entity_id` seeding
  the dimension ids."
  [card-id]
  (let [{entity-id :entity_id, query :dataset_query} (t2/select-one [:model/Card :entity_id :dataset_query]
                                                                    :id card-id)]
    (every-reachable-dimension-list entity-id query)))

(defn store-earlier-format-list!
  "Store `dimensions` and `mappings` in `report_card.dimensions_for_downgrade` and
  `report_card.dimension_mappings_for_downgrade` of the Card with `card-id`, by table name, as the code before
  `curated_dimensions` wrote them under the names those columns had then, with `curated_dimensions` NULL and the values
  of `more-columns`, a map from column to value."
  ([card-id dimensions mappings]
   (store-earlier-format-list! card-id dimensions mappings {}))
  ([card-id dimensions mappings more-columns]
   (t2/query-one {:update (t2/table-name :model/Card)
                  :set    (merge {:dimensions_for_downgrade         (json/encode dimensions)
                                  :dimension_mappings_for_downgrade (json/encode mappings)
                                  :curated_dimensions               nil}
                                 more-columns)
                  :where  [:= :id card-id]})))

(defn store-every-reachable-dimension!
  "Store [[every-reachable-dimension-list]] as the curated dimension list of the metric Card with `card-id`, converted
  the way an import of an older export or the migration of a stored list converts it, and return the list in the
  earlier format as `{:dimensions … :dimension_mappings …}`. A metric created before v64 stored this list."
  [card-id]
  (let [{entity-id :entity_id, dataset-query :dataset_query} (t2/select-one :model/Card :id card-id)
        {:keys [dimensions dimension-mappings]} (every-reachable-dimension-list entity-id dataset-query)
        dimension-list {:dimensions         dimensions
                        :dimension_mappings dimension-mappings}
        [curated]      (metrics/stored-lists->curated-dimensions [(assoc dimension-list
                                                                         :entity_id     entity-id
                                                                         :dataset_query dataset-query)])]
    (store-curated-dimensions! card-id curated)
    dimension-list))

(defn metric-with-dimensions
  "The metric Card with `card-id` with its dimension list as a reader sees it: its curated list resolved against the
  columns of its query, or its default list when it has none."
  [card-id]
  (first (metrics/with-dimensions [(t2/select-one :model/Card :id card-id)])))

(defn stored-dimension-list
  "The `curated_dimensions` column of the Card with `card-id` as the app DB holds it, and the
  `dimensions_for_downgrade` and `dimension_mappings_for_downgrade` columns that hold a list in the earlier format
  for a downgrade: all nil when the Card stores no dimension list."
  [card-id]
  (t2/query-one {:select [:curated_dimensions :dimensions_for_downgrade :dimension_mappings_for_downgrade]
                 :from   [(t2/table-name :model/Card)]
                 :where  [:= :id card-id]}))
