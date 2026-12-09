(ns metabase.metrics.test-util
  "Helpers for tests of the dimensions of metrics."
  (:require
   [metabase.lib-metric.core :as lib-metric]
   [metabase.metrics.core :as metrics]
   [toucan2.core :as t2]))

(defn store-default-dimensions!
  "Store the default dimension list of the metric Card with `card-id`, and return it as
  `{:dimensions … :dimension_mappings …}`.

  Reading a metric does not store its list: a metric that stores none has its default list computed when it is read.
  A test of what happens to a stored list starts here, with the list the first edit of a user would store."
  [card-id]
  (let [{:keys [dimensions], dimension-mappings :dimension_mappings, :as dimension-list}
        (metrics/compute-dimensions :metadata/metric card-id)]
    (t2/update! :model/Card :id card-id {:dimensions         dimensions
                                         :dimension_mappings dimension-mappings})
    dimension-list))

(defn every-reachable-dimension-list
  "A dimension for every column `query` can reach: those of its own table and joins, and those reachable through a
  foreign key, as `{:dimensions … :dimension-mappings …}`. `owner-key` seeds the dimension ids; pass the metric's
  `:entity_id`, as [[metabase.lib-metric.core/default-dimensions]] does.

  This is the set of columns a metric created before v64 stored, without the table-prefixed names and the default
  dimension it took from its breakout, and the list a user gets by adding every column that can be added."
  [owner-key query]
  (let [pairs (lib-metric/compute-dimension-pairs (lib-metric/metadata-provider) owner-key query)
        {:keys [dimensions dimension-mappings]} (lib-metric/reconcile-dimensions-and-mappings pairs nil nil)]
    {:dimensions         (lib-metric/extract-persisted-dimensions dimensions)
     :dimension-mappings dimension-mappings}))

(defn store-every-reachable-dimension!
  "Store [[every-reachable-dimension-list]] as the dimension list of the metric Card with `card-id`, and return it as
  `{:dimensions … :dimension_mappings …}`."
  [card-id]
  (let [{entity-id :entity_id, dataset-query :dataset_query} (t2/select-one :model/Card :id card-id)
        {:keys [dimensions dimension-mappings]} (every-reachable-dimension-list entity-id dataset-query)
        dimension-list {:dimensions         dimensions
                        :dimension_mappings dimension-mappings}]
    (t2/update! :model/Card :id card-id dimension-list)
    dimension-list))

(defn metric-with-dimensions
  "The metric Card with `card-id` with its dimension list as a reader sees it: the list it stores, or its default list
  when it stores none."
  [card-id]
  (first (metrics/with-dimensions [(t2/select-one :model/Card :id card-id)])))

(defn stored-dimension-list
  "The `dimensions` and `dimension_mappings` columns of the Card with `card-id` as the app DB holds them, both nil
  when the Card stores no dimension list."
  [card-id]
  (t2/query-one {:select [:dimensions :dimension_mappings]
                 :from   [(t2/table-name :model/Card)]
                 :where  [:= :id card-id]}))
