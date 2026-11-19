(ns metabase-enterprise.sandbox.closed-query
  "Closing a query: inlining everything it references, so it names only tables and fields."
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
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

(def ^:private reference-kind->metadata-type
  {:metric  :metadata/card
   :card    :metadata/card
   :measure :metadata/measure
   :segment :metadata/segment
   :snippet :metadata/native-query-snippet})

(defn- describe-missing [{:keys [kind id]}]
  (case kind
    :metric  (tru "the metric with ID {0}" id)
    :card    (tru "the question with ID {0}" id)
    :measure (tru "the measure with ID {0}" id)
    :segment (tru "the segment with ID {0}" id)
    :snippet (tru "the snippet with ID {0}" id)))

(defn- describe [query {:keys [kind id], :as reference}]
  (let [entity      (first (lib.metadata/bulk-metadata query (reference-kind->metadata-type kind) [id]))
        entity-name (:name entity)]
    (cond
      (nil? entity)                                    (describe-missing reference)
      (= :snippet kind)                                (tru "the snippet “{0}”" entity-name)
      (= :segment kind)                                (tru "the segment “{0}”" entity-name)
      (= :measure kind)                                (tru "the measure “{0}”" entity-name)
      (or (= :metric kind) (= :metric (:type entity))) (tru "the metric “{0}”" entity-name)
      (= :model (:type entity))                        (tru "the model “{0}”" entity-name)
      :else                                            (tru "the question “{0}”" entity-name))))

(defn- refusal-message [query e]
  (let [{:keys [reason reference tag-name]} (ex-data e)]
    (case reason
      :missing-reference           (tru "{0} does not exist." (describe-missing reference))
      :circular-reference          (tru "{0} refers to itself." (describe query reference))
      :card-date-filter-default    (tru "{0} contains a date filter with a default, which closing does not support."
                                        (describe query reference))
      :template-syntax-in-card-sql (tru "the SQL of {0} contains double braces or brackets, which a sandbox query would read as variables."
                                        (describe query reference))
      :unresolved-tag              (tru "{0} does not name a snippet or a question." (str "{{" tag-name "}}"))
      (ex-message e))))

(defn- inline-references [query]
  (try
    (qp.inline-references/inline-references query)
    (catch ExceptionInfo e
      (if (refusal? e)
        (let [{error-type :type, :keys [reference]} (ex-data e)]
          (throw (ex-info (tru "Cannot close the query: {0}" (refusal-message query e))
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
