(ns metabase.driver.postgres.query-processor
  "The SQL of the PostgreSQL driver: its methods for the multimethods of [[metabase.driver.sql.query-processor]], and
  for [[metabase.driver/db-start-of-week]], which the SQL for weeks reads. ClojureScript compiles this namespace too,
  which is why these methods are not in [[metabase.driver.postgres]] with the JDBC, sync and connection code of the
  driver.

  The keywords of this namespace are those of `metabase.driver.postgres`, such as
  `:metabase.driver.postgres/json-query`."
  (:refer-clojure :exclude [select-keys some])
  (:require
   #?(:cljs ["@js-joda/core" :refer [LocalDate]])
   [clojure.string :as str]
   [honey.sql :as sql]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common :as driver.common]
   [metabase.driver.postgres :as-alias postgres]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor.util :as sql.qp.u]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.temporal-bucketing :as lib.schema.temporal-bucketing]
   [metabase.lib.util :as lib.util]
   [metabase.query-processor.util.add-alias-info :as add]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [select-keys some]])
  #?(:clj
     (:import
      (java.time LocalDate))))

#?(:clj (set! *warn-on-reflection* true))

(defmethod driver/db-start-of-week :postgres
  [_]
  :monday)

(defmethod sql.qp/add-interval-honeysql-form :postgres
  [driver hsql-form amount unit]
  (h2x/add-interval-honeysql-form driver hsql-form amount unit))

(defmethod sql.qp/current-datetime-honeysql-form :postgres
  [driver]
  (h2x/current-datetime-honeysql-form driver))

(defmethod sql.qp/unix-timestamp->honeysql [:postgres :seconds]
  [_ _ expr]
  ;; without tagging the expression, other code will want to add a type
  (h2x/with-database-type-info [:to_timestamp expr] "timestamptz"))

(defmethod sql.qp/cast-temporal-string [:postgres :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _coercion-strategy expr]
  (h2x/with-database-type-info [:to_timestamp expr (h2x/literal "YYYYMMDDHH24MISS")] "timestamptz"))

(defmethod sql.qp/cast-temporal-byte [:postgres :Coercion/YYYYMMDDHHMMSSBytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/YYYYMMDDHHMMSSString->Temporal
                               [:convert_from expr (h2x/literal "UTF8")]))

(defmethod sql.qp/cast-temporal-byte [:postgres :Coercion/ISO8601Bytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/ISO8601->DateTime
                               [:convert_from expr (h2x/literal "UTF8")]))

(defn- extract [unit expr]
  [::h2x/extract unit expr])

(defn- make-time [hour minute second]
  (h2x/with-database-type-info [:make_time hour minute second] "time"))

