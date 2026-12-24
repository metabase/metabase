(ns metabase.query-processor.middleware.optimize-temporal-filters
  "Middleware that optimizes equality filter clauses against bucketed temporal fields. See docstring for
  `optimize-temporal-clauses` for more details."
  (:refer-clojure :exclude [get-in mapv])
  (:require
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.mbql-clause :as lib.schema.mbql-clause]
   [metabase.lib.walk :as lib.walk]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [get-in mapv]])
  (:import
   (java.time OffsetDateTime ZoneId)))

(set! *warn-on-reflection* true)

(def ^:private optimizable-units
  #{:second :minute :hour :day :week :month :quarter :year})

(defn- temporal-ref? [x]
  (and (lib/clause-of-type? x #{:field :expression})
       (or (lib/raw-temporal-bucket x)
           (let [[_field opts _id-or-name] x]
             (when-let [expr-type ((some-fn :effective-type :base-type) opts)]
               (isa? expr-type :type/Temporal))))))

(defn- optimizable-expr? [expr]
  (match/match-one expr
    [#{:field :expression} & _]
    (and (temporal-ref? &match)
         (let [unit (or (lib/raw-temporal-bucket &match) :default)]
           (or (= unit :default)
               (contains? optimizable-units unit))))))

(defmulti ^:private can-optimize-clause?
  {:arglists '([mbql-clause])}
  lib/dispatch-value)

(defn- optimizable-temporal-value?
  "Can `temporal-value` clause can be optimized?"
  [temporal-value]
  (match/match-one temporal-value
    [:relative-datetime _opts #{0 :current}]
    true

    [#{:absolute-datetime :relative-datetime} _opts _n _unit]
    (let [unit (or (lib/raw-temporal-bucket &match) :default)]
      (or (= unit :default)
          (contains? optimizable-units unit)))))

(defn- field-and-temporal-value-have-compatible-units?
  "Do datetime `field` clause and `temporal-value` clause have 'compatible' units that mean we'll be able to optimize
  the clause they're in?"
  [field temporal-value]
  (match/match-one temporal-value
    [:relative-datetime _opts #{0 :current}]
    true

    [#{:absolute-datetime :relative-datetime} _opts _n _unit]
    (let [field-unit (or (lib/raw-temporal-bucket field) :default)
          value-unit (or (lib/raw-temporal-bucket &match) :default)]
      (cond
        (= field-unit :default) (contains? optimizable-units value-unit)
        (= value-unit :default) (contains? optimizable-units field-unit)
        :else                   (= field-unit value-unit)))))

(defmethod can-optimize-clause? :default
  [clause]
  (match/match-one clause
    [_tag
     _opts
     (field :guard optimizable-expr?)
     (temporal-value :guard optimizable-temporal-value?)]
    (field-and-temporal-value-have-compatible-units? field temporal-value)))

(defn- not-default-bucket-clause?
  [clause]
  (and (vector? clause)
       (not= :default (get-in clause [2 :temporal-unit]))))

;; TODO: I believe we do not generate __clauses that have default temporal bucket on column arg which should be
;;       optimized__. Unfortunately I'm not certain about that. If I was, the following `can-optimize-clause? :>=` and
;;       `can-optimize-clause? :>=` definitions would be redundant after update of `optimizable-expr?`, ie. changing
;;       the logic to something along "if `expr` has default temporal unit we should not optimize".

(defmethod can-optimize-clause? :>=
  [clause]
  (match/match-one
    clause
    [_tag
     _opts
     ;; Don't optimize >= with column that has default temporal bucket
     (field :guard (and (not-default-bucket-clause? field) (optimizable-expr? field)))
     (temporal-value :guard optimizable-temporal-value?)]
    (field-and-temporal-value-have-compatible-units? field temporal-value)))

(defmethod can-optimize-clause? :<
  [clause]
  (match/match-one clause
    [_tag
     _opts
     ;; Don't optimize < with column that has default temporal bucket
     (field :guard (and (not-default-bucket-clause? field) (optimizable-expr? field)))
     (temporal-value :guard optimizable-temporal-value?)]
    (field-and-temporal-value-have-compatible-units? field temporal-value)))

(defmethod can-optimize-clause? :between
  [clause]
  (match/match-one clause
    [:between
     _opts
     [(_offset :guard #{:+ :-})
      _plus_minus_opts
      (:and [#{:field :expression} & _]
            (field :guard optimizable-expr?))
      [:interval _interval_opts _n _unit]]
     (temporal-value-1 :guard optimizable-temporal-value?)
     (temporal-value-2 :guard optimizable-temporal-value?)]
    (and (field-and-temporal-value-have-compatible-units? field temporal-value-1)
         (field-and-temporal-value-have-compatible-units? field temporal-value-2))

    [:between
     _opts
     (:and [#{:field :expression} & _]
           (field :guard optimizable-expr?))
     (temporal-value-1 :guard optimizable-temporal-value?)
     (temporal-value-2 :guard optimizable-temporal-value?)]
    (and (field-and-temporal-value-have-compatible-units? field temporal-value-1)
         (field-and-temporal-value-have-compatible-units? field temporal-value-2))))

(mr/def ::temporal
  (lib.schema.common/instance-of-class java.time.temporal.Temporal))

(defn- temporal-range
  "Compute the `[start, end)` range for `t` bucketed by `unit`.

  An `OffsetDateTime` carries a fixed offset rather than timezone rules, so truncating or adding a unit across a DST
  transition would keep the starting offset and be off by an hour (#90600). When `t`'s offset matches the query's
  results timezone at `t`, compute the range in that `ZoneId` and convert the bounds back to `OffsetDateTime`."
  [unit t]
  (let [time-config (lib-be/time-config)]
    (if (instance? OffsetDateTime t)
      (let [^OffsetDateTime odt t
            ^ZoneId zone-id     (when driver/*driver*
                                  (t/zone-id (qp.timezone/results-timezone-id)))]
        (if (and zone-id
                 (= (.getOffset odt) (.getOffset (.getRules zone-id) (.toInstant odt))))
          (let [zdt (.atZoneSameInstant odt zone-id)]
            (-> (u.date/range time-config zdt unit)
                (update :start t/offset-date-time)
                (update :end t/offset-date-time)))
          (u.date/range time-config odt unit)))
      (u.date/range time-config t unit))))

(mu/defn- temporal-literal-lower-bound :- ::temporal
  [unit :- (into [:enum] u.date/add-units)
   t    :- ::temporal]
  ;; TODO (Chris 2026-09-30) -- thread time-config through from optimize-temporal-clauses instead of
  ;; re-fetching it per clause, the way lib.filter.desugar does.
  (:start (temporal-range unit t)))

(mu/defn- temporal-literal-upper-bound :- ::temporal
  [unit :- (into [:enum] u.date/add-units)
   t    :- ::temporal]
  ;; TODO (Chris 2026-09-30) -- thread time-config through from optimize-temporal-clauses instead of
  ;; re-fetching it per clause, the way lib.filter.desugar does.
  (:end (temporal-range unit t)))

(defn- change-temporal-unit-to-default [field]
  (match/replace field
    [#{:field :expression} {:temporal-unit #'optimizable-units} _id-or-name]
    (lib/update-options &match assoc :temporal-unit :default)

    [:absolute-datetime opts t _unit]
    [:absolute-datetime opts t :default]))

(defmulti ^:private temporal-value-lower-bound
  "Get a clause representing the *lower* bound that should be used when converting a `temporal-value-clause` (e.g.
  `:absolute-datetime` or `:relative-datetime`) to an optimized range."
  {:arglists '([temporal-value-clause temporal-unit])}
  (fn [temporal-value-clause _temporal-unit]
    (lib/dispatch-value temporal-value-clause)))

(defmulti ^:private temporal-value-upper-bound
  "Get a clause representing the *upper* bound that should be used when converting a `temporal-value-clause` (e.g.
  `:absolute-datetime` or `:relative-datetime`) to an optimized range."
  {:arglists '([temporal-value-clause temporal-unit])}
  (fn [temporal-value-clause _temporal-unit]
    (lib/dispatch-value temporal-value-clause)))

(defmethod temporal-value-lower-bound :default
  [_temporal-value-clause _temporal-unit]
  nil)

(defmethod temporal-value-upper-bound :default
  [_temporal-value-clause _temporal-unit]
  nil)

(mr/def ::date-add-unit
  (into [:enum] u.date/add-units))

(mu/defn- target-unit-for-new-bound :- [:maybe ::date-add-unit]
  [value-unit :- [:maybe :keyword]
   field-unit :- [:maybe :keyword]]
  (or (when (and value-unit
                 (not= value-unit :default))
        value-unit)
      (when (and field-unit
                 (not= field-unit :default))
        field-unit)))

(mu/defmethod temporal-value-lower-bound :absolute-datetime :- :mbql.clause/absolute-datetime
  [[_tag _opts t unit] temporal-unit]
  (let [target-unit (target-unit-for-new-bound unit temporal-unit)]
    (lib/absolute-datetime (temporal-literal-lower-bound target-unit t) :default)))

(mu/defmethod temporal-value-upper-bound :absolute-datetime :- :mbql.clause/absolute-datetime
  [[_tag _opts t unit] temporal-unit]
  (let [target-unit (target-unit-for-new-bound unit temporal-unit)]
    (lib/absolute-datetime (temporal-literal-upper-bound target-unit t) :default)))

(mu/defmethod temporal-value-lower-bound :relative-datetime :- [:maybe :mbql.clause/relative-datetime]
  [[_tag _opts n unit] temporal-unit]
  (when-not (= temporal-unit :default)
    (let [target-unit (target-unit-for-new-bound unit temporal-unit)]
      (lib/relative-datetime (if (= n :current) 0 n) target-unit))))

(mu/defmethod temporal-value-upper-bound :relative-datetime :- [:maybe :mbql.clause/relative-datetime]
  [[_tag _opts n unit] temporal-unit]
  (when-not (= temporal-unit :default)
    (let [target-unit (target-unit-for-new-bound unit temporal-unit)]
      (lib/relative-datetime (inc (if (= n :current) 0 n)) target-unit))))

(mu/defn- date-field-with-day-bucketing?
  [query :- ::lib.schema/query
   path  :- ::lib.walk/stage-path
   expr  :- [:maybe ::lib.schema.expression/expression]]
  (and (isa? (lib.walk/apply-f-for-stage-at-path lib/type-of query path expr) :type/Date)
       (= (lib/raw-temporal-bucket expr) :day)))

(defmulti ^:private optimize-clause
  "Optimize a clause against a temporal-bucketed `:field` or `:expression` clause and `:absolute-datetime` or
  `:relative-datetime`value by converting to an unbucketed range."
  {:arglists '([query path clause])}
  (fn [_query _path clause]
    (lib/dispatch-value clause)))

(defmethod optimize-clause :=
  [query path [_tag _opts field temporal-value]]
  (if (date-field-with-day-bucketing? query path field)
    (lib/= (change-temporal-unit-to-default field) (change-temporal-unit-to-default temporal-value))
    (let [temporal-unit (lib/raw-temporal-bucket field)]
      (when (field-and-temporal-value-have-compatible-units? field temporal-value)
        (when-let [lower-bound (temporal-value-lower-bound temporal-value temporal-unit)]
          (when-let [upper-bound (temporal-value-upper-bound temporal-value temporal-unit)]
            (let [field' (change-temporal-unit-to-default field)]
              (lib/and
               (lib/>= field' lower-bound)
               (lib/< (lib/fresh-uuids field') upper-bound)))))))))

(defmethod optimize-clause :!=
  [query path [_tag _opts field temporal-value :as clause]]
  (if (date-field-with-day-bucketing? query path field)
    (lib/!= (change-temporal-unit-to-default field) (change-temporal-unit-to-default temporal-value))
    (when-let [optimized ((get-method optimize-clause :=) query path clause)]
      ;; TODO (Chris 2026-09-30) -- thread time-config through from optimize-temporal-clauses instead of
      ;; re-fetching it per clause, the way lib.filter.desugar does.
      (lib/negate-boolean-expression (lib-be/time-config) optimized))))

(mu/defn- optimize-comparison-clause :- [:maybe ::lib.schema.mbql-clause/clause]
  [query                       :- ::lib.schema/query
   path                        :- ::lib.walk/stage-path
   optimize-temporal-value-fn  :- ifn?
   [tag opts field temporal-value] :- [:or :mbql.clause/< :mbql.clause/<= :mbql.clause/> :mbql.clause/>=]
   new-clause-constructor      :- ifn?]
  (if (date-field-with-day-bucketing? query path field)
    [tag opts (change-temporal-unit-to-default field) (change-temporal-unit-to-default temporal-value)]
    (if-let [new-bound (optimize-temporal-value-fn temporal-value (lib/raw-temporal-bucket field))]
      (new-clause-constructor (change-temporal-unit-to-default field) new-bound)
      (log/errorf "optimize-temporal-value-fn %s did not return a new bound" optimize-temporal-value-fn))))

(defmethod optimize-clause :<
  [query path clause]
  (optimize-comparison-clause query path #'temporal-value-lower-bound clause lib/<))

(defmethod optimize-clause :<=
  [query path clause]
  (optimize-comparison-clause query path #'temporal-value-upper-bound clause lib/<))

(defmethod optimize-clause :>
  [query path clause]
  (optimize-comparison-clause query path #'temporal-value-upper-bound clause lib/>=))

(defmethod optimize-clause :>=
  [query path clause]
  (optimize-comparison-clause query path #'temporal-value-lower-bound clause lib/>=))

(defmethod optimize-clause :between
  [query path [_tag _opts field lower-bound upper-bound]]
  (if (date-field-with-day-bucketing? query path field)
    (lib/between
     (change-temporal-unit-to-default field)
     (change-temporal-unit-to-default lower-bound)
     (change-temporal-unit-to-default upper-bound))
    (when-let [new-lower-bound (temporal-value-lower-bound lower-bound (lib/raw-temporal-bucket field))]
      (when-let [new-upper-bound (temporal-value-upper-bound upper-bound (lib/raw-temporal-bucket field))]
        (let [field' (change-temporal-unit-to-default field)]
          (lib/and
           (lib/>= field' new-lower-bound)
           (lib/<  (lib/fresh-uuids field') new-upper-bound)))))))

(def ^:private optimizable-clause-types
  (set (keys (methods optimize-clause))))

(defn- optimize-temporal-clauses* [query path clause]
  (when (lib/clause-of-type? clause optimizable-clause-types)
    (or (when (can-optimize-clause? clause)
          (u/prog1 (optimize-clause query path clause)
            (if <>
              (when-not (= clause <>)
                (log/trace "Optimized temporal filter clause"))
              ;; if for some reason `optimize-clause` doesn't return an optimized clause, log and error and use
              ;; the original. `can-optimize-clause?` shouldn't have said we could optimize this clause in the first
              ;; place
              (log/error "Error optimizing temporal clause: optimize-clause unexpectedly returned nil"))))
        clause)))

(mu/defn optimize-temporal-clauses :- ::lib.schema/query
  "Middleware that optimizes equality (`=` and `!=`) and comparison (`<`, `between`, etc.) clauses against
  bucketed datetime fields. Rewrites those clauses as logically equivalent clauses that do not use
  bucketing (i.e., their datetime unit is `:default`, meaning no bucketing functions need be applied).

    [:= [:field 1 {:temporal-unit :month}] [:absolute-datetime #t \"2019-09-01\" :month]]
    ->
    [:and
     [:>= [:field 1 {:temporal-unit :default}] [:absolute-datetime #t \"2019-09-01\" :month]]
     [:<  [:field 1 {:temporal-unit :default}] [:absolute-datetime #t \"2019-10-01\" :month]]]

  The equivalent SQL, before and after, looks like:

    -- before
    SELECT ... WHERE date_trunc('month', my_field) = date_trunc('month', timestamp '2019-09-01 00:00:00')

    -- after
    SELECT ... WHERE my_field >= timestamp '2019-09-01 00:00:00' AND my_field < timestamp '2019-10-01 00:00:00'

  The idea here is that by avoiding casts/extraction/truncation operations, databases will be able to make better use
  of indexes on these columns.

  This namespace expects to run *after* the `wrap-value-literals` middleware, meaning datetime literal strings like
  `\"2019-09-24\"` should already have been converted to `:absolute-datetime` clauses."
  [query :- ::lib.schema/query]
  (lib.walk/walk-stages
   query
   (fn [query path stage]
     (cond-> stage
       (seq (:filters stage))
       (update :filters
               (fn [filters]
                 (let [filters' (lib.walk/walk-clauses* filters #(optimize-temporal-clauses* query path %))]
                   (if (= filters' filters)
                     filters
                     ;; if we did some optimizations, we should flatten/deduplicate the filter clauses afterwards.
                     (lib/simplify-filters filters')))))

       (seq (:expressions stage))
       (update :expressions
               (fn [expressions]
                 (mapv (fn [[_ opts & _rest :as expr]]
                         (let [expr' (lib.walk/walk-clause expr #(optimize-temporal-clauses* query path %))]
                           (if (= expr' expr)
                             expr
                             (let [expr-name (:lib/expression-name opts)]
                               (cond-> expr'
                                 expr-name (lib.options/update-options assoc :lib/expression-name expr-name))))))
                       expressions)))))))
