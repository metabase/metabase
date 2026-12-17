(ns metabase.query-processor.lite
  "A lite query processor: it preprocesses an MBQL 5 query with a short list of middleware and compiles it to a native
  query, and it does nothing else. It is what the `mbql-compile` tool ([[metabase.query-processor.mbql-compile]]) runs
  in ClojureScript, where the regular query processor does not load, and it also runs on the JVM, to compare the two.

  The list leaves out the middleware that needs a running Metabase: permissions, constraints, metadata prefetch,
  model persistence, the enterprise hooks and parameter substitution. It also leaves out the middleware that is not
  converted to `.cljc` yet, which includes all of the temporal middleware. The docstring of the list says what is
  out. A query that would compile to other SQL without the missing middleware is an error, of the type
  [[metabase.query-processor.error-type/unsupported-feature]]."
  (:refer-clojure :exclude [compile])
  (:require
   [clojure.set :as set]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.lib.computed :as lib.computed]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.walk :as lib.walk]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.middleware.add-implicit-clauses :as qp.add-implicit-clauses]
   [metabase.query-processor.middleware.add-implicit-joins :as qp.add-implicit-joins]
   [metabase.query-processor.middleware.auto-parse-filter-values :as auto-parse-filter-values]
   [metabase.query-processor.middleware.check-features :as check-features]
   [metabase.query-processor.middleware.desugar :as desugar]
   [metabase.query-processor.middleware.drop-fields-in-summaries :as drop-fields-in-summaries]
   [metabase.query-processor.middleware.expand-aggregations :as expand-aggregations]
   [metabase.query-processor.middleware.limit :as limit]
   [metabase.query-processor.middleware.normalize-query :as normalize]
   [metabase.query-processor.middleware.resolve-joins :as resolve-joins]
   [metabase.query-processor.middleware.resolve-source-table :as qp.resolve-source-table]
   [metabase.query-processor.middleware.validate :as validate]
   [metabase.query-processor.middleware.wrap-value-literals :as qp.wrap-value-literals]
   ;; the SQL compiler reads the metadata provider from the store
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]))

(mr/def ::compiled
  "A compiled query: the native query, which is SQL for a SQL driver, and its parameters."
  [:map
   [:query  ::lib.schema/driver-native-query]
   [:params {:optional true} [:maybe [:sequential :metabase.lib.schema.common/field-value]]]])

(def ^:private temporal-clause-tags
  "The MBQL clauses that make, read or compare dates and times."
  #{:absolute-datetime :relative-datetime :time :interval :time-interval :relative-time-interval :during
    :datetime-add :datetime-subtract :datetime-diff :temporal-extract :convert-timezone :now :today :date :datetime
    :get-year :get-quarter :get-month :get-week :get-day :get-day-of-week :get-hour :get-minute :get-second
    :month-name :quarter-name :day-name})

(mu/defn- auto-bucketed-ref? :- :boolean
  "Whether [[metabase.query-processor.middleware.auto-bucket-datetimes]] gives `a-ref`, a ref in a breakout or in a
  filter that compares it with dates, the temporal unit `:day`. It does when the base type or the effective type of
  the column is a date or a date with a time, and the ref has no temporal unit of its own, no binning, and no
  temporal unit from an earlier stage."
  [[_tag opts :as _a-ref] :- :metabase.lib.schema.ref/ref]
  (boolean
   (and (not ((some-fn :temporal-unit :binning :inherited-temporal-unit) opts))
        (some (fn [column-type]
                (or (isa? column-type :type/Date)
                    (isa? column-type :type/DateTime)))
              [(:base-type opts) (:effective-type opts)]))))