(defn- time-trunc [unit expr]
  (let [hour   [::postgres/pg-conversion (extract :hour expr) :integer]
        minute (if (#{:minute :second} unit)
                 [::postgres/pg-conversion (extract :minute expr) :integer]
                 [:inline 0])
        second (if (= unit :second)
                 [::postgres/pg-conversion (extract :second expr) ::postgres/double]
                 [:inline (h2x/inline-float 0.0)])]
    (make-time hour minute second)))

(mu/defn- date-trunc
  [unit :- ::lib.schema.temporal-bucketing/unit.date-time.truncate
   expr :- ::h2x/honeysql-form]
  ;; Branches are ordered most-specific-first because `database-or-effective-type-isa?` checks `isa?` on the effective
  ;; type fallback: `:type/TimeWithTZ` is a descendant of `:type/Time`, so the timetz branch must run first to avoid a
  ;; nested-source-query `timetz` column being routed to the plain-time path (#75193, #68065).
  (cond
    (h2x/database-or-effective-type-isa? expr "timetz" :type/TimeWithTZ)
    (h2x/cast "timetz" (time-trunc unit expr))

    ;; apparently there is no convenient way to truncate a TIME column in Postgres, you can try to use `date_trunc`
    ;; but it returns an interval (??) and other insane things. This seems to be slightly less insane.
    (h2x/database-or-effective-type-isa? expr "time" :type/Time)
    (time-trunc unit expr)

    ;; postgres returns timestamp or timestamptz from `date_trunc`, so cast back if we've got a date column
    (h2x/database-or-effective-type-isa? expr "date" :type/Date)
    (h2x/cast "date" [:date_trunc (h2x/literal unit) expr])

    :else
    (let [expr' (h2x/->pg-timestamp expr)]
      (cond-> [:date_trunc (h2x/literal unit) expr']
        (h2x/type-info expr') (h2x/with-type-info (h2x/type-info expr'))))))

(defn- extract-from-timestamp [unit expr]
  (extract unit (h2x/->pg-timestamp expr)))

(defn- extract-integer [unit expr]
  (h2x/->integer (extract-from-timestamp unit expr)))

(defmethod sql.qp/date [:postgres :default]          [_ _ expr] expr)
(defmethod sql.qp/date [:postgres :second-of-minute] [_ _ expr] (extract-integer :second expr))
(defmethod sql.qp/date [:postgres :minute]           [_ _ expr] (date-trunc :minute expr))
(defmethod sql.qp/date [:postgres :minute-of-hour]   [_ _ expr] (extract-integer :minute expr))
(defmethod sql.qp/date [:postgres :hour]             [_ _ expr] (date-trunc :hour expr))
(defmethod sql.qp/date [:postgres :hour-of-day]      [_ _ expr] (extract-integer :hour expr))
(defmethod sql.qp/date [:postgres :day-of-month]     [_ _ expr] (extract-integer :day expr))
(defmethod sql.qp/date [:postgres :day-of-year]      [_ _ expr] (extract-integer :doy expr))
(defmethod sql.qp/date [:postgres :month]            [_ _ expr] (date-trunc :month expr))
(defmethod sql.qp/date [:postgres :month-of-year]    [_ _ expr] (extract-integer :month expr))
(defmethod sql.qp/date [:postgres :quarter]          [_ _ expr] (date-trunc :quarter expr))
(defmethod sql.qp/date [:postgres :quarter-of-year]  [_ _ expr] (extract-integer :quarter expr))
(defmethod sql.qp/date [:postgres :year]             [_ _ expr] (date-trunc :year expr))
(defmethod sql.qp/date [:postgres :year-of-era]      [_ _ expr] (extract-integer :year expr))

(defmethod sql.qp/date [:postgres :week-of-year-iso] [_driver _ expr] (extract-integer :week expr))

(defmethod sql.qp/date [:postgres :day-of-week]
  [driver _unit expr]
  ;; Postgres extract(dow ...) returns Sunday(0)...Saturday(6)
  ;;
  ;; Since that's different than what we normally consider the [[metabase.driver/db-start-of-week]] for Postgres
  ;; (Monday) we need to pass in a custom offset here
  (sql.qp/adjust-day-of-week driver
                             (h2x/+ (extract-integer :dow expr) 1)
                             (driver.common/start-of-week-offset-for-day :sunday)))

(defmethod sql.qp/date [:postgres :week]
  [_ _ expr]
  (sql.qp/adjust-start-of-week :postgres (partial date-trunc :week) expr))

(mu/defn- quoted? [database-type :- ::lib.schema.common/non-blank-string]
  (and (>= (count database-type) 2)
       (str/starts-with? database-type "\"")
       (str/ends-with? database-type "\"")))

(mu/defn- enum-type-components :- [:sequential {:min 1} :string]
  [database-type :- ::lib.schema.common/non-blank-string]
  (if (quoted? database-type)
    (str/split (subs database-type 1 (dec (count database-type))) #"\"\.\"" -1)
    [database-type]))

(mu/defn- enum-cast
  [database-type :- ::lib.schema.common/non-blank-string
   raw-value     :- ::h2x/honeysql-form]
  (-> [:cast raw-value (apply h2x/identifier :type-name (enum-type-components database-type))]
      (h2x/with-database-type-info database-type)))

(defmethod sql.qp/date [:postgres :day]
  [_ _ expr]
  (h2x/maybe-cast (h2x/database-type expr) (h2x/->date expr)))

(defmethod sql.qp/->honeysql [:postgres :convert-timezone]
  [driver [_ _opts arg target-timezone source-timezone]]
  (let [expr         (sql.qp/->honeysql driver (cond-> arg
                                                 (string? arg) u.date/parse))
        timestamptz? (or (sql.qp.u/field-with-tz? arg)
                         (h2x/is-of-type? expr "timestamptz")
                         (h2x/is-of-type? expr "timestamp with time zone"))
        _            (sql.u/validate-convert-timezone-args timestamptz? target-timezone source-timezone)
        ;; `TIMEZONE(zone, date)` implicitly promotes a `DATE` to `TIMESTAMPTZ` using the session (report) time zone
        ;; before converting. Cast dates to a plain `TIMESTAMP` first so the source timezone gets applied (#27186).
        expr (cond-> expr
               (or (instance? LocalDate expr)
                   (h2x/is-of-type? expr "date"))
               h2x/->timestamp)
        expr         [:timezone target-timezone (if (not timestamptz?)
                                                  [:timezone source-timezone expr]
                                                  expr)]]
    (h2x/with-type-info expr {:database-type "timestamp"
                              ::postgres/target-timezone target-timezone})))

(defn- current-datetime-in-parent-lhs-timezone
  "Return a HoneySQL form for the current datetime that shares the wall-clock frame of the enclosing filter's LHS.
  When the LHS is a convertTimezone expression targeting `target-tz`, wrap the driver's default NOW() with
  `TIMEZONE(target-tz, ...)` so both sides compare as plain timestamps in the same zone (#80155). Otherwise
  return the driver's default unchanged."
  [driver]
  (let [now (sql.qp/current-datetime-honeysql-form driver)]
    (if-let [target-tz (::postgres/target-timezone sql.qp/*parent-honeysql-col-type-info*)]
      (h2x/with-database-type-info [:timezone target-tz now] "timestamp")
      now)))

(defmethod sql.qp/->honeysql [:postgres :relative-datetime]
  [driver [_ _opts amount unit]]
  (let [now (current-datetime-in-parent-lhs-timezone driver)]
    (sql.qp/date driver unit (if (zero? amount)
                               now
                               (sql.qp/add-interval-honeysql-form driver now amount unit)))))

(defmethod sql.qp/->honeysql [:postgres :now]
  [driver _clause]
  (current-datetime-in-parent-lhs-timezone driver))

(defmethod sql.qp/->honeysql [:postgres :value]
  [driver [_ {:keys [base-type database-type] :as opts} raw-value]]
  (when (some? raw-value)
    (sql.qp/check-value-literal driver raw-value)
    (condp #(isa? %2 %1) base-type
      :type/PostgresBitString (h2x/cast :varbit raw-value)
      :type/IPAddress    (h2x/cast :inet raw-value)
      :type/PostgresEnum (enum-cast database-type raw-value)
      ((get-method sql.qp/->honeysql [:sql :value])
       driver [:value opts raw-value]))))

(defmethod sql.qp/->honeysql [:postgres :median]
  [driver [_ opts arg]]
  (sql.qp/->honeysql driver [:percentile opts arg 0.5]))

(defmethod sql.qp/datetime-diff [:postgres :year]
  [_driver _unit x y]
  (let [interval [:age (date-trunc :day y) (date-trunc :day x)]]
    (h2x/->integer (extract :year interval))))

(defmethod sql.qp/datetime-diff [:postgres :quarter]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :month x y) 3))

(defmethod sql.qp/datetime-diff [:postgres :month]
  [_driver _unit x y]
  (let [interval           [:age (date-trunc :day y) (date-trunc :day x)]
        year-diff          (extract :year interval)
        month-of-year-diff (extract :month interval)]
    (h2x/->integer (h2x/+ month-of-year-diff (h2x/* year-diff 12)))))

(defmethod sql.qp/datetime-diff [:postgres :week]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :day x y) 7))

(defmethod sql.qp/datetime-diff [:postgres :day]
  [_driver _unit x y]
  (h2x/- (h2x/cast :DATE y) (h2x/cast :DATE x)))

(defmethod sql.qp/datetime-diff [:postgres :hour]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :second x y) 3600))

(defmethod sql.qp/datetime-diff [:postgres :minute]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :second x y) 60))

(defmethod sql.qp/datetime-diff [:postgres :second]
  [_driver _unit x y]
  (let [seconds (h2x/- (extract-from-timestamp :epoch y) (extract-from-timestamp :epoch x))]
    (h2x/->integer [:trunc seconds])))

(defmethod sql.qp/float-dbtype :postgres
  [_]
  "DOUBLE PRECISION")

(defn- format-regex-match-first [_fn [identifier pattern]]
  (let [[identifier-sql & identifier-args] (sql/format-expr identifier {:nested true})
        [pattern-sql & pattern-args]       (sql/format-expr pattern {:nested true})]
    (into [(lib.util/format "substring(%s FROM %s)" identifier-sql pattern-sql)]
          cat
          [identifier-args
           pattern-args])))

(sql/register-fn! ::postgres/regex-match-first #'format-regex-match-first)

(defmethod sql.qp/->honeysql [:postgres :regex-match-first]
  [driver [_ _opts arg pattern]]
  (let [identifier (sql.qp/->honeysql driver arg)]
    [::postgres/regex-match-first identifier (sql.qp/->honeysql driver pattern)]))

(defmethod sql.qp/->honeysql [:postgres :split-part]
  [driver [_ _opts text divider position]]
  (let [position (sql.qp/->honeysql driver position)]
    [:case
     [:< position 1]
     ""
     :else
     [:split_part (sql.qp/->honeysql driver text) (sql.qp/->honeysql driver divider) position]]))

(defmethod sql.qp/->honeysql [:postgres :text]
  [driver [_ _opts value]]
  (h2x/maybe-cast "TEXT" (sql.qp/->honeysql driver value)))

(defn- format-pg-conversion [_fn [expr psql-type]]
  (let [[expr-sql & expr-args] (sql/format-expr expr {:nested true})]
    (into [(lib.util/format "%s::%s" expr-sql (name psql-type))]
          expr-args)))

(sql/register-fn! ::postgres/pg-conversion #'format-pg-conversion)

(defn- pg-conversion
  "HoneySQL form that adds a Postgres-style `::` cast e.g. `expr::type`.

    (pg-conversion :my_field ::integer) -> HoneySQL -[Compile]-> \"my_field\"::integer"
  [expr psql-type]
  [::postgres/pg-conversion expr psql-type])

(defn- format-text-array
  "Create a Postgres text array literal from a sequence of elements. Used for the `::json-query` stuff
  below.

    (sql/format-expr [::text-array \"A\" 1 \"B\" 2])
    =>
    [\"array[?, 1, ?, 2]::text[]\" \"A\" \"B\"]"
  [_fn [& elements]]
  (let [elements (for [element elements]
                   (if (number? element)
                     [:inline element]
                     (name element)))
        sql-args (map #(sql/format-expr % {:nested true}) elements)
        sqls     (map first sql-args)
        args     (mapcat rest sql-args)]
    (into [(lib.util/format "array[%s]::text[]" (str/join ", " sqls))]
          args)))

(sql/register-fn! ::postgres/text-array #'format-text-array)

(defn- format-json-query
  "e.g.

  ```clj
  [::json-query [::h2x/identifier :field [\"boop\" \"bleh\"]] \"bigint\" [\"meh\"]]
  =>
  [\"(boop.bleh#>> (array[?]::text[]))::bigint\" \"meh\"]
  ```

  The path argument is wrapped in an extra pair of parentheses so the `::text[]`
  cast is unambiguously bound to `array[...]` rather than to the result of `#>>`.
  Postgres' grammar gives `::` higher precedence than `#>>` so the parens are
  redundant for Postgres itself, but `sqlglot` (used by
  [[metabase.driver.sql/validate-impersonated-query*]] to canonicalize impersonated
  native SQL) parses `parent #>> array[?]::text[]` as `(parent #>> array[?])::text[]`
  and re-emits it with the cast wrapping the wrong expression — which then makes
  Postgres reject the query at execution. See #73776."
  [_fn [parent-identifier field-type names]]
  (let [names-text-array                 (into [::postgres/text-array] names)
        [parent-id-sql & parent-id-args] (sql/format-expr parent-identifier {:nested true})
        [path-sql & path-args]           (sql/format-expr names-text-array {:nested true})
        ;; same rule as [[h2x/cast]]: a plain type name is spliced as-is, anything else (the field's synced
        ;; `database-type`, which we can't trust to be a plain type name) is quoted as an identifier
        [type-sql]                       (if (h2x/raw-type-name? field-type)
                                           [field-type]
                                           (sql/format-expr (h2x/identifier :type-name field-type) {:nested true}))]
    (into [(lib.util/format "(%s#>> (%s))::%s" parent-id-sql path-sql type-sql)]
          cat
          [parent-id-args path-args])))

(sql/register-fn! ::postgres/json-query #'format-json-query)

(defmethod sql.qp/json-query :postgres
  [_driver unwrapped-identifier nfc-field]
  (assert (h2x/identifier? unwrapped-identifier)
          (lib.util/format "Invalid identifier: %s" (pr-str unwrapped-identifier)))
  (let [field-type        (:database-type nfc-field)
        nfc-path          (:nfc-path nfc-field)
        parent-identifier (sql.qp.u/nfc-field->parent-identifier unwrapped-identifier nfc-field)]
    [::postgres/json-query parent-identifier field-type (rest nfc-path)]))

(defmethod sql.qp/->honeysql [:postgres :field]
  [driver [_ opts id-or-name :as clause]]
  (let [stored-field  (when (integer? id-or-name)
                        (driver-api/field (driver-api/metadata-provider) id-or-name))
        parent-method (get-method sql.qp/->honeysql [:sql :field])
        identifier    (parent-method driver clause)]
    (cond
      (= (:database-type stored-field) "money")
      (pg-conversion identifier :numeric)

      (driver-api/json-field? stored-field)
      (cond
        (or (::sql.qp/forced-alias opts)
            (= (::add/source-table opts) ::add/source))
        (h2x/identifier :field-alias (::add/source-alias opts))

        ;; The field is referenced through a join (source-table is a join-alias
        ;; string). The join target is compiled as a subquery that already
        ;; projects this nfc column with JSON extraction applied — reference
        ;; the projected column directly instead of re-applying extraction,
        ;; which would derive the wrong column name through nested
        ;; projections. (#73198)
        (string? (::add/source-table opts))
        identifier

        :else
        (match/replace-all identifier
          #'h2x/identifier? (sql.qp/json-query driver &match stored-field)))

      :else
      identifier)))

;; Postgres is not happy with JSON fields which are in group-bys or order-bys
;; being described twice instead of using the alias.
;; Therefore, force the alias, but only for JSON fields to avoid ambiguity.
;; The alias names in JSON fields are unique wrt nfc path
(defmethod sql.qp/apply-top-level-clause
  [:postgres :breakout]
  [driver clause honeysql-form {breakout-fields :breakout, _fields-fields :fields :as query}]
  (let [stored-field-ids (map last breakout-fields)
        stored-fields    (map #(when (integer? %)
                                 (driver-api/field (driver-api/metadata-provider) %))
                              stored-field-ids)
        parent-method    (partial (get-method sql.qp/apply-top-level-clause [:sql :breakout])
                                  driver clause honeysql-form)
        qualified        (parent-method query)
        unqualified      (parent-method (update query
                                                :breakout
                                                #(sql.qp/rewrite-fields-to-force-using-column-aliases % {:is-breakout true})))]
    (if (some driver-api/json-field? stored-fields)
      (merge qualified
             (select-keys unqualified #{:group-by}))
      qualified)))

(defn- order-by-is-json-field?
  [clause n]
  (let [is-aggregation? (= (-> clause (nth n) (first)) :aggregation)
        stored-field-id (-> clause (nth n) (nth n))
        stored-field    (when (and (not is-aggregation?) (integer? stored-field-id))
                          (driver-api/field (driver-api/metadata-provider) stored-field-id))]
    (and
     (some? stored-field)
     (driver-api/json-field? stored-field))))

(defmethod sql.qp/->honeysql [:postgres :desc]
  [driver clause]
  (let [new-clause (if (order-by-is-json-field? clause 2)
                     (sql.qp/rewrite-fields-to-force-using-column-aliases clause)
                     clause)
        [_ opts ordered-clause] new-clause]
    ((get-method sql.qp/->honeysql [:sql :desc]) driver [:desc opts ordered-clause])))

(defmethod sql.qp/->honeysql [:postgres :asc]
  [driver clause]
  (let [new-clause (if (order-by-is-json-field? clause 2)
                     (sql.qp/rewrite-fields-to-force-using-column-aliases clause)
                     clause)
        [_ opts ordered-clause] new-clause]
    ((get-method sql.qp/->honeysql [:sql :asc]) driver [:asc opts ordered-clause])))
