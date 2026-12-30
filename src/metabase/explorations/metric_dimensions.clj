(ns metabase.explorations.metric-dimensions
  "The dimension ids that explorations store for metrics."
  (:require
   [metabase.explorations.db :as explorations.db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.metrics.core :as metrics]
   [metabase.util.malli :as mu]))

(mu/defmethod metrics/dimension-ids-in-use ::explorations :- [:set :string]
  [_referrer  :- [:= ::explorations]
   metric-ids :- [:sequential ::lib.schema.id/card]]
  ;; The plan of an exploration stores the id of each dimension that it crosses a metric with on a page, and then on
  ;; the queries of that page. Not counted: the dimensions of a block whose plan never ran, which has no page and no
  ;; query, and the default dimension of a metric, which a time chart finds by its default flag when it runs.
  (into (set (explorations.db/page-dimension-ids metric-ids))
        (explorations.db/query-dimension-ids metric-ids)))
