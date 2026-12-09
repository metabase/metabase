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
  (let [{:keys [dimensions dimension_mappings] :as dimension-list} (metrics/compute-dimensions :metadata/metric card-id)]
    (t2/update! :model/Card :id card-id {:dimensions         dimensions
                                         :dimension_mappings dimension_mappings})
    dimension-list))

(defn store-every-reachable-dimension!
  "Store, as the dimension list of the metric Card with `card-id`, a dimension for every column its query can reach:
  those of its own table and joins, and those reachable through a foreign key. Returns the list as
  `{:dimensions … :dimension_mappings …}`.

  This is the list a metric created before v64 stored, and the one a user gets by adding every column that can be
  added."
  [card-id]
  (let [{:keys [entity_id dataset_query]} (t2/select-one :model/Card :id card-id)
        pairs          (lib-metric/compute-dimension-pairs (lib-metric/metadata-provider) entity_id dataset_query)
        {:keys [dimensions dimension-mappings]} (lib-metric/reconcile-dimensions-and-mappings pairs nil nil)
        dimension-list {:dimensions         (lib-metric/extract-persisted-dimensions dimensions)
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
