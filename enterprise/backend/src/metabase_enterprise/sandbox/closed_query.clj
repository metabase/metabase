(ns metabase-enterprise.sandbox.closed-query
  "Closing a query: inlining everything it references, so it names only tables and fields."
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.inline-references :as qp.inline-references]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- refusal? [e]
  (let [{error-type :type, :keys [reason]} (ex-data e)]
    (and (some? reason) (qp.error-type/client-error? error-type))))

(defn- inline-references [query]
  (try
    (qp.inline-references/inline-references query)
    (catch ExceptionInfo e
      (if (refusal? e)
        (let [{error-type :type, :keys [reference]} (ex-data e)]
          (throw (ex-info (tru "Cannot close the query: {0}" (ex-message e))
                          (cond-> {:status-code (if (= error-type qp.error-type/missing-required-permissions) 403 400)}
                            reference (assoc :reference reference))
                          e)))
        (throw e)))))

(mu/defn close :- [:map
                   [:query   ::lib.schema/query]
                   [:columns [:maybe ::qp.schema/result-metadata.columns]]]
  "Return the closed `query` and its columns, or throw a 400 naming what could not be closed. Runs as admin. The
  columns of a native query are unknown, since that takes running it."
  [query :- ::lib.schema/query]
  (request/as-admin
    (let [closed (inline-references query)]
      {:query   closed
       :columns (when-not (lib/native-only-query? query)
                  (qp.preprocess/query->expected-cols query))})))
