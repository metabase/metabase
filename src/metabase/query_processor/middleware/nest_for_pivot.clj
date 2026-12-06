(ns metabase.query-processor.middleware.nest-for-pivot
  "Preprocessing middleware that strips non-aggregation `:order-by` clauses from a pivot stage, since they'd reference
  columns that aren't in the GROUP BY."
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.order-by :as lib.order-by]
   [metabase.lib.pivot :as lib.pivot]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.util :as lib.util]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn remove-non-aggregation-order-bys :- ::lib.schema/query
  "Keep only `:aggregation`-based `:order-by` clauses on `query`. Used by the pivot path because pivot
  introduces its own `GROUP BY` shape; any user order-by that references a column not in the GROUP BY would
  be invalid SQL.

  Exposed (rather than private) so unit tests can target it directly; the production entry point is
  [[nest-for-pivot]]."
  [query :- ::lib.schema/query]
  (reduce
   (fn [query [_tag _opts expr :as order-by]]
     (cond-> query
       (not (lib.util/clause-of-type? expr :aggregation))
       (lib/remove-clause order-by)))
   query
   (lib.order-by/order-bys query)))

(mu/defn nest-for-pivot :- ::lib.schema/query
  "Preprocessing entry point: applies [[remove-non-aggregation-order-bys]] when `query`'s last stage has a `:pivot`
  clause."
  [query :- ::lib.schema/query]
  (cond-> query
    (lib.pivot/has-pivot? query) remove-non-aggregation-order-bys))