(defn- date-string?
  "Whether `x` is a date written as `yyyy-MM-dd`: the one kind of string that
  [[metabase.query-processor.middleware.auto-bucket-datetimes]] takes for a day."
  [x]
  (and (string? x)
       (some? (re-matches #"\d{4}-\d{2}-\d{2}" x))))

(mr/def ::unsupported-data
  "What the error for a query that the lite query processor cannot compile says about the query."
  [:map
   [:clause {:optional true} vector?]])

(mu/defn- unsupported :- [:fn {:error/message "an ExceptionInfo"} ex-data]
  "The error for a query that needs what the lite query processor does not have."
  [message :- :string
   data    :- ::unsupported-data]
  (ex-info message (assoc data :type qp.error-type/unsupported-feature)))

(mu/defn- unsupported-temporal :- [:fn {:error/message "an ExceptionInfo"} ex-data]
  "The error for a query that needs temporal support that the lite query processor does not have."
  [message :- :string
   clause  :- vector?]
  (unsupported (str message " The lite query processor does not compile dates and times yet.")
               {:clause (lib/remove-lib-uuids clause)}))

(mu/defn- check-not-temporal
  "Throw when `stage-or-join` has temporal bucketing or a temporal clause. The lite list has none of the temporal
  middleware yet: the regular query processor buckets a breakout on a date by day, parses temporal literals, and
  rewrites filters on bucketed columns. Without it, such a query would compile to other SQL than the regular query
  processor gives, or fail in the compiler with an error about a missing method."
  [stage-or-join :- [:or ::lib.schema/stage :metabase.lib.schema.join/join]]
  (match/match-one (dissoc stage-or-join :joins :stages :lib/stage-metadata)
    [(tag :guard temporal-clause-tags) & _]
    (throw (unsupported-temporal (str "The clause " tag " works on dates and times.") &match))

    [#{:field :expression}
     (opts :guard (and (map? opts) (:temporal-unit opts) (not= (:temporal-unit opts) :default)))
     column-name]
    (throw (unsupported-temporal (str "Column " (pr-str column-name) " has the temporal unit " (:temporal-unit opts)
                                      ".")
                                 &match)))
  (doseq [[_tag _opts column-name :as breakout] (:breakout stage-or-join)]
    (when (auto-bucketed-ref? breakout)
      (throw (unsupported-temporal (str "The breakout on column " (pr-str column-name) " has no temporal unit, and"
                                        " Metabase then groups a date by day. To group by the column as it is, give"
                                        " it the temporal unit \"default\".")
                                   breakout))))
  ;; the regular query processor also compares a date column by day, when a filter compares it with dates only
  (doseq [[_tag _opts _compared & values :as comparison] (match/match-many (:filters stage-or-join)
                                                           [#{:= :!= :< :> :<= :>= :between} & _]
                                                           &match)
          :when (every? date-string? values)]
    (when-let [[_tag _opts column-name] (m/find-first auto-bucketed-ref?
                                                      (match/match-many comparison
                                                        [#{:field :expression} _opts _name]
                                                        &match))]
      (throw (unsupported-temporal (str "A filter compares column " (pr-str column-name) " with "
                                        (pr-str (first values)) ", and Metabase then compares a date by day.")
                                   comparison)))))

(mu/defn- check-no-binning
  "Throw when `stage-or-join` bins a column. The middleware that works out the bins,
  [[metabase.query-processor.middleware.binning]], is not in the lite list yet."
  [stage-or-join :- [:or ::lib.schema/stage :metabase.lib.schema.join/join]]
  (match/match-one (dissoc stage-or-join :joins :stages :lib/stage-metadata)
    [:field (opts :guard (and (map? opts) (:binning opts))) column-name]
    (throw (unsupported (str "Column " (pr-str column-name) " is binned. The lite query processor does not compile"
                             " binning yet.")
                        {:clause (lib/remove-lib-uuids &match)}))))

(mu/defn- check-no-parameters
  "Throw when `query-or-stage` has parameters, or template tags in a native query. The lite list leaves parameter
  substitution out, so the parameters would be ignored, and a template tag would stay in the SQL as it is written."
  [query-or-stage :- [:or ::lib.schema/query ::lib.schema/stage]]
  (when (seq (:parameters query-or-stage))
    (throw (unsupported "The query has :parameters. The lite query processor does not substitute parameters." {})))
  (when (seq (:template-tags query-or-stage))
    (throw (unsupported (str "A native query has :template-tags. The lite query processor does not substitute"
                             " parameters, so it cannot fill them in.")
                        {}))))

(mu/defn- check-no-pivot
  "Throw when `stage` is a pivot. The middleware for one, [[metabase.query-processor.middleware.nest-for-pivot]], and
  the part of the SQL compiler that compiles one, [[metabase.driver.sql.pivot]], are not converted yet, so the stage
  would compile as if it had no `:pivot`."
  [stage :- ::lib.schema/stage]
  (when (:pivot stage)
    (throw (unsupported "A stage has :pivot. The lite query processor does not compile pivots yet." {}))))

(mu/defn- check-supported :- ::lib.schema/query
  "Throw when `query` needs what the lite query processor does not have yet: temporal support, binning, a pivot, or
  parameter substitution. Such a query does not compile to other SQL than the regular query processor gives."
  [query :- ::lib.schema/query]
  (check-no-parameters query)
  (lib.walk/walk
   query
   (fn [_query path-type _path stage-or-join]
     (when (= path-type :lib.walk/stage)
       (check-no-parameters stage-or-join)
       (check-no-pivot stage-or-join))
     (check-not-temporal stage-or-join)
     (check-no-binning stage-or-join)
     nil))
  query)

(def ^:private middleware
  "The preprocessing middleware, in the order it runs. Each one is a function from a query to a query. The order is
  the order of the same middleware in [[metabase.query-processor.preprocess]].

  What the regular list has and this one does not:

  - Needs a running Metabase: permissions (`remove-internal-keys`, `record-referenced-card-ids`), userland
    constraints, metadata prefetch, model persistence, and the enterprise hooks: impersonation, database routing,
    sandboxing, the download limit and workspace remapping.

  - Parameter substitution. [[check-supported]] rejects a query that needs it.

  - Temporal: `auto-bucket-datetimes`, `reconcile-breakout-and-order-by-bucketing`, `add-default-temporal-unit`,
    `validate-temporal-bucketing`, `optimize-temporal-clauses`, and the temporal half of `wrap-value-literals` in
    ClojureScript. [[check-supported]] rejects a query that needs them.

  - Saved entities, which a query with named references cannot name: `resolve-source-cards`, `metrics`, `measures`,
    `expand-macros` and `resolve-referenced-card-resources`.

  - Field IDs and remapping: `add-remapped-columns`, `resolve-fields`, `fix-bad-field-id-refs` and
    `remove-inactive-field-refs`.

  - Not converted to `.cljc` yet: `update-binning-strategy` and `nest-for-pivot`, and [[check-supported]] rejects a
    query that needs them; and `rewrite-cumulative-aggregations`, which does nothing for a driver with window
    functions."
  [#'normalize/normalize-preprocessing-middleware
   #'validate/validate-query
   #'check-supported
   #'drop-fields-in-summaries/drop-fields-in-summaries
   #'expand-aggregations/expand-aggregations
   #'qp.resolve-source-table/resolve-source-tables
   ;; the regular list has this twice in a row here, with sandboxing in between
   #'qp.add-implicit-clauses/add-implicit-clauses
   #'resolve-joins/resolve-joins
   #'desugar/desugar
   #'qp.add-implicit-joins/add-implicit-joins
   #'resolve-joins/resolve-joins
   #'qp.add-implicit-clauses/add-implicit-clauses
   #'qp.wrap-value-literals/wrap-value-literals
   #'auto-parse-filter-values/auto-parse-filter-values
   #'limit/add-default-limit
   #'check-features/check-features])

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
    (if (lib/native-only-query? preprocessed-query)
      (set/rename-keys (lib/query-stage preprocessed-query -1) {:native :query})
      (driver/mbql->native driver/*driver* preprocessed-query))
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
