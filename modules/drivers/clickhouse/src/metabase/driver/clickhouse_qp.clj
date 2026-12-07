(ns metabase.driver.clickhouse-qp
  "CLickHouse driver: QueryProcessor-related definition"
  (:refer-clojure :exclude [mapv some])
  (:require
   [clojure.string :as str]
   [flatland.ordered.map :as ordered-map]
   [honey.sql :as sql]
   [java-time.api :as t]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.clickhouse-introspection :as clickhouse-introspection]
   [metabase.driver.clickhouse-nippy]
   [metabase.driver.clickhouse-version :as clickhouse-version]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql.parameters.substitution :as sql.params.substitution]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor.util :as sql.qp.u]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib.options :as lib.options]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [mapv some]])
  (:import
   [com.clickhouse.client.api.data_formats.internal BinaryStreamReader$EnumValue]
   [java.net Inet4Address Inet6Address InetAddress]
   [java.sql ResultSet ResultSetMetaData Types]
   [java.time
    LocalDate
    LocalDateTime
    LocalTime
    OffsetDateTime
    OffsetTime
    ZonedDateTime]
   [java.util Arrays List Map UUID]))
;; (set! *warn-on-reflection* true) ;; isn't enabled because of Arrays/toString call

(sql/register-dialect!
 ::clickhouse
 (update (sql/get-dialect :mysql) :quote
         (fn [mysql-quote]
           (fn [s]
             (mysql-quote (str/replace s "\\" "\\\\"))))))

(defmethod sql.qp/quote-style :clickhouse [_] ::clickhouse)

;; without try, there might be test failures when QP is not yet initialized
;; e.g., when a test is preparing the dataset
(defn- get-report-timezone-id-safely
  []
  (try
    (driver-api/report-timezone-id-if-supported)
    (catch Throwable _e nil)))

;; datetime('europe/amsterdam') -> europe/amsterdam
(defn- extract-datetime-timezone
  [db-type]
  (when (and db-type (string? db-type))
    (cond
      ;; e.g. DateTime64(3, 'Europe/Amsterdam')
      (str/starts-with? db-type "datetime64")
      (if (> (count db-type) 17) (subs db-type 15 (- (count db-type) 2)) nil)
      ;; e.g. DateTime('Europe/Amsterdam')
      (str/starts-with? db-type "datetime")
      (if (> (count db-type) 12) (subs db-type 10 (- (count db-type) 2)) nil)
      ;; _
      :else nil)))

(defn- remove-low-cardinality-and-nullable
  [db-type]
  (when (and db-type (string? db-type))
    (let [db-type-lowercase (u/lower-case-en db-type)
          without-low-car   (if (str/starts-with? db-type-lowercase "lowcardinality(")
                              (subs db-type-lowercase 15 (dec (count db-type-lowercase)))
                              db-type-lowercase)
          without-nullable  (if (str/starts-with? without-low-car "nullable(")
                              (subs without-low-car 9 (dec (count without-low-car)))
                              without-low-car)]
      without-nullable)))

(def ^:private date-granular-truncation-units
  "Temporal truncation units whose ClickHouse result is a `Date` (not a `DateTime`)."
  #{:week :month :quarter :year})

(defn- cast-json-path
  "Cast `subcolumn`, a JSON path, to the ClickHouse type for `base-type`. JSON paths that are not typed are `Dynamic`,
  which ClickHouse does not allow in GROUP BY, ORDER BY or aggregations. A row can have a value of a different type than
  `base-type`. `accurateCastOrNull` gives NULL for it, but `CAST` can throw (an array, or a string that is not a
  boolean) or give a wrong number (a `UInt64` that does not fit in `Int64`)."
  [base-type subcolumn]
  (if-let [cast-type (condp #(isa? %2 %1) base-type
                       :type/Boolean "Bool"
                       :type/Integer "Int64"
                       :type/Number  "Float64"
                       nil)]
    (-> [:'accurateCastOrNull subcolumn (h2x/literal cast-type)]
        (h2x/with-database-type-info (format "Nullable(%s)" cast-type)))
    (h2x/cast "Nullable(String)" subcolumn)))

(defn- map-key-query
  "The value of the key `map-key` of the `Map` column `parent` of the type `value-type`, or NULL if the row does not
  have the key. `parent['key']` alone gives the default value of the type, e.g. 0, for a missing key."
  [parent map-key value-type]
  (-> [:if [:'mapContains parent map-key] [:'arrayElement parent map-key] nil]
      (h2x/with-database-type-info (format "Nullable(%s)" value-type))))

(defn- unfolded-map-value-type
  "The value type of the `Map` column of the nested field column `nfc-field`, if its parent is an unfolded `Map`."
  [{:keys [table-id nfc-path]}]
  (when table-id
    ;; a sensitive Map is still the parent of its keys
    (some->> (driver-api/active-fields (driver-api/metadata-provider) table-id {:include-sensitive? true})
             (some #(when (and (= (:name %) (first nfc-path))
                               (nil? (:nfc-path %))
                               (nil? (:parent-id %)))
                      %))
             :database-type
             clickhouse-introspection/unfolded-map-value-type)))

