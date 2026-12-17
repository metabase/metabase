(ns metabase.query-processor.middleware.wrap-value-literals
  "Middleware that wraps value literals in `value`/`absolute-datetime`/etc. clauses containing relevant type
  information; parses datetime string literals when appropriate."
  (:refer-clojure :exclude [select-keys])
  (:require
   #?@(:clj
       ([java-time.api :as t]
        [metabase.util.date-2 :as u.date]))
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.mbql-clause :as lib.schema.mbql-clause]
   [metabase.lib.types.isa :as lib.types.isa]
   [metabase.lib.walk :as lib.walk]
   [metabase.query-processor.error-type :as qp.error-type]
   ;; every path still reads field metadata from the ambient store when it's initialized, even the deprecated mbql5 shim
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [select-keys]])
  #?(:clj
     (:import
      (java.time LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime))))

#?(:clj (set! *warn-on-reflection* true))

;;; ClojureScript does not have the temporal half of this namespace yet: the `java.time` classes, and the parsing of
;;; temporal strings. A literal that needs it is an error there, and not a literal that is silently left as a string.
#?(:cljs
   (defn- throw-temporal-literal-not-supported [s]
     (throw (ex-info (str "Temporal literals do not compile yet: " (pr-str s) " would have to be parsed as a date or a"
                          " time.")
                     {:type qp.error-type/unsupported-feature, :literal s}))))

(defn- parse-temporal-string
  "Parse the temporal string `s` with no timezone to read it in."
  [s]
  #?(:clj  (u.date/parse s)
     :cljs (throw-temporal-literal-not-supported s)))

