(ns metabase.query-processor.middleware.count-successes
  "Middleware that counts the queries that succeed. [[metabase.query-processor.middleware.catch-exceptions]] counts the
  ones that fail."
  (:require
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.util.malli :as mu]))

(mu/defn count-successes :- ::qp.schema/qp
  "Around middleware. Counts `query` in the `:metabase-query-processor/query` metric when its results are reduced,
  wherever they come from: the driver, the cache or an internal query. Does not count the subqueries of a pivot query."
  [qp :- ::qp.schema/qp]
  (mu/fn [query :- ::qp.schema/any-query
          rff   :- ::qp.schema/rff]
    (qp query (cond-> rff
                (not (-> query :info :pivot/subquery?))
                (qp.pipeline/count-success-rff (qp.pipeline/filter-stats-query? query))))))