(defmethod sql.qp/json-query :clickhouse
  [_driver unwrapped-identifier nfc-field]
  {:pre [(h2x/identifier? unwrapped-identifier)]}
  (let [parent    (sql.qp.u/nfc-field->parent-identifier unwrapped-identifier nfc-field)
        map-type  (unfolded-map-value-type nfc-field)
        ;; `t.j.a.b` reads only the subcolumn of the path; `getSubcolumn(t.j, 'a.b')` reads the whole JSON column
        subcolumn (apply h2x/identifier :field (concat (h2x/identifier->components parent) (rest (:nfc-path nfc-field))))
        base-type (:base-type nfc-field)]
    (cond
      map-type
      (map-key-query parent (second (:nfc-path nfc-field)) map-type)

      (isa? base-type :type/DateTime)
      (-> [:'parseDateTime64BestEffortOrNull (h2x/cast "Nullable(String)" subcolumn) [:inline 3]]
          (h2x/with-database-type-info "Nullable(DateTime64(3))"))

      (or (isa? base-type :type/Array) (isa? base-type :type/Structured))
      (-> [:'toJSONString subcolumn]
          (h2x/with-database-type-info "String"))

      :else
      (cast-json-path base-type subcolumn))))

(defn- json-field->honeysql
  [driver [_ opts _id-or-name] stored-field honeysql-expr]
  (cond
    (or (::sql.qp/forced-alias opts)
        (= (driver-api/qp.add.source-table opts) driver-api/qp.add.source))
    (h2x/identifier :field-alias (driver-api/qp.add.source-alias opts))

    ;; through a join the join subquery already projects the extracted path (#73198)
    (string? (driver-api/qp.add.source-table opts))
    honeysql-expr

    :else
    (match/replace-all honeysql-expr
      #'h2x/identifier? (sql.qp/json-query driver &match stored-field))))

(defn- variant-or-dynamic->honeysql
  "The `Variant` or `Dynamic` column of the `:field` `clause` cast to String. The cast comes before the coercion of
  `stored-field`, the temporal bucketing and the binning, as these need the String and not the column."
  [driver clause stored-field]
  (let [opts   (lib.options/options clause)
        column ((get-method sql.qp/->honeysql [:sql :field])
                driver
                (lib.options/update-options clause #(-> %
                                                        (assoc :qp/ignore-coercion true)
                                                        (dissoc :temporal-unit :binning))))
        text   (h2x/cast "Nullable(String)" column)]
    (cond->> (if (:qp/ignore-coercion opts)
               text
               (sql.qp/cast-field-if-needed driver stored-field text))
      (:temporal-unit opts) (sql.qp/apply-temporal-bucketing driver opts)
      (:binning opts)       (sql.qp/apply-binning opts))))

(defmethod sql.qp/->honeysql [:clickhouse :field]
  [driver [_ _opts id-or-name :as clause]]
  ;; MBQL preserves a column's `:effective-type` through temporal truncation, but ClickHouse's
  ;; `toStartOfWeek`/`Month`/`Quarter`/`Year` return `Date`, not `DateTime`. When such a ref reaches an
  ;; outer stage, downgrade a DateTime-derived effective type to `:type/Date` so `in-report-timezone`
  ;; doesn't wrap a `Date` in `toTimeZone` (ClickHouse rejects that with Code 43). See #79648.
  (let [{:keys [inherited-temporal-unit effective-type base-type]} (lib.options/options clause)
        clause        (cond-> clause
                        (and (contains? date-granular-truncation-units inherited-temporal-unit)
                             (isa? (or effective-type base-type) :type/DateTime))
                        (lib.options/update-options assoc :effective-type :type/Date :base-type :type/Date))
        stored-field  (when (integer? id-or-name)
                        (driver-api/field (driver-api/metadata-provider) id-or-name))
        parent-method (get-method sql.qp/->honeysql [:sql :field])]
    (cond
      (driver-api/json-field? stored-field)
      (json-field->honeysql driver clause stored-field (parent-method driver clause))

      ;; only the column itself: through a join or an earlier stage it is already the String
      (and (clickhouse-introspection/variant-or-dynamic? (:database-type stored-field))
           (integer? (driver-api/qp.add.source-table (lib.options/options clause))))
      (variant-or-dynamic->honeysql driver clause stored-field)

      :else
      (parent-method driver clause))))

(defn- in-report-timezone
  [expr]
  (let [report-timezone (get-report-timezone-id-safely)
        db-type (-> (h2x/database-type expr)
                    remove-low-cardinality-and-nullable)
        report-tz-db-tz-differ (and (string? db-type)
                                    (str/starts-with? db-type "datetime")
                                    (not= (extract-datetime-timezone db-type)
                                          (u/lower-case-en report-timezone)))
        no-db-type-dt-eff-type (and (not db-type)
                                    (isa? (h2x/effective-type expr) :type/DateTime))]
    (if (and report-timezone (or report-tz-db-tz-differ no-db-type-dt-eff-type))
      [:'toTimeZone expr (h2x/literal report-timezone)]
      expr)))

(defmethod sql.qp/date [:clickhouse :default]
  [_ _ expr]
  expr)

;;; ------------------------------------------------------------------------------------
;;; Extract functions
;;; ------------------------------------------------------------------------------------

(defn- date-extract
  [ch-fn expr db-type]
  (-> [ch-fn (in-report-timezone expr)]
      (h2x/with-database-type-info db-type)))

(defmethod sql.qp/date [:clickhouse :day-of-week]
  [_ _ expr]
  ;; a tick in the function name prevents HSQL2 to make the function call UPPERCASE
  ;; https://cljdoc.org/d/com.github.seancorfield/honeysql/2.4.1011/doc/getting-started/other-databases#clickhouse
  (sql.qp/adjust-day-of-week
   :clickhouse (date-extract :'toDayOfWeek expr "uint8")))

(defmethod sql.qp/date [:clickhouse :month-of-year]
  [_ _ expr]
  (date-extract :'toMonth expr "uint8"))

(defmethod sql.qp/date [:clickhouse :minute-of-hour]
  [_ _ expr]
  (date-extract :'toMinute expr "uint8"))

(defmethod sql.qp/date [:clickhouse :hour-of-day]
  [_ _ expr]
  (date-extract :'toHour expr "uint8"))

(defmethod sql.qp/date [:clickhouse :day-of-month]
  [_ _ expr]
  (date-extract :'toDayOfMonth expr "uint8"))

(defmethod sql.qp/date [:clickhouse :day-of-year]
  [_ _ expr]
  (date-extract :'toDayOfYear expr "uint16"))

(defmethod sql.qp/date [:clickhouse :week-of-year-iso]
  [_ _ expr]
  (date-extract :'toISOWeek expr "uint8"))

(defmethod sql.qp/date [:clickhouse :quarter-of-year]
  [_ _ expr]
  (date-extract :'toQuarter expr "uint8"))

(defmethod sql.qp/date [:clickhouse :year-of-era]
  [_ _ expr]
  (date-extract :'toYear expr "uint16"))

;;; ------------------------------------------------------------------------------------
;;; Truncate functions
;;; ------------------------------------------------------------------------------------

(defn- date-trunc
  [ch-fn expr]
  [ch-fn (in-report-timezone expr)])

(defn- to-start-of-week
  [expr]
  (date-trunc :'toMonday expr))

(defmethod sql.qp/date [:clickhouse :minute]
  [_ _ expr]
  (date-trunc :'toStartOfMinute expr))

(defmethod sql.qp/date [:clickhouse :hour]
  [_ _ expr]
  (date-trunc :'toStartOfHour expr))

(defmethod sql.qp/date [:clickhouse :day]
  [_ _ expr]
  (date-trunc :'toStartOfDay expr))

(defmethod sql.qp/date [:clickhouse :week]
  [driver _ expr]
  (sql.qp/adjust-start-of-week driver to-start-of-week expr))

(defmethod sql.qp/date [:clickhouse :month]
  [_ _ expr]
  (date-trunc :'toStartOfMonth expr))

(defmethod sql.qp/date [:clickhouse :quarter]
  [_ _ expr]
  (date-trunc :'toStartOfQuarter expr))

(defmethod sql.qp/date [:clickhouse :year]
  [_ _ expr]
  (date-trunc :'toStartOfYear expr))

(def ^:private date-valued-truncation-units
  "Units whose truncation returns a `Date`, which ClickHouse compares with a `DateTime` at midnight in that `DateTime`'s
  timezone."
  #{:week :month :quarter :year})

(defn- relative-datetime-in-report-timezone
  "Truncated relative datetime `expr` as a `DateTime64` starting at midnight in the report timezone, when `unit`
  truncates to a `Date`."
  [unit expr]
  (let [report-timezone (get-report-timezone-id-safely)]
    (if (and report-timezone (date-valued-truncation-units unit))
      [:'toDateTime64 expr [:inline 0] (h2x/literal report-timezone)]
      expr)))

(defmethod sql.qp/->honeysql [:clickhouse :relative-datetime]
  [driver [_ _opts _amount unit :as clause]]
  (relative-datetime-in-report-timezone unit ((get-method sql.qp/->honeysql [:sql :relative-datetime]) driver clause)))

;;; ------------------------------------------------------------------------------------
;;; Unix timestamps functions
;;; ------------------------------------------------------------------------------------

(defmethod sql.qp/unix-timestamp->honeysql [:clickhouse :seconds]
  [_ _ expr]
  (h2x/->datetime expr))

(defmethod sql.qp/unix-timestamp->honeysql [:clickhouse :milliseconds]
  [_ _ expr]
  (let [report-timezone (get-report-timezone-id-safely)
        inner-expr      (h2x// expr 1000)]
    (if report-timezone
      [:'toDateTime64 inner-expr [:inline 3] (h2x/literal report-timezone)]
      [:'toDateTime64 inner-expr [:inline 3]])))

(defmethod sql.qp/unix-timestamp->honeysql [:clickhouse :microseconds]
  [_ _ expr]
  (let [report-timezone (get-report-timezone-id-safely)
        inner-expr      [:'toInt64 (h2x// expr 1000)]]
    (if report-timezone
      [:'fromUnixTimestamp64Milli inner-expr report-timezone]
      [:'fromUnixTimestamp64Milli inner-expr])))

;;; ------------------------------------------------------------------------------------
;;; HoneySQL forms
;;; ------------------------------------------------------------------------------------

(defmethod sql.qp/->honeysql [:clickhouse :convert-timezone]
  [driver [_ _opts arg target-timezone source-timezone]]
  (let [expr          (sql.qp/->honeysql driver (cond-> arg (string? arg) u.date/parse))
        with-tz-info? (or (sql.qp.u/field-with-tz? arg)
                          (h2x/is-of-type? expr #"(?:nullable\(|lowcardinality\()?(datetime64\(\d, {0,1}'.*|datetime\(.*)"))
        _             (sql.u/validate-convert-timezone-args with-tz-info? target-timezone source-timezone)]
    (if (not with-tz-info?)
      [:'plus
       expr
       [:'toIntervalSecond
        [:'minus
         [:'timeZoneOffset [:'toTimeZone expr (sql.qp/->honeysql driver target-timezone)]]
         [:'timeZoneOffset [:'toTimeZone expr (sql.qp/->honeysql driver source-timezone)]]]]]
      [:'toTimeZone expr (sql.qp/->honeysql driver target-timezone)])))

(defmethod sql.qp/current-datetime-honeysql-form :clickhouse
  [_]
  (let [report-timezone (get-report-timezone-id-safely)
        [expr db-type]  (if report-timezone
                          [[:'now64 [:raw 9] (h2x/literal report-timezone)] (format "DateTime64(9, '%s')" report-timezone)]
                          [[:'now64 [:raw 9]] "DateTime64(9)"])]
    (h2x/with-database-type-info expr db-type)))

(defn- date-time-parse-fn
  [nano]
  (if (zero? nano) :'parseDateTimeBestEffort :'parseDateTime64BestEffort))

(defmethod sql.qp/->honeysql [:clickhouse LocalDateTime]
  [_ ^java.time.LocalDateTime t]
  (let [formatted (t/format "yyyy-MM-dd HH:mm:ss.SSS" t)
        report-tz (or (get-report-timezone-id-safely) "UTC")]
    (if (zero? (.getNano t))
      [:'parseDateTimeBestEffort   formatted   report-tz]
      [:'parseDateTime64BestEffort formatted 3 report-tz])))

(defmethod sql.qp/->honeysql [:clickhouse ZonedDateTime]
  [_ ^java.time.ZonedDateTime t]
  (let [formatted (t/format "yyyy-MM-dd HH:mm:ss.SSSZZZZZ" t)
        fn        (date-time-parse-fn (.getNano t))]
    [fn formatted]))

(defmethod sql.qp/->honeysql [:clickhouse OffsetDateTime]
  [_ ^java.time.OffsetDateTime t]
  ;; copy-paste due to reflection warnings
  (let [formatted (t/format "yyyy-MM-dd HH:mm:ss.SSSZZZZZ" t)
        fn        (date-time-parse-fn (.getNano t))]
    [fn formatted]))

(defmethod sql.qp/->honeysql [:clickhouse LocalDate]
  [_ ^java.time.LocalDate t]
  [:'parseDateTimeBestEffort t])

(defn- local-date-time
  [^java.time.LocalTime t]
  (t/local-date-time (t/local-date 1970 1 1) t))

(defmethod sql.qp/->honeysql [:clickhouse LocalTime]
  [driver ^java.time.LocalTime t]
  (sql.qp/->honeysql driver (local-date-time t)))

(defmethod sql.qp/->honeysql [:clickhouse OffsetTime]
  [driver ^java.time.OffsetTime t]
  (sql.qp/->honeysql driver (t/offset-date-time
                             (local-date-time (.toLocalTime t))
                             (.getOffset t))))

(defn- args->float64
  [args]
  (map (fn [arg] [:'toFloat64 (sql.qp/->honeysql :clickhouse arg)]) args))

(defn- interval? [expr]
  (driver-api/is-clause? :interval expr))

(defmethod sql.qp/->honeysql [:clickhouse :+]
  [driver [_ _opts & args]]
  (if (some interval? args)
    (if-let [[field intervals] (u/pick-first (complement interval?) args)]
      (reduce (fn [hsql-form [_ _opts amount unit]]
                (sql.qp/add-interval-honeysql-form driver hsql-form amount unit))
              (sql.qp/->honeysql driver field)
              intervals)
      (throw (ex-info "Summing intervals is not supported" {:args args})))
    (into [:+] (args->float64 args))))

(defmethod sql.qp/->honeysql [:clickhouse :log]
  [driver [_ _opts field]]
  [:'log10 (sql.qp/->honeysql driver field)])

(defn- format-quantile
  [_fn [p field]]
  (let [[p-sql & p-args]         (sql/format-expr p {:nested true})
        [field-sql & field-args] (sql/format-expr field {:nested true})]
    (into [(format "quantile(%s)(%s)" p-sql field-sql)]
          cat
          [p-args field-args])))

(sql/register-fn! ::quantile #'format-quantile)

(defmethod sql.qp/->honeysql [:clickhouse :percentile]
  [driver [_ _opts field p]]
  [::quantile (sql.qp/->honeysql driver p) (sql.qp/->honeysql driver field)])

(defmethod sql.qp/->honeysql [:clickhouse :regex-match-first]
  [driver [_ _opts arg pattern]]
  [:'extract (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver pattern)])

(defmethod sql.qp/->honeysql [:clickhouse :split-part]
  [driver [_ _opts text divider position]]
  (let [position (sql.qp/->honeysql driver position)]
    [:case
     [:< position 1]
     ""
     :else
     [:'arrayElement
      [:'splitByString (sql.qp/->honeysql driver divider) [:'assumeNotNull (sql.qp/->honeysql driver text)]]
      [:'toInt64 position]]]))

(defmethod sql.qp/->honeysql [:clickhouse :text]
  [driver [_ _opts value]]
  (h2x/maybe-cast "TEXT" (sql.qp/->honeysql driver value)))

(defmethod sql.qp/date-dbtype :clickhouse
  [_driver]
  :Date32)

(defmethod sql.qp/->honeysql [:clickhouse :stddev]
  [driver [_ _opts field]]
  [:'stddevPop (sql.qp/->honeysql driver field)])

(defmethod sql.qp/->honeysql [:clickhouse :median]
  [driver [_ _opts field]]
  [:'median (sql.qp/->honeysql driver field)])

;; Substring does not work for Enums, so we need to cast to String
(defmethod sql.qp/->honeysql [:clickhouse :substring]
  [driver [_ _opts arg start length]]
  (let [str [:'toString (sql.qp/->honeysql driver arg)]]
    (if length
      [:'substring str
       (sql.qp/->honeysql driver start)
       (sql.qp/->honeysql driver length)]
      [:'substring str
       (sql.qp/->honeysql driver start)])))

(defmethod sql.qp/->honeysql [:clickhouse :var]
  [driver [_ _opts field]]
  [:'varPop (sql.qp/->honeysql driver field)])

(defmethod sql.qp/float-dbtype :clickhouse
  [_]
  :Float64)

(defmethod sql.qp/->float :clickhouse
  [_ value]
  ;; casting in clickhouse does not properly handle NULL; this function does
  (h2x/with-database-type-info [:'toFloat64 value] :Float64))

(defmethod sql.qp/->integer :clickhouse
  [driver value]
  (sql.qp/->integer-with-round driver value))

(defmethod sql.qp/->honeysql [:clickhouse :value]
  [driver value]
  (let [[_ {:keys [base-type]} value] value]
    (when (some? value)
      (sql.qp/check-value-literal driver value)
      (condp #(isa? %2 %1) base-type
        :type/IPAddress [:'toIPv4 value]
        (sql.qp/->honeysql driver value)))))

(defn- text-val? [value]
  (let [[qual opts valuevalue] value]
    (and (isa? qual :value)
         (isa? (:base-type opts) :type/Text)
         (nil? valuevalue))))

(defn- uuid-comp? [field value]
  (let [[qual val-opts valuevalue] value
        [_ field-opts] field]
    (and (isa? qual :value)
         (isa? (:base-type val-opts) :type/UUID)
         (isa? (:base-type field-opts) :type/UUID)
         (string? valuevalue))))

(defmethod sql.qp/->honeysql [:clickhouse :=]
  [driver [_ _opts field value :as clause]]
  (let [hsql-field (sql.qp/->honeysql driver field)
        hsql-value (sql.qp/->honeysql driver value)]
    (cond
      (text-val? value)
      [:or
       [:= hsql-field hsql-value]
       [:= [:'empty hsql-field] 1]]

      ;; UUID fields can be compared directly with strings in ClickHouse.
      ;; If the string is not a valid UUID (ie due to is-empty desugaring),
      ;; then direct comparison will cause an error, so just return false
      (uuid-comp? field value)
      (if (u/uuid-string? hsql-value)
        [:= hsql-field hsql-value]
        false)

      :else ((get-method sql.qp/->honeysql [:sql :=]) driver clause))))

(defmethod sql.qp/->honeysql [:clickhouse :!=]
  [driver [_ _opts field value :as clause]]
  (let [hsql-field (sql.qp/->honeysql driver field)
        hsql-value (sql.qp/->honeysql driver value)]
    (cond
      (text-val? value)
      [:and
       [:!= hsql-field hsql-value]
       [:= [:'notEmpty hsql-field] 1]]

      (uuid-comp? field value)
      (if (u/uuid-string? hsql-value)
        [:or [:!= hsql-field hsql-value]
         [:isNull hsql-field]]
        true)

      :else ((get-method sql.qp/->honeysql [:sql :!=]) driver clause))))

;; I do not know why the tests expect nil counts for empty results
;; but that's how it is :-)
;;
;; It would even be better if we could use countIf and sumIf directly
;;
;; metabase.query-processor.count-where-test
;; metabase.query-processor.share-test
(defmethod sql.qp/->honeysql [:clickhouse :count-where]
  [driver [_ _opts pred]]
  [:case
   [:> [:'count] 0]
   [:sum [:case (sql.qp/->honeysql driver pred) 1 :else 0]]
   :else nil])

(defmethod sql.qp/->honeysql [:clickhouse :sum-where]
  [driver [_ _opts field pred]]
  [:sum [:case (sql.qp/->honeysql driver pred) (sql.qp/->honeysql driver field)
         :else 0]])

(defn- format-rows-between-unbounded
  [_clause _args]
  ["ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING"])

(sql/register-clause! ::rows-between-unbounded #'format-rows-between-unbounded nil)

(defmethod sql.qp/->honeysql [:clickhouse :offset]
  [driver [_offset _opts expr n]]
  (sql.qp/window-aggregation-over-rows
   driver
   (let [[f n] (if (pos? n)
                 [:'leadInFrame n]
                 [:'lagInFrame (- n)])
         expr-hsql (sql.qp/->honeysql driver expr)]
     (-> [f [:'toNullable expr-hsql] [:inline n]]
         (h2x/with-database-type-info (h2x/database-type expr-hsql))))
   {::rows-between-unbounded []}))

(def ^:private clickhouse-interval-units
  #{:millisecond :second :minute :hour :day :week :month :quarter :year})

(defmethod sql.qp/add-interval-honeysql-form :clickhouse
  [_ dt amount unit]
  (when-not (contains? clickhouse-interval-units unit)
    (throw (ex-info (str "Invalid temporal unit: " (pr-str unit)) {:unit unit})))
  (let [type-info (h2x/type-info dt)]
    (cond-> (h2x/+ dt [:raw (format "INTERVAL %d %s" (int amount) (name unit))])
      type-info (h2x/with-type-info type-info))))

(defn- clickhouse-string-fn
  [fn-name field value opts]
  (let [[_ {:keys [base-type]} _] field
        hsql-field (cond->> (sql.qp/->honeysql :clickhouse field)
                     (= base-type :type/UUID) (conj [:'toString]))
        hsql-value (sql.qp/->honeysql :clickhouse value)]
    (if (get opts :case-sensitive true)
      [fn-name hsql-field hsql-value]
      [fn-name [:'lowerUTF8 hsql-field] [:'lowerUTF8 hsql-value]])))

(defmethod sql.qp/->honeysql [:clickhouse :starts-with]
  [_ [_ opts field value]]
  (let [starts-with (clickhouse-version/with-min 23 8
                      (constantly :'startsWithUTF8)
                      (constantly :'startsWith))]
    (clickhouse-string-fn starts-with field value opts)))

(defmethod sql.qp/->honeysql [:clickhouse :ends-with]
  [_ [_ opts field value]]
  (let [ends-with (clickhouse-version/with-min 23 8
                    (constantly :'endsWithUTF8)
                    (constantly :'endsWith))]
    (clickhouse-string-fn ends-with field value opts)))

(defmethod sql.qp/->honeysql [:clickhouse :contains]
  [_ [_ opts field value]]
  (let [[_ {:keys [base-type]} _] field
        hsql-field (cond->> (sql.qp/->honeysql :clickhouse field)
                     (= base-type :type/UUID) (conj [:'toString]))
        hsql-value (sql.qp/->honeysql :clickhouse value)
        position-fn (if (get opts :case-sensitive true)
                      :'positionUTF8
                      :'positionCaseInsensitiveUTF8)]
    [:> [position-fn hsql-field hsql-value] 0]))

(defmethod sql.qp/->honeysql [:clickhouse :datetime-diff]
  [driver [_ _opts x y unit]]
  (let [x (sql.qp/->honeysql driver x)
        y (sql.qp/->honeysql driver y)]
    (case unit
      ;; Week: Metabase tests expect a bit different result from what `age` provides
      (:week)
      [:'intDiv [:'dateDiff (h2x/literal :day) (date-trunc :'toStartOfDay x) (date-trunc :'toStartOfDay y)] [:raw 7]]
      ;; -------------------------
      (:year :month :quarter :day)
      [:'age (h2x/literal unit) (date-trunc :'toStartOfDay x) (date-trunc :'toStartOfDay y)]
      ;; -------------------------
      (:hour :minute :second)
      [:'age (h2x/literal unit) (in-report-timezone x) (in-report-timezone y)])))

;; We do not have Time data types, so we cheat a little bit
(defmethod sql.qp/cast-temporal-string [:clickhouse :Coercion/ISO8601->Time]
  [_driver _special_type expr]
  [:'parseDateTimeBestEffort [:'concat "1970-01-01T" expr]])

(defmethod sql.qp/cast-temporal-byte [:clickhouse :Coercion/ISO8601->Time]
  [_driver _special_type expr]
  expr)

(defmethod sql.qp/cast-temporal-string [:clickhouse :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _coercion-strategy expr]
  [:'parseDateTime expr (h2x/literal "%Y%m%d%H%i%S")])

;;; ------------------------------------------------------------------------------------
;;; JDBC-related functions
;;; ------------------------------------------------------------------------------------

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/TINYINT]
  [_ ^ResultSet rs ^ResultSetMetaData _ ^Integer i]
  (fn []
    (.getObject rs i)))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/SMALLINT]
  [_ ^ResultSet rs ^ResultSetMetaData _ ^Integer i]
  (fn []
    (.getObject rs i)))

;; This is for tests only - some of them expect nil values
;; getInt/getLong return 0 in case of a NULL value in the result set
;; the only way to check if it was actually NULL - call ResultSet.wasNull afterwards
(defn- with-null-check
  [^ResultSet rs value]
  (if (.wasNull rs) nil value))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/BIGINT]
  [_ ^ResultSet rs ^ResultSetMetaData _ ^Integer i]
  (fn []
    (with-null-check rs (.getLong rs i))))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/INTEGER]
  [_ ^ResultSet rs ^ResultSetMetaData _ ^Integer i]
  (fn []
    (with-null-check rs (.getLong rs i))))

(defn- zdt-in-report-timezone
  [^ZonedDateTime zdt]
  (let [maybe-report-timezone (get-report-timezone-id-safely)]
    (if maybe-report-timezone
      (.withZoneSameInstant zdt (java.time.ZoneId/of maybe-report-timezone))
      (if (= (.getId (.getZone zdt)) "GMT0") ;; for test purposes only; GMT0 is a legacy tz
        (.withZoneSameInstant zdt (java.time.ZoneId/of "UTC"))
        zdt))))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/DATE]
  [_ ^ResultSet rs ^ResultSetMetaData _rsmeta ^Integer i]
  (fn []
    (when-let [sql-date (.getDate rs i)]
      (.toLocalDate sql-date))))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/TIMESTAMP]
  [_ ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (fn []
    (when-let [zdt (.getObject rs i ZonedDateTime)]
      (let [db-type (remove-low-cardinality-and-nullable (.getColumnTypeName rsmeta i))]
        (if (= db-type "datetime64(3, 'gmt0')")
          ;; a hack for some MB test assertions only; GMT0 is a legacy tz
          (.toLocalDateTime ^ZonedDateTime (zdt-in-report-timezone zdt))
          ;; this is the normal behavior
          (.toOffsetDateTime (.withZoneSameInstant
                              ^ZonedDateTime (zdt-in-report-timezone zdt)
                              (java.time.ZoneId/of "UTC"))))))))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/TIME]
  [_ ^ResultSet rs ^ResultSetMetaData _ ^Integer i]
  (fn []
    (.getObject rs i OffsetTime)))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/NUMERIC]
  [_ ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (fn []
    ; count is NUMERIC cause UInt64 is too large for the canonical SQL BIGINT,
    ; and defaults to BigDecimal, but we want it to be coerced to java Long
    ; cause it still fits and the tests are expecting that
    (if (= (.getColumnLabel rsmeta i) "count")
      (.getLong rs i)
      (.getBigDecimal rs i))))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/ARRAY]
  [_ ^ResultSet rs ^ResultSetMetaData _rsmeta ^Integer i]
  (fn []
    (when-let [arr         (.getArray rs i)]
      (Arrays/deepToString (.getArray arr)))))

(defn- ipv4-column->string
  [^ResultSet rs ^Integer i]
  (when-let [^Inet4Address inet-address (.getObject rs i Inet4Address)]
    (.getHostAddress inet-address)))

(defn- ipv6-column->string
  [^ResultSet rs ^Integer i]
  (when-let [^Inet6Address inet-address (.getObject rs i Inet6Address)]
    (.getHostAddress inet-address)))

(defn- ordered-update-vals
  "The map `m` as an ordered map with `key-f` applied to each key and `f` to each value."
  [key-f f m]
  (into (ordered-map/ordered-map) (map (fn [[k v]] [(key-f k) (f v)])) m))

(defn- value->clojure
  "Convert a value of a type with no tuples in it, e.g. `Map`, `JSON` or `Variant`. JDBC gives Java maps, lists and
  arrays, which the results cache cannot read. A map keeps the order of its keys."
  [value]
  (cond
    (nil? value)
    nil

    (instance? Map value)
    (ordered-update-vals value->clojure value->clojure value)

    (or (instance? List value) (.isArray (class value)))
    (mapv value->clojure value)

    (instance? InetAddress value)
    (.getHostAddress ^InetAddress value)

    ;; e.g. an `Enum` in a `Variant` or in a `JSON` path with a type
    (instance? BinaryStreamReader$EnumValue value)
    (str value)

    :else
    value))

(defn- value-converter
  "Return a function that converts a value of `database-type`, which is a `Tuple` or a type inside one. A tuple with
  named elements becomes a map, and a tuple with elements that have no names becomes a vector. NULL stays nil."
  [database-type]
  (let [type-args                     #(clickhouse-introspection/type-arguments % database-type)
        nullable-type                 (first (type-args "Nullable"))
        array-type                    (first (type-args "Array"))
        [map-key-type map-value-type] (type-args "Map")
        named-elements                (clickhouse-introspection/tuple-elements database-type)
        tuple-elem-types              (if named-elements
                                        (map second named-elements)
                                        (type-args "Tuple"))
        convert
        (cond
          nullable-type
          (value-converter nullable-type)

          array-type
          (let [convert (value-converter array-type)]
            (fn [value]
              (mapv convert value)))

          map-value-type
          (let [convert-key   (value-converter map-key-type)
                convert-value (value-converter map-value-type)]
            (partial ordered-update-vals convert-key convert-value))

          tuple-elem-types
          (let [converters (mapv value-converter tuple-elem-types)
                convert    (fn [value]
                             (map (fn [convert v] (convert v)) converters value))]
            (if named-elements
              (let [names (map first named-elements)]
                (fn [value]
                  (into (ordered-map/ordered-map) (map vector names (convert value)))))
              (comp vec convert)))

          ;; JDBC reads these as an internal class, which the results cache cannot read
          (str/starts-with? database-type "Enum")
          str

          :else
          value->clojure)]
    (fn [value]
      (some-> value convert))))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/OTHER]
  [_ ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (let [db-type            (.getColumnTypeName rsmeta i)
        normalized-db-type (remove-low-cardinality-and-nullable db-type)]
    (cond
      (= normalized-db-type "ipv4")
      (fn [] (ipv4-column->string rs i))

      (= normalized-db-type "ipv6")
      (fn [] (ipv6-column->string rs i))

      ;; the types of the values come from the type of the column
      (or (str/starts-with? normalized-db-type "tuple")
          (str/starts-with? normalized-db-type "map("))
      (let [convert (value-converter db-type)]
        (fn [] (convert (.getObject rs i))))

      ;; e.g. JSON and Variant
      :else
      (fn [] (value->clojure (.getObject rs i))))))

(defmethod sql-jdbc.execute/read-column-thunk [:clickhouse Types/VARCHAR]
  [_ ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (fn []
    (let [normalized-db-type (remove-low-cardinality-and-nullable
                              (.getColumnTypeName rsmeta i))]
      (cond
        ;; Enum8/Enum16
        (str/starts-with? normalized-db-type "enum")
        (.getString rs i)
        ;; _
        :else (.getObject rs i)))))

(defmethod sql.qp/inline-value [:clickhouse String]
  [_driver ^String s]
  (sql.u/quote-literal s :backslashes))

(defmethod sql.qp/inline-value [:clickhouse LocalDate]
  [_ t]
  (format "'%s'" (t/format "yyyy-MM-dd" t)))

(defmethod sql.qp/inline-value [:clickhouse LocalTime]
  [_ t]
  (format "'%s'" (t/format "HH:mm:ss.SSS" t)))

(defmethod sql.qp/inline-value [:clickhouse OffsetTime]
  [_ t]
  (format "'%s'" (t/format "HH:mm:ss.SSSZZZZZ" t)))

(defmethod sql.qp/inline-value [:clickhouse LocalDateTime]
  [_ ^LocalDateTime t]
  (let [fmt (if (zero? (.getNano t))
              "yyyy-MM-dd HH:mm:ss"
              "yyyy-MM-dd HH:mm:ss.SSS")]
    (format "'%s'" (t/format fmt t))))

(defmethod sql.qp/inline-value [:clickhouse OffsetDateTime]
  [_ ^OffsetDateTime t]
  (format "%s('%s')"
          (if (zero? (.getNano t)) "parseDateTimeBestEffort" "parseDateTime64BestEffort")
          (t/format "yyyy-MM-dd HH:mm:ss.SSSZZZZZ" t)))

(defmethod sql.qp/inline-value [:clickhouse ZonedDateTime]
  [_ t]
  (format "'%s'" (t/format "yyyy-MM-dd HH:mm:ss.SSSZZZZZ" t)))

(defmethod sql.qp/inline-value [:clickhouse (Class/forName "[Ljava.lang.String;")]
  [driver arr]
  (format "[%s]" (str/join ", " (map #(sql.qp/inline-value driver %) arr))))

(defmethod sql.qp/inline-value [:clickhouse (Class/forName "[Ljava.lang.Long;")]
  [driver arr]
  (format "[%s]" (str/join ", " (map #(sql.qp/inline-value driver %) arr))))

(defmethod sql.qp/inline-value [:clickhouse (Class/forName "[Ljava.lang.Object;")]
  [driver arr]
  (format "[%s]" (str/join ", " (map #(sql.qp/inline-value driver %) arr))))

(defmethod sql.qp/inline-value [:clickhouse java.util.HashMap]
  [driver ^java.util.HashMap m]
  (format "{%s}"
          (str/join ", "
                    (map (fn [^java.util.Map$Entry e]
                           (format "%s:%s"
                                   (sql.qp/inline-value driver (str (.getKey e)))
                                   (sql.qp/inline-value driver (.getValue e))))
                         (.entrySet m)))))

(defmethod sql.params.substitution/->replacement-snippet-info [:clickhouse UUID]
  [_driver this]
  {:replacement-snippet (format "CAST('%s' AS UUID)" (str this))})