(defn- type-info-from-col [col]
  (when col
    (merge
     (select-keys col [:coercion-strategy :semantic-type :database-type])
     (when-let [unit (lib/raw-temporal-bucket col)]
       {:unit unit}))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(defn- ^:dynamic *type-info*
  "This is the type info for the LHS in something like

    [:= {} <lhs> <rhs>]

  usually a `:field` clause; we use this info to wrap `rhs` if it's a raw value e.g. `1`."
  [query path clause]
  (merge
   (when (lib/clause-of-type? clause :field)
     (type-info-from-col (lib.walk/apply-f-for-stage-at-path lib/metadata query path clause)))
   (let [expr-type (lib.walk/apply-f-for-stage-at-path lib/type-of query path clause)
         [_ {:keys [base-type]}] clause]
     {:base-type      (or base-type expr-type)
      :effective-type expr-type})))

;; TODO -- parsing the temporal string literals should be moved into `auto-parse-filter-values`, it's really a
;; separate transformation from just wrapping the value
(defonce ^{:private true
           :doc "Hierarchy grouping the java.time classes that share an [[add-type-info]] method. Kept separate from
  Clojure's global hierarchy so that these class registrations cannot collide with other users of the global
  hierarchy."}
  hierarchy
  (make-hierarchy))

#?(:clj
   (defn- derive!
     "Make `parent` an ancestor of `tag` in the temporal-class [[hierarchy]]."
     [tag parent]
     (alter-var-root #'hierarchy derive tag parent)
     nil))

(defmulti ^:private add-type-info
  "Wraps value literals in `:value` clauses that includes base type info about the Field they're being compared against
  for easy driver QP implementation. Temporal literals (e.g., ISO-8601 strings) get wrapped in `:time` or
  `:absolute-datetime` instead which includes unit as well; temporal strings get parsed and converted to "
  {:arglists '([x info & {:keys [parse-datetime-strings?]}])}
  ;; ClojureScript has no class hierarchy to dispatch on. It has methods for nil, for a string, and for any other value.
  (fn [x & _]
    #?(:clj  (class x)
       :cljs (cond
               (nil? x)    nil
               (string? x) js/String
               :else       js/Object)))
  :hierarchy #'hierarchy)

(defmethod add-type-info nil
  [_ info & _]
  (lib/value info nil))

(defmethod add-type-info #?(:clj Object :cljs js/Object)
  [this info & _]
  (lib/value info this))

#?(:clj
   (do
     (derive! LocalDate      ::->absolute-datetime)
     (derive! LocalDateTime  ::->absolute-datetime)
     (derive! OffsetDateTime ::->absolute-datetime)
     (derive! ZonedDateTime  ::->absolute-datetime)

     (prefer-method add-type-info ::->absolute-datetime Object)

     (defmethod add-type-info ::->absolute-datetime
       [this info & _]
       (lib/absolute-datetime this (get info :unit :default)))

     (derive! LocalTime  ::->time)
     (derive! OffsetTime ::->time)

     (prefer-method add-type-info ::->time Object)

     (defmethod add-type-info ::->time
       [this info & _]
       (lib/time this (get info :unit :default)))

     (defmulti ^:private coerce-temporal
       "Coerce temporal value `t` to `target-class`, or throw an Exception if it is an invalid conversion."
       {:arglists '([t target-class])}
       (fn [t target-class]
         [(class t) target-class]))

     (defn- throw-invalid-conversion [message]
       (throw (ex-info message {:type qp.error-type/invalid-query})))

     (defn- throw-invalid-date []
       (throw-invalid-conversion (i18n/tru "Invalid date literal: expected a date, got a time")))

     (defmethod coerce-temporal [java.time.LocalDate      java.time.LocalDate] [t _target-class]  t)
     (defmethod coerce-temporal [java.time.LocalTime      java.time.LocalDate] [_t _target-class] (throw-invalid-date))
     (defmethod coerce-temporal [java.time.OffsetTime     java.time.LocalDate] [_t _target-class] (throw-invalid-date))
     (defmethod coerce-temporal [java.time.LocalDateTime  java.time.LocalDate] [t _target-class]  (t/local-date t))
     (defmethod coerce-temporal [java.time.OffsetDateTime java.time.LocalDate] [t _target-class]  (t/local-date t))
     (defmethod coerce-temporal [java.time.ZonedDateTime  java.time.LocalDate] [t _target-class]  (t/local-date t))

     (defn- throw-invalid-time []
       (throw-invalid-conversion (i18n/tru "Invalid time literal: expected a time, got a date")))

     (defn- LocalTime->OffsetTime [t]
       (if (= (qp.timezone/results-timezone-id) "UTC")
         (t/offset-time t (t/zone-offset 0))
         ;; if the zone is something else, we'll just have to make do with a LocalTime, since there's no way to determine
         ;; what the appropriate offset to use for something like `US/Pacific` is for a give TIME with no DATE associated
         ;; with it.
         t))

     (defmethod coerce-temporal [LocalDate      LocalTime] [_t _target-class] (throw-invalid-time))
     (defmethod coerce-temporal [LocalTime      LocalTime] [t _target-class]  t)
     (defmethod coerce-temporal [OffsetTime     LocalTime] [t _target-class]  (t/local-time t))
     (defmethod coerce-temporal [LocalDateTime  LocalTime] [t _target-class]  (t/local-time t))
     (defmethod coerce-temporal [OffsetDateTime LocalTime] [t _target-class]  (t/local-time t))
     (defmethod coerce-temporal [ZonedDateTime  LocalTime] [t _target-class]  (t/local-time t))

     (defmethod coerce-temporal [LocalDate      OffsetTime] [_t _target-class] (throw-invalid-time))
     (defmethod coerce-temporal [LocalTime      OffsetTime] [t _target-class]  (LocalTime->OffsetTime t))
     (defmethod coerce-temporal [OffsetTime     OffsetTime] [t _target-class]  t)
     (defmethod coerce-temporal [LocalDateTime  OffsetTime] [t target-class]   (coerce-temporal (t/local-time t) target-class))
     (defmethod coerce-temporal [OffsetDateTime OffsetTime] [t _target-class]  (t/offset-time t))
     (defmethod coerce-temporal [ZonedDateTime  OffsetTime] [t _target-class]  (t/offset-time t))

     (defn- throw-invalid-datetime []
       (throw-invalid-conversion (i18n/tru "Invalid datetime literal: expected a date or datetime, got a time")))

     (defmethod coerce-temporal [LocalDate      LocalDateTime] [t _target-class]  (t/local-date-time t (t/local-time 0)))
     (defmethod coerce-temporal [LocalTime      LocalDateTime] [_t _target-class] (throw-invalid-datetime))
     (defmethod coerce-temporal [OffsetTime     LocalDateTime] [_t _target-class] (throw-invalid-datetime))
     (defmethod coerce-temporal [LocalDateTime  LocalDateTime] [t _target-class]  t)
     (defmethod coerce-temporal [OffsetDateTime LocalDateTime] [t _target-class]  (t/local-date-time t))
     (defmethod coerce-temporal [ZonedDateTime  LocalDateTime] [t _target-class]  (t/local-date-time t))

     (defmethod coerce-temporal [LocalDate      OffsetDateTime] [t target-class]   (coerce-temporal (t/local-date-time t (t/local-time 0)) target-class))
     (defmethod coerce-temporal [LocalTime      OffsetDateTime] [_t _target-class] (throw-invalid-datetime))
     (defmethod coerce-temporal [OffsetTime     OffsetDateTime] [_t _target-class] (throw-invalid-datetime))
     (defmethod coerce-temporal [LocalDateTime  OffsetDateTime] [t _target-class]  (t/offset-date-time t (qp.timezone/results-timezone-id)))
     (defmethod coerce-temporal [OffsetDateTime OffsetDateTime] [t _target-class]  t)
     (defmethod coerce-temporal [ZonedDateTime  OffsetDateTime] [t _target-class]  (t/offset-date-time t))

     (defmethod coerce-temporal [LocalDate      ZonedDateTime] [t target-class]   (coerce-temporal (t/local-date-time t (t/local-time 0)) target-class))
     (defmethod coerce-temporal [LocalTime      ZonedDateTime] [_t _target-class] (throw-invalid-datetime))
     (defmethod coerce-temporal [OffsetTime     ZonedDateTime] [_t _target-class] (throw-invalid-datetime))
     (defmethod coerce-temporal [LocalDateTime  ZonedDateTime] [t _target-class]  (t/zoned-date-time t (t/zone-id (qp.timezone/results-timezone-id))))
     (defmethod coerce-temporal [OffsetDateTime ZonedDateTime] [t _target-class]  t) ; OffsetDateTime is perfectly fine.
     (defmethod coerce-temporal [ZonedDateTime  ZonedDateTime] [t _target-class]  t)

     (defn- parse-temporal-string-literal-to-class [s target-class]
       (coerce-temporal (u.date/parse s) target-class))

     (defmulti ^:private parse-temporal-string-literal
       "Parse a temporal string literal like `2024-03-20` for use in a filter against a column with `effective-type`, e.g.
       `:type/Date`. The effective-type of the target column affects what we parse the string as; for example we'd parse
       the string above as a `LocalDate` for a `:type/Date` and a `OffsetDateTime` for a
       `:type/DateTimeWithTZ`."
       {:arglists '([effective-type s target-unit])}
       (fn [effective-type _s _target-unit]
         effective-type))

     (defmethod parse-temporal-string-literal :default
       [_effective-type s target-unit]
       (let [t (u.date/parse s (qp.timezone/results-timezone-id))]
         (lib/absolute-datetime t target-unit)))

     (defmethod parse-temporal-string-literal :type/Date
       [_effective-type s target-unit]
       (let [t (parse-temporal-string-literal-to-class s LocalDate)]
         (lib/absolute-datetime t target-unit)))

     (defmethod parse-temporal-string-literal :type/Time
       [_effective-type s target-unit]
       (let [t (parse-temporal-string-literal-to-class s LocalTime)]
         (lib/time t target-unit)))

     (defmethod parse-temporal-string-literal :type/TimeWithTZ
       [_effective-type s target-unit]
       (let [t (parse-temporal-string-literal-to-class s OffsetTime)]
         (lib/time t target-unit)))

     (defn- parse-datetime-string-literal [s target-unit klass]
       (let [t (parse-temporal-string-literal-to-class s klass)
             target-unit (if (and (= target-unit :default)
                                  (try (LocalDate/parse s) true (catch Exception _ false)))
                           :day
                           target-unit)]
         (lib/absolute-datetime t target-unit)))

     (defmethod parse-temporal-string-literal :type/DateTime
       [_effective-type s target-unit]
       (parse-datetime-string-literal s target-unit LocalDateTime))

     (defmethod parse-temporal-string-literal :type/DateTimeWithTZ
       [_effective-type s target-unit]
       (parse-datetime-string-literal s target-unit OffsetDateTime))

     (defmethod parse-temporal-string-literal :type/DateTimeWithZoneID
       [_effective-type s target-unit]
       (parse-datetime-string-literal s target-unit ZonedDateTime))))

(defmethod add-type-info #?(:clj String :cljs js/String)
  [s {:keys [unit], :as col} & {:keys [parse-datetime-strings?]
                                :or   {parse-datetime-strings? true}}]
  (if (and (or unit (when col (lib.types.isa/temporal? col)))
           parse-datetime-strings?
           (seq s))
    #?(:clj  (let [effective-type ((some-fn :effective-type :base-type) col)]
               (parse-temporal-string-literal effective-type s (or unit :default)))
       :cljs (throw-temporal-literal-not-supported s))
    (lib/value col s)))

;;; -------------------------------------------- wrap-literals-in-clause ---------------------------------------------

(def ^:private raw-value? (complement lib/clause?))

;; Some queries carry temporal literals in their portable / wire form — e.g. a Metabot-built query
;; whose repair layer leaves a bucketed literal as written wherever moving the bucket onto the column
;; would change the predicate, such as `[:absolute-datetime {} "2025-01-01" :month]` inside a
;; `count-where`; and on CLJS a string is the only representation. The comparison arms below parse
;; temporal strings that arrive as *raw* values, but would otherwise skip ones already wrapped in
;; `:absolute-datetime`, leaving a bare string that later middleware (e.g. `optimize-temporal-filters`)
;; chokes on. This predicate lets those arms detect such clauses; the unit travels with the string so
;; a `:year`/`:month` literal keeps its bucket instead of collapsing to the field's default when
;; re-parsed.
(defn- string-valued-absolute-datetime
  "If `x` is an `:absolute-datetime` clause whose literal is still an (unparsed) string, return a
  `[string unit]` pair of that inner string and the clause's temporal unit; otherwise `nil`."
  [x]
  (when (lib/clause-of-type? x :absolute-datetime)
    (let [[_tag _opts v unit] x]
      (when (string? v) [v unit]))))

(defn- wrappable-literal?
  "A raw value, or a string-valued `:absolute-datetime` that still needs parsing."
  [x]
  (or (raw-value? x)
      (some? (string-valued-absolute-datetime x))))

(defn- wrap-literal-against-field
  "Wrap a single comparison literal `x` against the type info of the `field` it is compared to.

  A raw value, or a string-valued `:absolute-datetime`, is re-parsed through [[add-type-info]] so it
  picks up the field's effective type and the report timezone — same as a raw string would. The
  comparison field's own bucket still wins, but when the field is *unbucketed* the literal's own unit
  is used as the fallback instead of `:default`, so e.g. `[:absolute-datetime {} \"2024\" :year]`
  against an unbucketed field keeps its `:year` bucket instead of collapsing to a single instant. A
  field carrying an explicit `:default` unit counts as unbucketed here — `add-default-temporal-unit`
  stamps `:default` onto every temporal field ref on `:temporal/requires-default-unit` drivers, and an
  LLM can author it directly — so the literal's unit still wins in that case.
  Anything else — an already-parsed `:absolute-datetime`, `:now`, `:relative-datetime`, another
  field — is returned untouched, so a *mixed* `:between` only wraps the bound(s) that need it."
  [query path field x]
  (if-let [[s unit] (string-valued-absolute-datetime x)]
    (let [col (*type-info* query path field)]
      ;; `contains?`, not `(#{nil :default} (:unit col))`: a set used as a fn returns the *found value*,
      ;; so it would report `nil` (falsy) for an unbucketed `nil`-unit field and drop the fallback.
      (add-type-info s (cond-> col
                         (and unit (contains? #{nil :default} (:unit col))) (assoc :unit unit))))
    (if (raw-value? x)
      (add-type-info x (*type-info* query path field))
      x)))

(defn- parse-fieldless-literal
  "Parse a string-valued `:absolute-datetime` standalone — using its own unit and no field type — for a
  comparison of two literals where there is no field to wrap against (e.g. `[:= <abs-datetime-string>
  <abs-datetime-string>]`). Without this the bare string survives to execution and later middleware
  (e.g. `optimize-temporal-filters`) chokes on it. Anything else is returned untouched."
  [x]
  (if-let [[s unit] (string-valued-absolute-datetime x)]
    ;; pre-parse to a `java.time` value (no field type / report timezone to apply here) so the result
    ;; is the literal's own value — a date-only string stays a `LocalDate`, not a timezone-dependent
    ;; instant — rather than routing through the tz-aware string path.
    (add-type-info (parse-temporal-string s) {:unit (or unit :default)})
    x))

(defn- wrap-value-literals-in-clause
  [query path clause]
  (match/match-one clause
    ;; two literals
    [(tag :guard #{:= :!= :< :> :<= :>=}) opts (x :guard raw-value?) (y :guard raw-value?)]
    (let [x-type (lib.schema.expression/type-of-resolved x)
          y-type (lib.schema.expression/type-of-resolved y)]
      [tag opts
       (add-type-info x {:base-type x-type :effective-type x-type})
       (add-type-info y {:base-type y-type :effective-type y-type})])

    ;; field and literal. `field` is guarded as *not* a wrappable literal so that a comparison of two
    ;; literals (e.g. `[:= <abs-datetime-string> <abs-datetime-string>]`) can't bind a literal as the
    ;; `field` and leave it unwrapped — it falls through unchanged instead.
    [(tag :guard #{:= :!= :< :> :<= :>=}) opts (field :guard (not (wrappable-literal? field))) (x :guard wrappable-literal?)]
    [tag opts field (wrap-literal-against-field query path field x)]

    ;; literal and field (literal on LHS)
    [(tag :guard #{:= :!= :< :> :<= :>=}) opts (x :guard wrappable-literal?) (field :guard (not (wrappable-literal? field)))]
    [tag opts (wrap-literal-against-field query path field x) field]

    ;; two literals, no field to wrap against — still parse a string-valued `:absolute-datetime` (using
    ;; its own unit) so a bare string can't survive to execution. Guarded on
    ;; `string-valued-absolute-datetime` so `[:= 1 2]`, two already-parsed bounds, etc. fall through
    ;; unchanged; raw values stay raw since there's no field type to attach.
    [(tag :guard #{:= :!= :< :> :<= :>=}) opts x y]
    (when (or (string-valued-absolute-datetime x) (string-valued-absolute-datetime y))
      [tag opts (parse-fieldless-literal x) (parse-fieldless-literal y)])

    [:datetime-diff opts (x :guard string?) (y :guard string?) unit]
    [:datetime-diff opts (add-type-info (parse-temporal-string x) nil) (add-type-info (parse-temporal-string y) nil) unit]

    [(tag :guard #{:datetime-add :datetime-subtract :convert-timezone :temporal-extract}) opts (field :guard string?) & args]
    (into [tag opts (add-type-info (parse-temporal-string field) nil)] args)

    ;; wrap each bound independently so a *mixed* `:between` — e.g. a string-valued `:absolute-datetime`
    ;; on one side and `:now` / `:relative-datetime` / an already-parsed `:absolute-datetime` on the
    ;; other — still gets the wrappable bound coerced instead of falling through unwrapped.
    [:between opts field min-val max-val]
    (when (or (wrappable-literal? min-val) (wrappable-literal? max-val))
      [:between
       opts
       field
       (wrap-literal-against-field query path field min-val)
       (wrap-literal-against-field query path field max-val)])

    [(tag :guard #{:starts-with :ends-with :contains}) opts field (s :guard string?) & more]
    (let [s (add-type-info s (*type-info* query path field), :parse-datetime-strings? false)]
      (into [tag opts field s] more))

    ;; do not match inner clauses
    _ nil))

(mu/defn wrap-value-literals :- ::lib.schema/query
  "Middleware that wraps ran value literals in `:value` (for integers, strings, etc.) or `:absolute-datetime` (for
  datetime strings, etc.) clauses which include info about the Field they are being compared to. This is done mostly
  to make it easier for drivers to write implementations that rely on multimethod dispatch (by clause name) -- they
  can dispatch directly off of these clauses."
  [query :- ::lib.schema/query]
  (lib.walk/walk-clauses query (fn [query _path-type path clause]
                                 (wrap-value-literals-in-clause query path clause))))

;;;
;;; Tangentially-related nonsense not used by the middleware
;;;
;;; TODO (Cam 2026-05-14) -- move this into Lib or somewhere else since this is just a raw MBQL transformation that
;;; only seems to be used by driver-specific parameter compilation code

#?(:clj
   (do
     (defn- type-info-no-query
       "This is like [[type-info*]] but specifically for supporting the legacy/deprecated [[wrap-value-literals-in-mbql]]
       function."
       [clause]
       (let [expr-type (lib.schema.expression/type-of-resolved clause)]
         (merge
          (when (and (lib/clause-of-type? clause :field)
                     (qp.store/initialized?))
            (let [[_tag _opts id-or-name] clause]
              (when (pos-int? id-or-name)
                (type-info-from-col (lib.metadata/field (qp.store/metadata-provider) id-or-name)))))
          (when-let [unit (lib/raw-temporal-bucket clause)]
            {:unit unit})
          {:base-type      expr-type
           :effective-type expr-type})))

     (mu/defn wrap-value-literals-in-mbql5 :- [:cat :keyword [:* :any]]
       "Given a normalized legacy MBQL query (important to desugar forms like `[:does-not-contain ...]` -> `[:not [:contains
       ...]]`), walks over the clause and annotates literals with type information.

       eg:

       [:not [:contains [:field 13 {:base_type :type/Text}] \"foo\"]]
       ->
       [:not [:contains [:field 13 {:base_type :type/Text}]
                        [:value {:base_type :type/Text, \"foo\"
                                 :semantic_type nil,
                                 :database_type \"VARCHAR\",
                                 :name \"description\"}]]]"
       [mbql :- ::lib.schema.mbql-clause/clause]
       (-> mbql
           lib/->mbql5
           (as-> $mbql (binding [*type-info* (fn [_query _path clause]
                                               (type-info-no-query clause))]
                         (-> (lib.walk/walk-clauses*
                              [$mbql]
                              (fn [clause]
                                (wrap-value-literals-in-clause nil nil clause)))
                             first)))))))
