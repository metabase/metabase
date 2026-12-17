(ns metabase.query-processor.preprocess
  (:refer-clojure :exclude [not-empty])
  (:require
   [metabase.config.core :as config]
   [metabase.lib.schema :as lib.schema]
   [metabase.query-processor.debug :as qp.debug]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.middleware.add-remaps :as qp.add-remaps]
   [metabase.query-processor.middleware.annotate :as annotate]
   [metabase.query-processor.preprocess.middleware :as qp.preprocess.middleware]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.query-processor.setup :as qp.setup]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [not-empty]]))

(set! *warn-on-reflection* true)

(def ^:private ^Long slow-middleware-warning-threshold-ms
  "Warn about slow middleware if it takes longer than this many milliseconds."
  (if config/is-prod?
    1000 ; this is egregious but we don't want to spam the logs with stuff like this in prod
    100))

(mu/defn preprocess :- ::lib.schema/query
  "Fully preprocess a query, but do not compile it to a native query or execute it."
  [query :- ::qp.schema/any-query]
  (when config/is-test?
    ((requiring-resolve 'mb.hawk.init/assert-tests-are-not-initializing) "do not preprocess queries in top-level forms"))
  (qp.setup/with-qp-setup [query query]
    (qp.debug/debug> (list `preprocess query))
    (transduce
     identity
     (fn
       ([preprocessed]
        preprocessed)
       ([query middleware-fn]
        (try
          (assert (ifn? middleware-fn))
          (let [start-timer (u/start-timer)]
            ;; make sure the middleware returns a valid query... this should be dev-facing only so no need to i18n
            (u/prog1 (middleware-fn query)
              (let [duration-ms (u/since-ms start-timer)]
                (when (> duration-ms slow-middleware-warning-threshold-ms)
                  (log/warnf "Slow middleware: %s took %s" middleware-fn (u/format-milliseconds duration-ms))))
              (qp.debug/debug>
                (when-not (= <> query)
                  (list middleware-fn '=> <>
                        ^{:portal.viewer/default :portal.viewer/diff}
                        [query <>])))
              ;; make sure the middleware returns a valid query... this should be dev-facing only so no need to i18n
              (when-not (map? <>)
                (throw (ex-info "Middleware did not return a valid query."
                                {:fn middleware-fn, :query query, :result <>, :type qp.error-type/qp})))))
          (catch Throwable e
            (let [middleware-fn middleware-fn]
              (throw (ex-info (i18n/tru "Error preprocessing query in {0}: {1}" middleware-fn ((some-fn ex-message class) e))
                              {:fn middleware-fn, :query query, :type qp.error-type/qp}
                              e)))))))
     query
     qp.preprocess.middleware/middleware)))

(mu/defn query->expected-cols :- [:maybe ::qp.schema/result-metadata.columns]
  "Return the `:cols` you would normally see in MBQL query results by preprocessing the query and calling `annotate` on
  it. This only works for pure MBQL queries, since it does not actually run the queries. Native queries or MBQL
  queries with native source queries won't work, since we don't need the results."
  [query :- ::qp.schema/any-query]
  (qp.setup/with-qp-setup [query query]
    (let [preprocessed (-> query preprocess)]
      ;; TODO - we should throw an Exception if the query has a native source query with no attached metadata or at
      ;; least warn about it. Need to check where this is used.
      (not-empty (qp.add-remaps/remap-cols preprocessed (annotate/expected-cols preprocessed))))))
