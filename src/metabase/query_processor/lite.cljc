(ns metabase.query-processor.lite
  "A lite query processor: it preprocesses an MBQL 5 query with a short list of middleware and compiles it to a native
  query, and it does nothing else. It is what the `mbql-compile` tool ([[metabase.query-processor.mbql-compile]]) runs
  in ClojureScript, where the regular query processor does not load, and it also runs on the JVM, to compare the two.

  The list leaves out the middleware that needs a running Metabase: permissions, constraints, metadata prefetch,
  model persistence, the enterprise hooks and parameter substitution. The docstring of the list says what is out. A
  query that would compile to other SQL without what is missing is an error, of the type
  [[metabase.query-processor.error-type/unsupported-feature]]."
  (:refer-clojure :exclude [compile])
  (:require
   [metabase.driver :as driver]
   [metabase.lib.computed :as lib.computed]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.literal :as lib.schema.literal]
   [metabase.lib.schema.temporal-bucketing :as lib.schema.temporal-bucketing]
   [metabase.lib.walk :as lib.walk]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.middleware.desugar :as desugar]
   [metabase.query-processor.middleware.fetch-source-query :as fetch-source-query]
   [metabase.query-processor.preprocess.middleware :as qp.preprocess.middleware]
   ;; the SQL compiler reads the metadata provider from the store
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(mr/def ::compiled
  "A compiled query: the native query, which is SQL for a SQL driver, and its parameters."
  [:map
   [:query  ::lib.schema/driver-native-query]
   [:params {:optional true} [:maybe [:sequential :metabase.lib.schema.common/field-value]]]])

(mu/defn- unsupported :- [:fn {:error/message "an ExceptionInfo"} ex-data]
  "The error for a query that needs what the lite query processor does not have."
  [message :- :string]
  (ex-info message {:type qp.error-type/unsupported-feature}))

(mu/defn- check-no-parameters
  "Throw when `query-or-stage` has parameters, or template tags in a native query. The lite list leaves parameter
  substitution out, so the parameters would be ignored, and a template tag would stay in the SQL as it is written."
  [query-or-stage :- [:or ::lib.schema/query ::lib.schema/stage]]
  (when (seq (:parameters query-or-stage))
    (throw (unsupported "The query has :parameters. The lite query processor does not substitute parameters.")))
  (when (seq (:template-tags query-or-stage))
    (throw (unsupported (str "A native query has :template-tags. The lite query processor does not substitute"
                             " parameters, so it cannot fill them in.")))))

(mu/defn- check-supported :- ::lib.schema/query
  "Throw when `query` needs parameter substitution, which the lite query processor does not have."
  [query :- ::lib.schema/query]
  (check-no-parameters query)
  (lib.walk/walk-stages
   query
   (fn [_query _path stage]
     (check-no-parameters stage)
     nil))
  query)

(mu/defn- invalid :- [:fn {:error/message "an ExceptionInfo"} ex-data]
  "The error for a query that the lite query processor rejects as not valid."
  [message :- :string]
  (ex-info message {:type qp.error-type/invalid-query}))

(mu/defn- check-desugar-arguments :- ::lib.schema/query
  "Throw when `query` has a clause with an argument that [[desugar/desugar]] does arithmetic on, and that the
  arithmetic is not for:

  - a `:time-interval` whose amount is not an integer, or `:current`, `:last` or `:next`. The schema of the clause
    takes any expression as the amount.

  - a `:during` whose value is a date and whose unit is shorter than a day.

  On the JVM the arithmetic throws for an amount that is not a number, and for such a `:during`. In ClojureScript it
  returns a value: `(inc true)` is 2, `inc` of a clause is a string, and an hour added to a date is the same date.
  Without this check, ClojureScript would compile `true` as the amount 1, and such a `:during` to a range with
  nothing in it.

  An amount that is a number and not an integer is an error here on both platforms. In the regular query processor,
  only the schemas of a development JVM reject it."
  [query :- ::lib.schema/query]
  (lib.walk/walk-clauses
   query
   (fn [_query _path-type _path clause]
     (cond
       (lib/clause-of-type? clause :time-interval)
       (let [[_tag _opts _expr amount] clause]
         (when-not (or (int? amount)
                       (contains? #{:current :last :next} amount))
           (throw (invalid (str "The amount of a :time-interval has to be an integer, or :current, :last or :next."
                                " Got: " (pr-str (lib/remove-lib-uuids amount)))))))

       (lib/clause-of-type? clause :during)
       (let [[_tag _opts _expr value unit] clause]
         (when (and (mr/validate ::lib.schema.literal/string.date value)
                    (contains? lib.schema.temporal-bucketing/time-interval-units unit))
           (throw (invalid (str "A :during of the date " (pr-str value) " cannot have the unit " unit
                                ", which is shorter than a day."))))))
     nil))
  query)

(def ^:private middleware
  "The preprocessing middleware, in the order it runs. Each one is a function from a query to a query. It is
  [[qp.preprocess.middleware/portable-middleware]], the part of the regular list that ClojureScript has, with two
  checks added:

  - [[check-supported]] after [[fetch-source-query/resolve-source-cards]]. By then the query has the stages of its
    source cards, so the check sees their parameters too.

  - [[check-desugar-arguments]] before [[desugar/desugar]].

  What the regular list has and this one does not:

  - Needs a running Metabase: permissions (`remove-internal-keys`, `record-referenced-card-ids`), userland
    constraints, metadata prefetch, model persistence, and the enterprise hooks: impersonation, database routing,
    sandboxing, the download limit and workspace remapping.

  - Parameter substitution. [[check-supported]] rejects a query that needs it."
  (into []
        (mapcat (fn [middleware-fn]
                  (condp = middleware-fn
                    #'fetch-source-query/resolve-source-cards [middleware-fn #'check-supported]
                    #'desugar/desugar                         [#'check-desugar-arguments middleware-fn]
                    [middleware-fn])))
        qp.preprocess.middleware/portable-middleware))

(mu/defn do-with-setup
  "Call `thunk` with what preprocessing and compiling `query` read from dynamic variables: the driver of the database
  of the query, its metadata provider in the store, and a cache for what Lib computes about the query, as
  [[metabase.query-processor.setup/do-with-qp-setup]] binds one."
  [query :- ::lib.schema/query
   thunk :- fn?]
  (binding [driver/*driver*               (:engine (lib.metadata/database query))
            lib.computed/*computed-cache* (atom {})]
    (qp.store/do-with-metadata-provider (lib/->metadata-provider query) thunk)))

(mu/defn preprocess :- ::lib.schema/query
  "Preprocess `query` with the lite list of middleware. Call it inside [[do-with-setup]]."
  [query :- ::lib.schema/query]
  (reduce
   (fn [query middleware-fn]
     (try
       (let [result (middleware-fn query)]
         (when-not (map? result)
           (throw (ex-info "Middleware did not return a valid query."
                           {:fn middleware-fn, :query query, :result result, :type qp.error-type/qp})))
         result)
       (catch #?(:clj Throwable :cljs :default) e
         (throw (if (= (:type (ex-data e)) qp.error-type/unsupported-feature)
                  ;; the query needs what the lite query processor or the driver does not have: the message says
                  ;; what, and which middleware found it does not matter
                  e
                  ;; keep the `ex-data` of the cause, so that whoever reports the error still has its `:type`
                  (ex-info (i18n/tru "Error preprocessing query in {0}: {1}" (str middleware-fn) (ex-message e))
                           (merge {:type qp.error-type/qp}
                                  (ex-data e)
                                  {:fn middleware-fn})
                           e))))))
   query
   middleware))

(mu/defn compile-preprocessed :- ::compiled
  "Compile `preprocessed-query` to a native query for the driver of its database. Call it inside [[do-with-setup]]."
  [preprocessed-query :- ::lib.schema/query]
  (try
    (driver/mbql->native driver/*driver* preprocessed-query)
    (catch #?(:clj Throwable :cljs :default) e
      (throw (ex-info (i18n/tru "Error compiling query: {0}" (ex-message e))
                      (merge {:type qp.error-type/driver}
                             (ex-data e))
                      e)))))

(mu/defn compile :- ::compiled
  "Preprocess `query` with the lite list of middleware, and compile it to a native query for the driver of its
  database."
  [query :- ::lib.schema/query]
  (do-with-setup query (fn []
                         (compile-preprocessed (preprocess query)))))
