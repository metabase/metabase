(ns metabase.driver.sql.query-processor
  "The Query Processor is responsible for translating the Metabase Query Language into HoneySQL SQL forms."
  (:refer-clojure :exclude [some mapv every? get-in select-keys empty? not-empty])
  (:require
   [clojure.string :as str]
   [honey.sql :as sql]
   [honey.sql.helpers :as sql.helpers]
   [honey.sql.protocols]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common :as driver.common]
   [metabase.driver.sql.query-processor.deprecated :as sql.qp.deprecated]
   [metabase.driver.sql.query-processor.format :as sql.qp.format]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.util :as lib.util]
   [metabase.lib.util.unique-name-generator :as lib.util.unique-name-generator]
   [metabase.lib.walk :as lib.walk]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.query-processor.util.add-alias-info :as add]
   [metabase.query-processor.util.persisted-cache :as qp.persisted]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [metabase.util.performance :as perf :refer [empty? every? get-in mapv not-empty select-keys some]]
   [potemkin :as p]
   [toucan2.pipeline :as t2.pipeline])
  (:import
   (java.time LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime)
   (java.util UUID)))

(set! *warn-on-reflection* true)

(p/import-vars
 [sql.qp.format
  format-honeysql
  quote-style])

(def source-query-alias
  "Alias to use for source queries, e.g.:

    SELECT __mb_source.*
    FROM ( SELECT * FROM some_table ) __mb_source"
  "__mb_source")

;; TODO (Cam 2026-08-11) "Inner query" is MBQL 4 terminology, since we're using MBQL 5 now, rename this to `stage` and
;; rename all the `inner-query` function args & local variables to `stage` as well
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *inner-query*
  "The INNER query currently being processed, for situations where we need to refer back to it."
  nil)

(defn- scan-nestable-sql
  "Single forward pass keeping track of what state we are currently in.
   Returns the index of the last top-level semicolon and the state at the end of the string."
  [^String sql]
  (let [n (.length sql)]
    (loop [i 0, state :normal, cut nil]
      (if (>= i n)
        {:cut cut, :state state}
        (let [c    (.charAt sql i)
              next (when (< (inc i) n) (.charAt sql (inc i)))]
          (case state
            :normal        (cond
                             (Character/isWhitespace c)      (recur (inc i) :normal cut)
                             (= c \;)                        (recur (inc i) :normal (or cut i))
                             (and (= c \-) (= next \-))      (recur (+ i 2) :line-comment cut)
                             (and (= c \/) (= next \*))      (recur (+ i 2) :block-comment cut)
                             (= c \')                        (recur (inc i) :string nil)
                             (= c \")                        (recur (inc i) :dquote nil)
                             (= c \`)                        (recur (inc i) :backtick nil)
                             :else                           (recur (inc i) :normal nil))
            :string        (cond
                             (not= c \')                     (recur (inc i) :string cut)
                             (= next \')                     (recur (+ i 2) :string cut)
                             :else                           (recur (inc i) :normal cut))
            :dquote        (cond
                             (not= c \")                     (recur (inc i) :dquote cut)
                             (= next \")                     (recur (+ i 2) :dquote cut)
                             :else                           (recur (inc i) :normal cut))
            :backtick      (cond
                             (not= c \`)                     (recur (inc i) :backtick cut)
                             (= next \`)                     (recur (+ i 2) :backtick cut)
                             :else                           (recur (inc i) :normal cut))
            :line-comment  (cond
                             (= c \newline)                  (recur (inc i) :normal cut)
                             :else                           (recur (inc i) :line-comment cut))
            :block-comment (cond
                             (and (= c \*) (= next \/))      (recur (+ i 2) :normal cut)
                             :else                           (recur (inc i) :block-comment cut))))))))

(defn make-nestable-sql*
  "See [[make-nestable-sql]] but does not wrap the result in parens."
  [sql]
  ;; Strip the trailing run of semicolons / whitespace / line comments.
  (let [cut     (:cut (scan-nestable-sql sql))
        trimmed (str/trimr (cond-> sql cut (subs 0 cut)))]
    (cond-> trimmed
      ;; Query could potentially end with a comment.
      (= :line-comment (:state (scan-nestable-sql trimmed)))
      (str "\n"))))

(defn make-nestable-sql
  "Do best effort edit to the `sql`, to make it nestable in subselect.

  That requires:

  - Removal of trailing comments (after the semicolon).
  - Removing the semicolon(s).
  - Squashing whitespace at the end of the string and replacinig it with newline. This is required in case some
    comments were preceding semicolon.
  - Wrapping the result in parens."
  [sql]
  (str "(" (make-nestable-sql* sql) ")"))

(defn- format-sql-source-query [_clause [sql params]]
  (into [(make-nestable-sql* sql)] params))

(sql/register-clause! ::sql-source-query #'format-sql-source-query :select)

(defn sql-source-query
  "Wrap clause in `::sql-source-query`. Does additional validation."
  [sql params]
  (when-not (string? sql)
    (throw (ex-info (tru "Expected native source query to be a string, got: {0}"
                         (.getCanonicalName (class sql)))
                    {:type  driver-api/qp.error-type.invalid-query
                     :query sql})))
  (when-not ((some-fn nil? sequential?) params)
    (throw (ex-info (tru "Expected native source query parameters to be sequential, got: {0}"
                         (.getCanonicalName (class params)))
                    {:type  driver-api/qp.error-type.invalid-query
                     :query params})))
  {::sql-source-query [sql params]})

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            Interface (Multimethods)                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn inline-num
  "Wrap number `n` in `:inline` when targeting Honey SQL 2."
  {:added "0.46.0"}
  [n]
  {:pre [(number? n)]}
  [:inline n])

(defn inline?
  "Is `honeysql-expr` a Honey SQL 2 `:inline` format?"
  {:added "0.46.0"}
  [honeysql-expr]
  (and (vector? honeysql-expr)
       (= (first honeysql-expr) :inline)))

(defn- untyped-inline-value [h2x]
  (let [unwrapped (h2x/unwrap-typed-honeysql-form h2x)]
    (cond
      (or (float?   unwrapped)
          (string?  unwrapped)
          (integer? unwrapped))
      unwrapped

      (inline? unwrapped)
      (second unwrapped)

      :else
      nil)))

;; this is the primary way to override behavior for a specific clause or object class.

(defmulti integer-dbtype
  "Return the name of the integer type we convert to in this database."
  {:added "0.55.0" :arglists '([driver])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod integer-dbtype :sql
  [_driver]
  :BIGINT)

(defmulti ->integer
  "Cast to integer"
  {:changelog-test/ignore true :added "0.45.0" :arglists '([driver honeysql-expr])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod ->integer :sql
  [driver value]
  (h2x/maybe-cast (integer-dbtype driver) value))

(defn coerce-integer
  "Convert honeysql numbers or text to integer, being smart about converting inline constants at compile-time."
  [driver h2x-expr]
  (let [inline (untyped-inline-value h2x-expr)]
    (cond
      (nil? h2x-expr)
      nil

      (not inline)
      (->integer driver h2x-expr)

      (float? inline)
      (h2x/with-database-type-info (inline-num (Math/round ^Double inline)) (integer-dbtype driver))

      (integer? inline)
      (h2x/with-database-type-info (inline-num inline) (integer-dbtype driver))

      (string? inline)
      (h2x/with-database-type-info (inline-num (Long/parseLong inline)) (integer-dbtype driver))

      :else
      (ex-info (str "Cannot convert " (pr-str h2x-expr) " to integer.")
               {:value h2x-expr}))))

(defmulti float-dbtype
  "Return the name of the floating point type we convert to in this database."
  {:added "0.55.0" :arglists '([driver])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod float-dbtype :sql
  [_driver]
  :double)

(defmulti ->float
  "Cast to float."
  {:changelog-test/ignore true :added "0.45.0" :arglists '([driver honeysql-expr])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod ->float :sql
  [driver value]
  (h2x/maybe-cast (float-dbtype driver) value))

(defn coerce-float
  "Convert honeysql numbers/strings to floats, being smart about converting inlines and constants at compile-time."
  [driver value]
  ;; The smarts of this function are to cast inline numbers and strings at
  ;; query-compile time (in Clojure) instead of in SQL
  (let [inline (untyped-inline-value value)]
    (cond
      (nil? value)
      nil

      (not inline)
      (->float driver value)

      (number? inline)
      (h2x/with-database-type-info (inline-num (double inline)) (float-dbtype driver))

      (string? inline)
      (h2x/with-database-type-info (inline-num (Double/parseDouble inline)) (float-dbtype driver))

      :else
      (ex-info (str "Cannot convert " (pr-str value) " to float.")
               {:value value}))))

(defmulti date-dbtype
  "Return the name of the date type we convert to in this database."
  {:added "0.55.0" :arglists '([driver])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod date-dbtype :sql
  [_driver]
  :date)

(defmulti ->date
  "Cast to date."
  {:added "0.55.0" :arglists '([driver honeysql-expr])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod ->date :sql
  [driver value]
  (h2x/maybe-cast (date-dbtype driver) value))

(defn ->integer-with-round
  "Helper function for drivers that need to round before converting to integer.

  Used in implementations of ->integer."
  [driver value]
  ;; value can be either string or float
  ;; if it's a float, conversion to float does nothing
  ;; if it's a string, we can't round, so we need to convert to float first
  (->> value
       (->float driver)
       (vector :round)
       (h2x/maybe-cast (integer-dbtype driver))))

(defmulti ^clojure.lang.MultiFn inline-value
  "Return an inline value (as a raw SQL string) for an object `x`, e.g.

    (inline-value :postgres (java-time.api/offset-date-time))
    ;; => \"timestamp with time zone '2024-07-01 23:35:18.407 +00:00'\""
  {:added "0.51.0", :arglists '(^String [driver x])}
  (fn [driver x]
    [(driver/dispatch-on-initialized-driver driver) (class x)])
  :hierarchy #'driver/hierarchy)

(defn- sqlize-value [x]
  ;; TODO (Cam 6/20/25) only do this when we're inside a QP context! Don't do this inside of Toucan query compilation!
  ;; This is a hack to attempt to not do it, but I don't think it works everywhere!
  (if (and driver/*driver*
           (not (or t2.pipeline/*resolved-query*
                    t2.pipeline/*parsed-args*)))
    (inline-value driver/*driver* x)
    (honey.sql.protocols/sqlize x)))

;;; Replace the implementation of [[honey.sql/sqlize-value]] with one that hands off to [[inline-value]] if driver is
;;; bound. This way we can have driver-specific inline behavior. Monkey-patching private functions like this is a little
;;; questionable for sure but I think it's justified here since there is on other way to consistently guarantee that we
;;; hand off to [[sqlize-value]] when compiling something inline.
(alter-var-root #'sql/sqlize-value (constantly sqlize-value))

(defmulti ->honeysql
  "Return an appropriate HoneySQL form for an object. Dispatches off both driver and either clause name or object class
  making this easy to override in any places needed for a given driver."
  {:added "0.37.0" :arglists '([driver mbql-expr-or-object])}
  (fn [driver x]
    [(driver/dispatch-on-initialized-driver driver) (driver-api/dispatch-by-clause-name-or-class x)])
  :hierarchy #'driver/hierarchy)

(defn compiled
  "Wraps a `honeysql-expr` in an psudeo-MBQL clause that prevents double-compilation if [[->honeysql]] is called on it
  again."
  {:added "0.46.0"}
  [honeysql-expr]
  [::compiled honeysql-expr])

(defmethod ->honeysql [:sql ::compiled]
  [_driver [_compiled honeysql-expr :as compiled-form]]
  ;; preserve metadata attached to the compiled form
  (with-meta honeysql-expr (meta compiled-form)))

(defn- format-compiled
  [_compiled [honeysql-expr]]
  (sql/format-expr honeysql-expr {:nested true}))

(sql/register-fn! ::compiled #'format-compiled)

(defmulti current-datetime-honeysql-form
  "HoneySQL form that should be used to get the current `datetime` (or equivalent). Defaults to `:%now`. Should ideally
  include the database type info on the form (ex: via [[h2x/with-type-info]]).

  While [[qp.timezone/with-pinned-now]] pins the clock, returns instead a literal of the pinned moment, typed like the
  driver's own form: the wall-clock time in the results timezone when that form is untyped or typed `timestamp` or
  `datetime`, and otherwise an instant."
  {:added "0.34.2" :arglists '([driver])}
  (fn [driver]
    (if (qp.timezone/pinned-now)
      ::pinned-now
      (driver/dispatch-on-initialized-driver driver)))
  :hierarchy #'driver/hierarchy)

(defmethod current-datetime-honeysql-form :sql
  [_driver]
  :%now)

(defn- zoned-type?
  "Whether a current-time form of database type `database-type` holds an instant rather than a wall-clock time. Counts
  an untyped form as a wall-clock time, which is right for Redshift's `GETDATE()`."
  [database-type]
  (boolean (and database-type
                (not (contains? #{"timestamp" "datetime"} (u/lower-case-en database-type))))))

(defmethod current-datetime-honeysql-form ::pinned-now
  [driver]
  (let [clock-form    ((get-method current-datetime-honeysql-form (driver/dispatch-on-initialized-driver driver))
                       driver)
        database-type (h2x/database-type clock-form)
        now           (qp.timezone/now)]
    (cond-> [:raw (inline-value driver (if (zoned-type? database-type)
                                         (t/offset-date-time now)
                                         (t/local-date-time now)))]
      database-type (h2x/with-database-type-info database-type))))

;; TODO - rename this to `temporal-bucket` or something that better describes what it actually does
(defmulti date
  "Return a HoneySQL form for truncating a date or timestamp field or value to a given resolution, or extracting a date
  component.

  `honeysql-expr` is already compiled to Honey SQL, so DO NOT call [[->honeysql]] on it."
  {:added "0.32.0" :arglists '([driver unit honeysql-expr])}
  (fn [driver unit _] [(driver/dispatch-on-initialized-driver driver) unit])
  :hierarchy #'driver/hierarchy)

;; default implementation for `:default` bucketing returns expression as-is
(defmethod date [:sql :default] [_ _ expr] expr)
;; We have to roll our own to account for arbitrary start of week

(defmethod date [:sql :second-of-minute] [_driver _ expr] (h2x/second expr))
(defmethod date [:sql :minute-of-hour]   [_driver _ expr] (h2x/minute expr))
(defmethod date [:sql :hour-of-day]      [_driver _ expr] (h2x/hour expr))

(defmethod date [:sql :week-of-year]
  [driver _ expr]
  ;; Some DBs truncate when doing integer division, therefore force float arithmetic
  (->honeysql driver [:ceil {} (compiled (h2x// (date driver :day-of-year (date driver :week expr)) 7.0))]))

(defmethod date [:sql :month-of-year]    [_driver _ expr] (h2x/month expr))
(defmethod date [:sql :quarter-of-year]  [_driver _ expr] (h2x/quarter expr))
(defmethod date [:sql :year-of-era]      [_driver _ expr] (h2x/year expr))
(defmethod date [:sql :week-of-year-iso] [_driver _ expr] (h2x/week expr))

(defmulti datetime-diff
  "Returns a HoneySQL form for calculating the datetime-diff for a given unit.
   This method is used by implementations of `->honeysql` for the `:datetime-diff`
   clause. It is recommended to implement this if you want to use the default SQL
   implementation of `->honeysql` for the `:datetime-diff`, which includes
   validation of argument types across all units."
  {:arglists '([driver unit field-or-value field-or-value]), :added "0.46.0"}
  (fn [driver unit _ _] [(driver/dispatch-on-initialized-driver driver) unit])
  :hierarchy #'driver/hierarchy)

(defn- days-till-start-of-first-full-week
  "Takes a datetime expression, return a HoneySQL form
  that calculate how many days from the Jan 1st till the start of `first full week`.

  A full week is a week that contains 7 days in the same year.

  Example:
  Assume start-of-week setting is :monday

    (days-till-start-of-first-full-week driver '2000-04-05')
    -> 2

  Because '2000-01-01' is Saturday, and 1st full week starts on Monday(2000-01-03)
  => 2 days"
  [driver honeysql-expr]
  (let [start-of-year                (date driver :year honeysql-expr)
        day-of-week-of-start-of-year (date driver :day-of-week start-of-year)]
    (h2x/- 8 day-of-week-of-start-of-year)))

(defn- week-of-year
  "Calculate the week of year for `:us` or `:instance` `mode`. Returns a Honey SQL expression.

  The idea for both modes are quite similar:
  - 1st Jan is always in the 1st week
  - the 2nd weeks start on the first `start-of-week` setting.

  The algorithm:
  week-of-year = 1 partial-week + `n` full-weeks
  Where:
  - partial-week: is the week that starts from 1st Jan, until the next `start-of-week`
  - full-weeks: are weeks that has all week-days are in the same year.

  Now, all we need to do is to find `full-weeks`, and it could be computed by this formula:
    full-weeks = ceil((doy - days-till-start-of-first-full-week) / 7)
  Where:
  - doy: is the day of year of the input date
  - days-till-start-of-first-full-week: is how many days from 1st Jan to the first start-of-week."
  [driver honeysql-expr mode]
  (let [days-till-start-of-first-full-week (binding [driver.common/*start-of-week*
                                                     (case mode
                                                       :us :sunday
                                                       :instance nil)]
                                             (days-till-start-of-first-full-week driver honeysql-expr))
        total-full-week-days               (h2x/- (date driver :day-of-year honeysql-expr)
                                                  days-till-start-of-first-full-week)
        total-full-weeks                   (->honeysql driver [:ceil {} (compiled (h2x// total-full-week-days 7.0))])]
    (->integer driver (h2x/+ 1 total-full-weeks))))

;; ISO8501 consider the first week of the year is the week that contains the 1st Thursday and week starts on Monday.
;; - If 1st Jan is Friday, then 1st Jan is the last week of previous year.
;; - If 1st Jan is Wednesday, then 1st Jan is in the 1st week.
(defmethod date
  [:sql :week-of-year-iso]
  [_driver _ honeysql-expr]
  (h2x/week honeysql-expr))

;; US consider the first week begins on 1st Jan, and 2nd week starts on the 1st Sunday
(defmethod date [:sql :week-of-year-us]
  [driver _ honeysql-expr]
  (week-of-year driver honeysql-expr :us))

;; First week begins on 1st Jan, the 2nd week will begins on the 1st [[metabase.lib-be.core/start-of-week]]
(defmethod date [:sql :week-of-year-instance]
  [driver _ honeysql-expr]
  (week-of-year driver honeysql-expr :instance))

(defmethod date
  [:sql :day-of-week-iso]
  [driver _ honeysql-expr]
  (binding [driver.common/*start-of-week* :monday]
    (date driver :day-of-week honeysql-expr)))

;; add-interval-honeysql-form is also defined in metabase.util.honey-sql-2 for Postgres, MySQL/MariaDB, and H2. Prefer
;; that for app db queries to avoid unnecessary dependencies on the driver module.
(defmulti add-interval-honeysql-form
  "Return a HoneySQL form that represents addition of some temporal interval to the original `hsql-form`.
  `unit` is one of the units listed in [[metabase.util.date-2/add-units]].

    (add-interval-honeysql-form :my-driver hsql-form 1 :day) -> [:date_add hsql-form 1 (h2x/literal 'day')]

  `amount` is usually an integer, but can be floating-point for units like seconds. For drivers that support
  `:date-arithmetics/expression-amount`, it can also be a HoneySQL form that returns an integer or null. The result is
  null if the amount is.

  This multimethod can be extended by drivers in their respective namespaces."
  {:added "0.34.2" :arglists '([driver hsql-form amount unit])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defn check-interval-unit
  "Return `unit` when it is a supported temporal interval unit, otherwise throw an invalid-query error."
  [unit]
  (when-not (contains? driver-api/datetime-interval-units unit)
    (throw (ex-info (tru "Invalid temporal unit: {0}" (pr-str unit))
                    {:type driver-api/qp.error-type.invalid-query
                     :unit unit})))
  unit)

(mu/defn adjust-start-of-week
  "Truncate to the day the week starts on.

  `truncate-fn` is a function with the signature

    (truncate-fn expr) => truncated-expr"
  [driver      :- :keyword
   truncate-fn :- ifn?
   expr        :- [:maybe [:or :keyword :string number? :boolean sequential? inst? [:fn #(instance? java.time.temporal.Temporal %)]]]]
  (let [offset (driver.common/start-of-week-offset driver)]
    (if (not= offset 0)
      (add-interval-honeysql-form driver
                                  (truncate-fn (add-interval-honeysql-form driver expr offset :day))
                                  (- offset) :day)
      (truncate-fn expr))))

(mu/defn adjust-day-of-week
  "Adjust day of week to respect the [[metabase.lib-be.core/start-of-week]] Setting.

  The value a `:day-of-week` extract should return depends on the value of `start-of-week`, by default Sunday.

  * `1` = first day of the week (e.g. Sunday)
  * `7` = last day of the week (e.g. Saturday)

  This assumes `day-of-week` as returned by the driver is already between `1` and `7` (adjust it if it's not). It
  adjusts as needed to match `start-of-week` by the [[driver.common/start-of-week-offset]], which comes
  from [[driver/db-start-of-week]]."
  ([driver                    :- :keyword
    day-of-week-honeysql-expr :- [:maybe [:or :keyword :string number? :boolean sequential? inst? [:fn #(instance? java.time.temporal.Temporal %)]]]]
   (adjust-day-of-week driver day-of-week-honeysql-expr (driver.common/start-of-week-offset driver)))

  ([driver                    :- :keyword
    day-of-week-honeysql-expr :- [:maybe [:or :keyword :string number? :boolean sequential? inst? [:fn #(instance? java.time.temporal.Temporal %)]]]
    offset                    :- :int]
   (adjust-day-of-week driver day-of-week-honeysql-expr offset h2x/mod))

  ([driver                    :- :keyword
    day-of-week-honeysql-expr :- [:maybe [:or :keyword :string number? :boolean sequential? inst? [:fn #(instance? java.time.temporal.Temporal %)]]]
    offset :- :int
    mod-fn :- ifn?]
   (cond
     (inline? offset) (recur driver day-of-week-honeysql-expr (second offset) mod-fn)
     (zero? offset)   day-of-week-honeysql-expr
     (neg? offset)    (recur driver day-of-week-honeysql-expr (+ offset 7) mod-fn)
     ;; `((dow + offset - 1) % 7) + 1` shifts the day-of-week into the range [1, 7] and propagates NULL.
     :else            (let [shifted (if (= offset 1)
                                      day-of-week-honeysql-expr
                                      (h2x/+ day-of-week-honeysql-expr (dec offset)))]
                        (-> (h2x/+ (mod-fn shifted (inline-num 7)) (inline-num 1))
                            (h2x/with-database-type-info (or (h2x/database-type day-of-week-honeysql-expr)
                                                             "integer")))))))

(defmulti unix-timestamp->honeysql
  "Return a HoneySQL form appropriate for converting a Unix timestamp integer field or value to an proper SQL Timestamp.
  `seconds-or-milliseconds` refers to the resolution of the int in question and with be either `:seconds` or
  `:milliseconds`.

  There is a default implementation for `:milliseconds` the recursively calls with `:seconds` and `(expr / 1000)`."
  {:arglists '([driver seconds-or-milliseconds honeysql-expr]), :added "0.35.0"}
  (fn [driver seconds-or-milliseconds _] [(driver/dispatch-on-initialized-driver driver) seconds-or-milliseconds])
  :hierarchy #'driver/hierarchy)

(defmulti cast-temporal-string
  "Cast a string representing "
  {:arglists '([driver coercion-strategy honeysql-expr]), :added "0.38.0"}
  (fn [driver coercion-strategy _] [(driver/dispatch-on-initialized-driver driver) coercion-strategy])
  :hierarchy #'driver/hierarchy)

(defmethod cast-temporal-string :default
  [driver coercion-strategy _expr]
  (throw (ex-info (tru "Driver {0} does not support {1}" driver coercion-strategy)
                  {:type driver-api/qp.error-type.unsupported-feature
                   :coercion-strategy coercion-strategy})))

(defmethod unix-timestamp->honeysql [:sql :milliseconds]
  [driver _ expr]
  (unix-timestamp->honeysql driver :seconds (h2x// expr 1000.0)))

(defmethod unix-timestamp->honeysql [:sql :microseconds]
  [driver _ expr]
  (unix-timestamp->honeysql driver :seconds (h2x// expr 1000000.0)))

(defmethod unix-timestamp->honeysql [:sql :nanoseconds]
  [driver _ expr]
  (unix-timestamp->honeysql driver :seconds (h2x// expr 1000000000.0)))

(defmulti cast-temporal-byte
  "Cast a byte field"
  {:arglists '([driver coercion-strategy expr]), :added "0.38.0"}
  (fn [driver coercion-strategy _] [(driver/dispatch-on-initialized-driver driver) coercion-strategy])
  :hierarchy #'driver/hierarchy)

(defmethod cast-temporal-byte :default
  [driver coercion-strategy _expr]
  (throw (ex-info (tru "Driver {0} does not support {1}" driver coercion-strategy)
                  {:type driver-api/qp.error-type.unsupported-feature})))

(defmulti apply-top-level-clause
  "Implementations of this methods define how the SQL Query Processor handles various top-level MBQL clauses. Each
  method is called when a matching clause is present in `query`, and should return an appropriately modified version
  of `honeysql-form`. Most drivers can use the default implementations for all of these methods, but some may need to
  override one or more (e.g. SQL Server needs to override this method for the `:limit` clause, since T-SQL uses `TOP`
  instead of `LIMIT`)."
  {:added "0.32.0", :arglists '([driver top-level-clause honeysql-form inner-query]), :style/indent [:form]}
  (fn [driver top-level-clause _honeysql-form _inner-query]
    [(driver/dispatch-on-initialized-driver driver) top-level-clause])
  :hierarchy #'driver/hierarchy)

(defmethod apply-top-level-clause :default
  [_ _ honeysql-form _]
  honeysql-form)

(defmulti json-query
  "Reaches into a JSON field (that is, a field with a defined `:nfc-path`).

  Lots of SQL DB's have denormalized JSON fields and they all have some sort of special syntax for dealing with
  indexing into it. Implement the special syntax in this multimethod."
  {:changelog-test/ignore true, :arglists '([driver identifier json-field]), :added "0.43.1"}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               inline-value impls                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

;;; we can go ahead and add implementations for the classes that implement [[honey.sql.protocols/InlineValue]], except
;;; for `Object`, since we want it to fall back to `:default` and log a warning

(doseq [[klass {method :sqlize}] (:impls honey.sql.protocols/InlineValue)
        :when (not= klass Object)]
  (.addMethod inline-value [:sql klass] (fn [_driver x]
                                          (method x))))

(defmethod inline-value :default
  [driver object]
  ;; if we're seeing this, we need to fix [[sqlize-value]] better so it doesn't do its thing inside of Toucan 2 queries.
  ;; If [[driver/*driver*]] is bound we should NOT be using that to compile app DB queries.
  (when (= driver :mongo)
    (log/errorf "%s is being called inside Toucan query compilation! This is an error and can lead to broken app DB queries." `sqlize-value))
  ;; default implementation of [[honey.sql.protocols/sqlize]] is just [[clojure.core/str]], that is almost certainly not
  ;; what we want to do, so log a warning
  (log/warnf "No implementation of %s for [%s %s], falling back to default implementation of %s"
             `inline-value
             driver
             (some-> object class .getCanonicalName)
             `honey.sql.protocols/sqlize)
  (honey.sql.protocols/sqlize object))

(defmethod inline-value [:sql Number]
  [_driver n]
  (str n))

(defmethod inline-value [:sql LocalTime]
  [_driver t]
  (format "time '%s'" (u.date/format "HH:mm:ss.SSS" t)))

(defmethod inline-value [:sql OffsetTime]
  [_driver t]
  (format "time with time zone '%s'" (u.date/format "HH:mm:ss.SSS xxx" t)))

(defmethod inline-value [:sql LocalDate]
  [_driver t]
  (format "date '%s'" (u.date/format t)))

(defmethod inline-value [:sql LocalDateTime]
  [_driver t]
  (format "timestamp '%s'" (u.date/format "yyyy-MM-dd HH:mm:ss.SSS" t)))

(defmethod inline-value [:sql OffsetDateTime]
  [_driver t]
  (format "timestamp with time zone '%s'" (u.date/format "yyyy-MM-dd HH:mm:ss.SSS xxx" t)))

(defmethod inline-value [:sql ZonedDateTime]
  [driver t]
  (inline-value driver (t/offset-date-time t)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           Low-Level ->honeysql impls                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- throw-double-compilation-error
  "[[->honeysql]] shouldn't be getting called on something that is already Honey SQL. Prior to 46/Honey SQL 2, this
  would not usually cause problems because we could easily distinguish between MBQL clauses and Honey SQL record
  types; with Honey SQL 2, clauses are basically indistinguishable from MBQL, and some things exist in both, like `:/`
  and `:ceil`; it's more important that we be careful about avoiding double-compilation to prevent bugs or redundant
  expressions.

  The exception to this rule is [[h2x/identifier]] -- for historical reasons, drivers were encouraged to do this in
  the past and some rely on this behavior (see ;;; [[metabase.driver.bigquery-cloud-sdk.query-processor]]
  and [[metabase.driver.snowflake]] for example). Maybe we come up with some better way to handle this -- e.g. maybe
  [[h2x/identifier]] should be replaced with a `sql.qp` multimethod so driver-specific behavior can happen as we
  generate Honey SQL, not afterwards.

  If you see this warning, it usually means you are passing a Honey SQL form to a method that expects an MBQL form,
  usually [[->honeysql]]; this probably means you're recursively calling [[->honeysql]] when you should not be.

  You can use [[compiled]] to prevent this error, to work around situations where you need to compile something to
  Honey SQL and then pass it to a method that expects MBQL. This should be considered an icky HACK and you should only
  do this if you cannot actually fix your code."
  [driver x]
  ;; not i18n'ed because this is meant to be developer-facing.
  (throw
   (ex-info (format "%s called on something already compiled to Honey SQL, or something unknown. See %s for more info."
                    `->honeysql
                    `throw-double-compilation-error)
            {:driver driver
             :expr   x
             :type   driver-api/qp.error-type.driver})))

(defmethod ->honeysql :default
  [driver x]
  (when (and (vector? x)
             (keyword? (first x)))
    (throw-double-compilation-error driver x))
  ;; user-facing only so it doesn't need to be i18n'ed
  (throw (ex-info (format "Don't know how to compile %s to Honey SQL: implement %s for %s"
                          (pr-str x)
                          `->honeysql
                          (pr-str [driver (driver-api/dispatch-by-clause-name-or-class x)]))
                  {:driver driver
                   :expr   x
                   :type   driver-api/qp.error-type.driver})))

(defmethod ->honeysql [:sql nil]
  [_driver _this]
  nil)

(defmethod ->honeysql [:sql Object]
  [_driver this]
  this)

(defmethod ->honeysql [:sql clojure.lang.IPersistentMap]
  [driver _this]
  (throw (ex-info "Unexpected ->honeysql call on a map"
                  {:driver driver, :type driver-api/qp.error-type.invalid-query})))

(defmethod ->honeysql [:sql Number]
  [_driver n]
  (inline-num n))

(defn check-value-literal
  "Throw an invalid-query error unless `value` is a scalar literal usable in a `:value` clause for `driver`."
  [driver value]
  (when (coll? value)
    (throw (ex-info "Unexpected collection in a :value clause"
                    {:driver driver, :type driver-api/qp.error-type.invalid-query}))))

(defmethod ->honeysql [:sql :value]
  [driver [_ {:keys [base-type effective-type]} value]]
  (when (some? value)
    (check-value-literal driver value)
    (condp #(isa? %2 %1) (or effective-type base-type)
      ;; When we are dealing with a uuid type we should try to convert to a real UUID
      ;; If that fails,, we will add a fallback cast to "text"
      :type/UUID (cond
                   (instance? UUID value) value
                   (= "" value)           nil ; support is-empty/non-empty checks
                   (string? value)        (try
                                            (UUID/fromString value)
                                            (catch IllegalArgumentException _
                                              (h2x/with-type-info value {:database-type "varchar"})))
                   :else                  value)
      (->honeysql driver value))))

(defn- literal-text-value?
  [[_ {:keys [base-type effective-type]} value :as clause]]
  (and (driver-api/is-clause? :value clause)
       (string? value)
       ;; If no type info is provided (nil opts), assume it's text since it's a string.
       ;; This handles cases like [:value nil "some string"] from expression definitions.
       (or (nil? base-type)
           (isa? (or effective-type base-type)
                 :type/Text))))

(defn expression-by-name
  "Get the expression clause named `expression-name` from `inner-query` (an MBQL 5 stage)."
  [inner-query expression-name]
  (m/find-first #(= expression-name (lib.util/expression-name %)) (:expressions inner-query)))

(defn apply-temporal-bucketing
  "Apply temporal bucketing for the `:temporal-unit` in the options of a `:field` clause; return a new HoneySQL form that
  buckets `honeysql-form` appropriately."
  [driver {:keys [temporal-unit]} honeysql-form]
  (date driver temporal-unit honeysql-form))

(defmethod ->honeysql [:sql :expression]
  [driver [_ opts expression-name :as _clause]]
  (let [source-table (get opts driver-api/qp.add.source-table)
        source-alias (get opts driver-api/qp.add.source-alias)
        expression-definition (expression-by-name *inner-query* expression-name)]
    (cond->>
     (->honeysql driver (cond (= source-table driver-api/qp.add.source)
                              (apply h2x/identifier :field source-query-alias source-alias)

                              (literal-text-value? expression-definition)
                              [::expression-literal-text-value {} expression-definition]

                              ;; Handle raw string literals (not wrapped in :value) - needed for
                              ;; expression definitions that are just string literals, e.g. from
                              ;; custom columns like `"fixed literal string"`. Without this,
                              ;; the string becomes a parameter placeholder without type info,
                              ;; which some databases (like H2) can't handle.
                              (string? expression-definition)
                              [::expression-literal-text-value {} [:value {:base-type :type/Text} expression-definition]]

                              :else
                              expression-definition))
      (:temporal-unit opts) (apply-temporal-bucketing driver opts))))

(defmethod ->honeysql [:sql :now]
  [driver _clause]
  (current-datetime-honeysql-form driver))

(defn semantic-type->unix-timestamp-unit
  "Translates coercion types like `:Coercion/UNIXSeconds->DateTime` to the corresponding unit of time to use in
  [[unix-timestamp->honeysql]].  Throws an AssertionError if the argument does not descend from `:UNIXTime->Temporal`
  and an exception if the type does not have an associated unit."
  [coercion-type]
  (when-not (isa? coercion-type :Coercion/UNIXTime->Temporal)
    (throw (ex-info "Semantic type must be a UNIXTimestamp"
                    {:type          driver-api/qp.error-type.invalid-query
                     :coercion-type coercion-type})))
  (or (get {:Coercion/UNIXNanoSeconds->DateTime  :nanoseconds
            :Coercion/UNIXMicroSeconds->DateTime :microseconds
            :Coercion/UNIXMilliSeconds->DateTime :milliseconds
            :Coercion/UNIXSeconds->DateTime      :seconds}
           coercion-type)
      (throw (Exception. (tru "No magnitude known for {0}" coercion-type)))))

(defn cast-field-if-needed
  "Wrap a `field-identifier` in appropriate HoneySQL expressions if it refers to a UNIX timestamp Field."
  [driver {:keys [base-type coercion-strategy], :as field} honeysql-form]
  (if (some #(str/includes? (name %) "_") (keys field))
    (do
      (sql.qp.deprecated/log-deprecation-warning
       driver
       "metabase.driver.sql.query-processor/cast-field-id-needed with a legacy (snake_cased) :model/Field"
       "0.48.0")
      (recur driver (perf/update-keys field u/->kebab-case-en) honeysql-form))
    (u/prog1 (cond
               (and (isa? base-type :type/Number) (isa? coercion-strategy :Coercion/UNIXTime->Temporal))
               (unix-timestamp->honeysql driver
                                         (semantic-type->unix-timestamp-unit coercion-strategy)
                                         honeysql-form)

               (and (= base-type :type/Text) (isa? coercion-strategy :Coercion/String->Temporal))
               (cast-temporal-string driver coercion-strategy honeysql-form)

               (and (isa? base-type :type/*) (isa? coercion-strategy :Coercion/Bytes->Temporal))
               (cast-temporal-byte driver coercion-strategy honeysql-form)

               (and (isa? base-type :type/DateTime) (isa? coercion-strategy :Coercion/DateTime->Date))
               (->date driver honeysql-form)

               (and (= base-type :type/Text) (isa? coercion-strategy :Coercion/String->Float))
               (->float driver honeysql-form)

               (and (= base-type :type/Text) (isa? coercion-strategy :Coercion/String->Integer))
               (->integer driver honeysql-form)

               (and (= base-type :type/Float) (isa? coercion-strategy :Coercion/Float->Integer))
               (->integer driver honeysql-form)

               :else honeysql-form)
      (when-not (= <> honeysql-form)
        (log/trace "Applied casting")))))

(defmethod ->honeysql [:sql :datetime]
  [driver [_ {:keys [mode]} value]]
  (let [honeysql-form (->honeysql driver value)
        coercion-strategy (case (or mode :iso)
                            ;; String
                            :iso              :Coercion/ISO8601->DateTime
                            :simple           :Coercion/YYYYMMDDHHMMSSString->Temporal
                            ;; Binary
                            :iso-bytes         :Coercion/ISO8601Bytes->Temporal
                            :simple-bytes      :Coercion/YYYYMMDDHHMMSSBytes->Temporal
                            ;; Number
                            :unix-milliseconds :Coercion/UNIXMilliSeconds->DateTime
                            :unix-seconds      :Coercion/UNIXSeconds->DateTime
                            :unix-microseconds :Coercion/UNIXMicroSeconds->DateTime
                            :unix-nanoseconds  :Coercion/UNIXNanoSeconds->DateTime)]
    (cond
      (isa? coercion-strategy :Coercion/UNIXTime->Temporal)
      (unix-timestamp->honeysql driver
                                (semantic-type->unix-timestamp-unit coercion-strategy)
                                honeysql-form)

      (isa? coercion-strategy :Coercion/String->Temporal)
      (cast-temporal-string driver coercion-strategy honeysql-form)

      (isa? coercion-strategy :Coercion/Bytes->Temporal)
      (cast-temporal-byte driver coercion-strategy honeysql-form)

      :else
      (throw (ex-info "Don't know how to convert the value to datetime."
                      {:value value
                       :honeysql honeysql-form
                       :mode mode
                       :coercion-strategy coercion-strategy})))))

;;; it's a little weird that we're calling [[->honeysql]] on an identifier, which is a Honey SQL form and not an MBQL
;;; form. See [[throw-double-compilation-error]] for more info.
(defmethod ->honeysql [:sql ::h2x/identifier]
  [_driver identifier]
  identifier)

(defn apply-binning
  "Apply `:binning` options from a `:field` clause; return a new HoneySQL form that bins `honeysql-form`
  appropriately."
  [{{:keys [bin-width min-value _max-value]} :binning} honeysql-form]
  ;;
  ;; Equation is | (value - min) |
  ;;             | ------------- | * bin-width + min-value
  ;;             |_  bin-width  _|
  ;;
  (cond-> honeysql-form
    (not (zero? min-value)) (h2x/- min-value)
    true                    (h2x// bin-width)
    true                    h2x/floor
    true                    (h2x/* bin-width)
    (not (zero? min-value)) (h2x/+ min-value)))

(mu/defn- field-source-table-aliases :- [:maybe [:sequential driver-api/schema.common.non-blank-string]]
  "Get sequence of alias that should be used to qualify a `:field` clause when compiling (e.g. left-hand side of an
  `AS`).

    (field-source-table-aliases [:field 1 nil]) ; -> [\"public\" \"venues\"]"
  [[_ opts id-or-name] :- :mbql.clause/field]
  (let [source-table (or (get opts driver-api/qp.add.source-table)
                         (when (integer? id-or-name)
                           (:table-id (driver-api/field (driver-api/metadata-provider) id-or-name))))]
    (cond
      (= source-table driver-api/qp.add.source) [source-query-alias]
      (= source-table driver-api/qp.add.none)   nil
      (integer? source-table)       (let [{schema :schema, table-name :name} (driver-api/table
                                                                              (driver-api/metadata-provider)
                                                                              source-table)]
                                      (not-empty (filterv some? [schema table-name])))
      source-table                  [source-table])))

(defn- field-source-alias
  "Get alias that should be use to refer to a `:field` clause when compiling (e.g. left-hand side of an `AS`).

    (field-source-alias [:field 1 nil]) ; -> \"price\""
  [[_field opts id-or-name]]
  (or (get opts driver-api/qp.add.source-alias)
      (when (string? id-or-name)
        id-or-name)
      (when (integer? id-or-name)
        (:name (driver-api/field (driver-api/metadata-provider) id-or-name)))))

(defn- field-nfc-path
  [[_field opts _id-or-name]]
  ;; ignore nfc paths for fields that don't come from a source table
  (when (pos-int? (get opts driver-api/qp.add.source-table))
    (get opts driver-api/qp.add.nfc-path)))

(defmethod ->honeysql [:sql ::nfc-path]
  [_driver [_ _opts _nfc-path]]
  nil)

(defn- parent-id->ancestor-names
  "Walk the parent chain for a field with `:parent-id` set and return the ancestor field names, \"oldest\" first.
  For example, if field `c` has parent `b`, returns `[\"b\"]`.
  If `c` has parent `b` which has parent `a`, returns `[\"a\" \"b\"]`."
  [parent-id]
  (loop [id   parent-id
         path ()]
    (if-not id
      (vec path)
      (let [parent (driver-api/field (driver-api/metadata-provider) id)]
        (recur (:parent-id parent) (cons (:name parent) path))))))

(defmethod ->honeysql [:sql :field]
  [driver [_ options id-or-name :as field-clause]]
  (try
    (let [source-table-aliases (field-source-table-aliases field-clause)
          source-nfc-path      (field-nfc-path field-clause)
          source-alias         (field-source-alias field-clause)
          ;; we can only get database type if we have a field-id
          ;; which means nested native queries will cause bugs like #42817
          ;; but this should all be fixed with field refs overhaul!
          ;; https://linear.app/metabase-inc/issue/ENG-8766/[epic]-field-refs-overhaul
          field-metadata         (when (integer? id-or-name)
                                   (driver-api/field (driver-api/metadata-provider) id-or-name))
          ;; For fields with parent-id (struct-type nested fields), include parent field names
          ;; in the identifier so e.g. `result.tag_name` is rendered instead of just `tag_name`.
          ;; A join or an earlier stage already selects the nested field as a column, so there the alias is enough.
          source-table           (driver-api/qp.add.source-table options)
          parent-names           (when-not (or (string? source-table)
                                               (= source-table driver-api/qp.add.source))
                                   (some-> (:parent-id field-metadata) parent-id->ancestor-names))
          allow-casting?         (and (or (:qp/native-sandbox-column.force-coercion-strategy options)
                                          (and field-metadata
                                               (or (pos-int? (driver-api/qp.add.source-table options))
                                                   (:qp/allow-coercion-for-columns-without-integer-qp.add.source-table
                                                    options))))
                                      (not (:qp/ignore-coercion options)))
          ;; preserve metadata attached to the original field clause, for example BigQuery temporal type information.
          identifier             (-> (apply h2x/identifier :field
                                            (concat source-table-aliases
                                                    (->honeysql driver [::nfc-path {} source-nfc-path])
                                                    parent-names
                                                    [source-alias]))
                                     (with-meta (meta field-clause)))
          identifier             (->honeysql driver identifier)
          ;; If no field-metadata is available, but a coercion strategy must be applied, synthesize enough
          ;; `field-metadata` to be able to cast it correctly.
          field-metadata         (or field-metadata
                                     (when allow-casting?
                                       (-> options
                                           (select-keys [:base-type :effective-type])
                                           (assoc :coercion-strategy
                                                  (:qp/native-sandbox-column.force-coercion-strategy options)))))
          casted-field            (cast-field-if-needed driver field-metadata identifier)
          database-type           (or (h2x/database-type casted-field)
                                      (:database-type field-metadata))
          ;; In principle, setting the type based on the effective (or base) type is OK
          ;; in all cases, but currently it's needed for correctness for temporal types
          ;; and always setting them would result in failed tests that assert that the type
          ;; info is missing.
          ;; Another way of fixing #71551 could be tracking the database type through cards
          ;; where the fields are converted to columns and lose the database type info.
          ;; This way should be much easier once the column lineage can be tracked using
          ;; column keys.
          effective-temporal-type (when-not database-type
                                    (let [et (or (:effective-type options) (:base-type options))]
                                      (when (isa? et :type/Temporal)
                                        et)))
          ;; only called if database-type or effective-temporal-type is set
          maybe-add-type-info     (fn [expr]
                                    (if (h2x/type-info->db-type (h2x/type-info expr))
                                      expr
                                      (if database-type
                                        (h2x/with-database-type-info expr database-type)
                                        (h2x/with-type-info expr {:effective-type effective-temporal-type}))))]
      (u/prog1
        (cond->> (if allow-casting? casted-field identifier)
          ;; only add type info if it wasn't added by [[cast-field-if-needed]]
          (or database-type effective-temporal-type) maybe-add-type-info
          (:temporal-unit options) (apply-temporal-bucketing driver options)
          (:binning options)       (apply-binning options))
        (log/trace "Compiled field clause")))
    (catch Throwable e
      (throw (ex-info (tru "Error compiling :field clause: {0}" (ex-message e))
                      {:clause field-clause}
                      e)))))

(defmethod ->honeysql [:sql :count]
  [driver [_ _opts field]]
  (if field
    [:count (->honeysql driver field)]
    :%count.*))

(defmethod ->honeysql [:sql :avg]    [driver [_ _opts field]] [:avg        (->honeysql driver field)])
(defmethod ->honeysql [:sql :median] [driver [_ _opts field]] [:median     (->honeysql driver field)])
(defmethod ->honeysql [:sql :stddev] [driver [_ _opts field]] [:stddev_pop (->honeysql driver field)])
(defmethod ->honeysql [:sql :var]    [driver [_ _opts field]] [:var_pop    (->honeysql driver field)])
(defmethod ->honeysql [:sql :sum]    [driver [_ _opts field]] [:sum        (->honeysql driver field)])
(defmethod ->honeysql [:sql :min]    [driver [_ _opts field]] [:min        (->honeysql driver field)])
(defmethod ->honeysql [:sql :max]    [driver [_ _opts field]] [:max        (->honeysql driver field)])

(defmethod ->honeysql [:sql :percentile]
  [driver [_ _opts field p]]
  (let [field (->honeysql driver field)
        p     (->honeysql driver p)]
    [::h2x/percentile-cont field p]))

(defmethod ->honeysql [:sql :distinct]
  [driver [_ _opts field]]
  (let [field (->honeysql driver field)]
    [::h2x/distinct-count field]))

(defmethod ->honeysql [:sql :floor] [driver [_ _opts mbql-expr]] [:floor (->honeysql driver mbql-expr)])
(defmethod ->honeysql [:sql :ceil]  [driver [_ _opts mbql-expr]] [:ceil  (->honeysql driver mbql-expr)])
(defmethod ->honeysql [:sql :round] [driver [_ _opts mbql-expr]] [:round (->honeysql driver mbql-expr)])
(defmethod ->honeysql [:sql :abs]   [driver [_ _opts mbql-expr]] [:abs (->honeysql driver mbql-expr)])
(defmethod ->honeysql [:sql :log]   [driver [_ _opts mbql-expr]] [:log (inline-num 10) (->honeysql driver mbql-expr)])
(defmethod ->honeysql [:sql :exp]   [driver [_ _opts mbql-expr]] [:exp (->honeysql driver mbql-expr)])
(defmethod ->honeysql [:sql :sqrt]  [driver [_ _opts mbql-expr]] [:sqrt (->honeysql driver mbql-expr)])

(defmethod ->honeysql [:sql :power]
  [driver [_power _opts mbql-expr power]]
  [:power
   (->honeysql driver mbql-expr)
   (->honeysql driver power)])

(defn- contains-clause?
  [clause-pred form]
  (boolean (and (vector? form)
                (or (clause-pred (first form))
                    (m/find-first (partial contains-clause? clause-pred) (rest form))))))

(defn- agg-by-id [aggs agg-uuid]
  (m/find-first #(= (lib.options/uuid %) agg-uuid) aggs))

(defn over-order-by->honeysql
  "Returns the HoneySQL for an order by clause in the over clause of a window function."
  [driver aggregations [direction _opts expr]]
  (if (lib.util/clause-of-type? expr :aggregation)
    (let [[_op _opts agg-uuid] expr
          aggregation (agg-by-id aggregations agg-uuid)]
      (when-not (contains-clause? #{:cum-count :cum-sum :offset} aggregation)
        [(->honeysql driver aggregation) direction]))
    [(->honeysql driver expr) direction]))

(defn- over-order-bys
  "Returns a vector containing the `aggregations` specified by `order-bys` compiled to
  honeysql expressions for `driver` suitable for ordering in the over clause of a window function."
  [driver aggregations order-bys]
  (let [aggregations (vec aggregations)]
    (into []
          (keep (fn [order-by]
                  (over-order-by->honeysql driver aggregations order-by)))
          order-bys)))

(defn- remapped-order-by?
  [[_dir _opts [_ opts _name]]]
  (driver-api/qp.util.transformations.nest-breakouts.externally-remapped-field
   opts))

(defn- remapped-breakout?
  [[_ opts _name]]
  (driver-api/qp.util.transformations.nest-breakouts.externally-remapped-field
   opts))

(defn- window-aggregation-over-expr-for-query-with-breakouts
  "Order by the first breakout, then partition by all the other ones. See #42003 and
  https://metaboat.slack.com/archives/C05MPF0TM3L/p1714084449574689 for more info."
  [driver inner-query]
  (let [breakouts            (into [] (remove remapped-breakout?) (:breakout inner-query))
        group-bys            (:group-by (apply-top-level-clause driver :breakout {} inner-query))
        finest-temp-breakout (driver-api/finest-temporal-breakout-index breakouts 1)
        partition-exprs      (when (> (count breakouts) 1)
                               (if finest-temp-breakout
                                 (m/remove-nth finest-temp-breakout group-bys)
                                 (butlast group-bys)))
        order-bys            (remove remapped-order-by? (:order-by inner-query))
        order-bys            (over-order-bys driver
                                             (:aggregation inner-query)
                                             order-bys)]
    (merge
     (when (seq partition-exprs)
       {:partition-by (mapv (fn [expr]
                              [expr])
                            partition-exprs)})
     (when (seq order-bys)
       {:order-by order-bys}))))

(defn- window-aggregation-over-expr-for-query-without-breakouts [driver inner-query]
  (when-let [order-bys (not-empty (:order-by (apply-top-level-clause driver :order-by {} inner-query)))]
    {:order-by (vec order-bys)}))

(defn window-aggregation-over-rows
  "Generate an OVER (...) window function expression for stuff like `:offset` (`lag` and `lead`)."
  ([driver expr]
   (window-aggregation-over-rows driver expr nil))

  ([driver expr additional-hsql]
   (let [f (cond
             (seq (:breakout *inner-query*))
             window-aggregation-over-expr-for-query-with-breakouts

             (seq (:order-by *inner-query*))
             window-aggregation-over-expr-for-query-without-breakouts)
         m (when f
             (-> (f driver *inner-query*)
                 (merge additional-hsql)))]
     (-> (if (seq m)
           [:over [expr m]]
           (do
             (log/debug "OVER contains no GROUP BYs or ORDER BYs, falling back to returning NULL")
             [:inline nil]))
         (h2x/with-database-type-info (h2x/database-type expr))))))

(defn- format-rows-unbounded-preceding [_clause _args]
  ["ROWS UNBOUNDED PRECEDING"])

(sql/register-clause!
 ::rows-unbounded-preceding
 #'format-rows-unbounded-preceding
 nil)

(defn- cumulative-aggregation-over-rows
  "Generate an OVER (...) expression for stuff like cumulative sum or cumulative count.

  For a single breakout the generated SQL will look something like:

    OVER (
      ORDER BY created_at
      ROWS UNBOUNDED PRECEDING
    )

  Note that [[nest-breakouts-in-queries-with-window-fn-aggregations]] ensures we will always see a plain column
  identifier here.

  With more than one breakout, we `PARTITION BY` all breakouts except the last, then `ORDER BY` the last breakout. See
  #2862 for more information as to why we do this. Example:

    OVER (
      PARTITION BY city_name
      ORDER BY created_at
      ROWS UNBOUNDED PRECEDING
    )"
  [driver expr]
  (window-aggregation-over-rows driver expr {::rows-unbounded-preceding []}))

;;;    cum-count()
;;;
;;; should compile to SQL like
;;;
;;;    sum(count()) OVER (ORDER BY ...)
;;;
;;; where the ORDER BY matches what's in the query (i.e., the breakouts), or
;;;
;;;    sum(count()) OVER (ORDER BY 1 ROWS UNBOUNDED PRECEDING)
;;;
;;; if the database supports ordering by SELECT expression position
(defmethod ->honeysql [:sql :cum-count]
  [driver [_cum-count _opts expr-or-nil]]
  ;; a cumulative count with no breakouts doesn't really mean anything, just compile it as a normal count.
  (if (empty? (:breakout *inner-query*))
    (->honeysql driver [:count {} expr-or-nil])
    (cumulative-aggregation-over-rows
     driver
     [:sum (if expr-or-nil
             [:count (->honeysql driver expr-or-nil)]
             [:count :*])])))

;;;    cum-sum(total)
;;;
;;; should compile to SQL like
;;;
;;;    sum(sum(total)) OVER (ORDER BY ...)
;;;
;;; where the ORDER BY matches what's in the query (i.e., the breakouts), or
;;;
;;;    sum(sum(total)) OVER (ORDER BY 1 ROWS UNBOUNDED PRECEDING)
;;;
;;; if the database supports ordering by SELECT expression position
(defmethod ->honeysql [:sql :cum-sum]
  [driver [_cum-sum _opts expr]]
  ;; a cumulative sum with no breakouts doesn't really mean anything, just compile it as a normal sum.
  (if (empty? (:breakout *inner-query*))
    (->honeysql driver [:sum {} expr])
    (cumulative-aggregation-over-rows
     driver
     [:sum [:sum (->honeysql driver expr)]])))

(defmethod ->honeysql [:sql :offset]
  [driver [_offset _opts expr n]]
  {:pre [(integer? n) ((some-fn pos-int? neg-int?) n)]} ; offset not allowed to be zero
  (window-aggregation-over-rows
   driver
   (let [[f n]     (if (pos? n)
                     [:lead n]
                     [:lag (- n)])
         expr-hsql (->honeysql driver expr)]
     (-> [f expr-hsql [:inline n]]
         (h2x/with-database-type-info (h2x/database-type expr-hsql))))))

(defmulti window-frame-interval-honeysql
  "Return a HoneySQL form for an interval literal used as a `:range` window-frame offset, e.g. the
   interval in `RANGE BETWEEN INTERVAL '7' day PRECEDING AND CURRENT ROW`. Default emits the
   SQL-standard `INTERVAL '<n>' <unit>` form."
  {:added "0.66.0", :arglists '([driver amount unit])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod window-frame-interval-honeysql :sql
  [_driver amount unit]
  (check-interval-unit unit)
  (when-not (number? amount)
    (throw (ex-info (tru "Interval amount must be a number, got: {0}" (pr-str amount))
                    {:type driver-api/qp.error-type.invalid-query
                     :amount amount})))
  [:raw (format "INTERVAL '%s' %s" amount (name unit))])

(defn- frame-boundary->honeysql
  "MBQL `[:preceding n]` -> HoneySQL `[<offset> :preceding]`. Numeric offsets are inlined; `:interval`
   clauses (for `:range` frames over temporal order keys) emit an engine-specific interval literal."
  [driver boundary]
  (if (vector? boundary)
    (let [[dir offset] boundary
          offset-hsql  (cond
                         (number? offset)
                         [:inline offset]

                         (driver-api/is-clause? :interval offset)
                         (let [[_tag _opts n unit] offset]
                           (window-frame-interval-honeysql driver n unit)))]
      [offset-hsql dir])
    boundary))

(def ^:private exclude->honeysql
  {:no-others   :exclude-no-others
   :current-row :exclude-current-row
   :group       :exclude-group
   :ties        :exclude-ties})

(defn- frame->honeysql
  [driver {frame-type :type :keys [start end exclude]}]
  (cond-> [frame-type :between
           (frame-boundary->honeysql driver start)
           (frame-boundary->honeysql driver end)]
    exclude (conj (exclude->honeysql exclude))))

(def ^:private window-only-honeysql-fn
  "HoneySQL function keyword for each window-only MBQL tag."
  {:row-number   :row_number
   :rank         :rank
   :dense-rank   :dense_rank
   :percent-rank :percent_rank
   :cume-dist    :cume_dist
   :ntile        :ntile
   :lag          :lag
   :lead         :lead
   :first-value  :first_value
   :last-value   :last_value
   :nth-value    :nth_value})

(defn- compile-window-only-call [driver [tag _opts & args]]
  (let [hsql-fn (window-only-honeysql-fn tag)]
    (case tag
      (:row-number :rank :dense-rank :percent-rank :cume-dist)
      [hsql-fn]

      :ntile
      [hsql-fn [:inline (first args)]]

      (:lag :lead)
      (let [[expr n default] args]
        (cond-> [hsql-fn (->honeysql driver expr)]
          n       (conj [:inline n])
          default (conj (->honeysql driver default))))

      (:first-value :last-value)
      [hsql-fn (->honeysql driver (first args))]

      :nth-value
      [hsql-fn (->honeysql driver (first args)) [:inline (second args)]])))

(defn- window-only-call? [[tag]]
  (contains? #{:row-number :rank :dense-rank :percent-rank :cume-dist
               :ntile :lag :lead :first-value :last-value :nth-value}
             tag))

(defn- compile-window-inner [driver inner]
  (if (window-only-call? inner)
    (compile-window-only-call driver inner)
    (->honeysql driver inner)))

(defn- window-spec->honeysql [driver {:keys [partition-by order-by frame]}]
  (cond-> {}
    (seq partition-by) (assoc :partition-by (mapv (fn [expr] [(->honeysql driver expr)]) partition-by))
    (seq order-by)     (assoc :order-by (mapv (fn [[expr dir]] [(->honeysql driver expr) dir]) order-by))
    frame              (assoc :frame (frame->honeysql driver frame))))

(defmethod ->honeysql [:sql :window]
  [driver [_window _opts inner spec]]
  (let [inner-hsql (compile-window-inner driver inner)
        over-map   (window-spec->honeysql driver spec)]
    (-> [:over [inner-hsql over-map]]
        (h2x/with-database-type-info (h2x/database-type inner-hsql)))))

(defn- interval? [expr]
  (driver-api/is-clause? :interval expr))

(defmethod ->honeysql [:sql :+]
  [driver [_ _opts & args]]
  (if (some interval? args)
    (if-let [[field intervals] (u/pick-first (complement interval?) args)]
      (reduce (fn [hsql-form [_ _opts amount unit]]
                (add-interval-honeysql-form driver hsql-form amount (check-interval-unit unit)))
              (->honeysql driver field)
              intervals)
      (throw (ex-info "Summing intervals is not supported" {:args args})))
    (into [:+]
          (map (partial ->honeysql driver))
          args)))

(defmethod ->honeysql [:sql :-]
  [driver [_ _opts & [first-arg & other-args :as args]]]
  (cond (interval? first-arg)
        (throw (ex-info (tru "Interval as first argrument to subtraction is not allowed.")
                        {:type driver-api/qp.error-type.invalid-query
                         :args args}))
        (and (some interval? other-args)
             (not (every? interval? other-args)))
        (throw (ex-info (tru "All but first argument to subtraction must be an interval.")
                        {:type driver-api/qp.error-type.invalid-query
                         :args args})))
  (if (interval? (first other-args))
    (reduce (fn [hsql-form [_ _opts amount unit]]
              ;; We are adding negative amount. Inspired by `->honeysql [:sql :datetime-subtract]`.
              (add-interval-honeysql-form driver hsql-form (- amount) (check-interval-unit unit)))
            (->honeysql driver first-arg)
            other-args)
    (into [:-]
          (map (partial ->honeysql driver))
          args)))

(defmethod ->honeysql [:sql :*]
  [driver [_ _opts & args]]
  (into [:*]
        (map (partial ->honeysql driver))
        args))

;; for division we want to go ahead and convert any integer args to floats, because something like field / 2 will do
;; integer division and give us something like 1.0 where we would rather see something like 1.5
;;
;; also, we want to gracefully handle situations where the column is ZERO and just swap it out with NULL instead, so
;; we don't get divide by zero errors. SQL DBs always return NULL when dividing by NULL (AFAIK)

(defn- safe-denominator
  "Convert zeros to null to avoid dividing by zero."
  [denominator]
  (let [inline (untyped-inline-value denominator)]
    (cond
      (nil? denominator)
      nil

      (nil? inline)
      [:nullif denominator [:inline 0.0]]

      (and (number? inline)
           (zero? inline))
      nil

      :else ;; inline value
      denominator)))

(defmethod ->honeysql [:sql :/]
  [driver [_ _opts & mbql-exprs]]
  (let [[numerator & denominators] (for [mbql-expr mbql-exprs]
                                     (coerce-float driver (->honeysql driver mbql-expr)))]
    (into [:/ numerator]
          (map safe-denominator)
          denominators)))

(defmethod ->honeysql [:sql :integer]
  [driver [_ _opts value]]
  (coerce-integer driver (->honeysql driver value)))

(defmethod ->honeysql [:sql :float]
  [driver [_ _opts value]]
  (coerce-float driver (->honeysql driver value)))

(defmethod ->honeysql [:sql :sum-where]
  [driver [_ _opts arg pred]]
  (->honeysql driver [:sum {} [:case {} [[pred arg]] {:default 0.0}]]))

(defmethod ->honeysql [:sql :count-where]
  [driver [_ _opts pred]]
  (->honeysql driver [:sum-where {} 1 pred]))

(defmethod ->honeysql [:sql :share]
  [driver [_ _opts pred]]
  [:/ (->honeysql driver [:count-where {} pred]) :%count.*])

(defmethod ->honeysql [:sql :distinct-where]
  [driver [_ _opts arg pred]]
  [::h2x/distinct-count
   (->honeysql driver [:case {} [[pred arg]]])])

(defmethod ->honeysql [:sql :trim]
  [driver [_ _opts arg]]
  [:trim (->honeysql driver arg)])

(defmethod ->honeysql [:sql :ltrim]
  [driver [_ _opts arg]]
  [:ltrim (->honeysql driver arg)])

(defmethod ->honeysql [:sql :rtrim]
  [driver [_ _opts arg]]
  [:rtrim (->honeysql driver arg)])

(defmethod ->honeysql [:sql :upper]
  [driver [_ _opts arg]]
  [:upper (->honeysql driver arg)])

(defmethod ->honeysql [:sql :lower]
  [driver [_ _opts arg]]
  [:lower (->honeysql driver arg)])

(defmethod ->honeysql [:sql :coalesce]
  [driver [_ _opts & args]]
  (into [:coalesce] (map (partial ->honeysql driver)) args))

(defmethod ->honeysql [:sql :replace]
  [driver [_ _opts arg pattern replacement]]
  [:replace (->honeysql driver arg) (->honeysql driver pattern) (->honeysql driver replacement)])

(defmethod ->honeysql [:sql :concat]
  [driver [_ _opts & args]]
  (into [:concat] (map (partial ->honeysql driver)) args))

(defmethod ->honeysql [:sql :substring]
  [driver [_ _opts arg start length]]
  (if length
    [:substring (->honeysql driver arg) (->honeysql driver start) (->honeysql driver length)]
    [:substring (->honeysql driver arg) (->honeysql driver start)]))

(defmethod ->honeysql [:sql :length]
  [driver [_ _opts arg]]
  [:length (->honeysql driver arg)])

(defmethod ->honeysql [:sql :case]
  [driver [_ _opts cases opts-or-default]]
  (let [options (if (map? opts-or-default) opts-or-default {:default opts-or-default})]
    (into [:case]
          (comp cat
                (map (partial ->honeysql driver)))
          (concat cases
                  (when (some? (:default options))
                    [[:else (:default options)]])))))

;; actual handling of the name is done in the top-level clause handler for aggregations
(defmethod ->honeysql [:sql :aggregation-options]
  [driver [_ _opts ag]]
  (->honeysql driver ag))

;;  aggregation REFERENCE e.g. the ["aggregation" 0] fields we allow in order-by
(defmethod ->honeysql [:sql :aggregation]
  [driver [_ _opts _agg-uuid :as clause]]
  (driver-api/match-one clause
    [:aggregation {driver-api/qp.add.desired-alias desired-alias} _agg-uuid]
    (->honeysql driver (h2x/identifier :field-alias desired-alias))

    [:aggregation {driver-api/qp.add.source-alias source-alias} _agg-uuid]
    (->honeysql driver (h2x/identifier :field-alias source-alias))

    [:aggregation {:lib/source-name source-name} _agg-uuid]
    (->honeysql driver (h2x/identifier :field-alias source-name))

    [:aggregation _opts agg-uuid]
    (let [agg (agg-by-id (:aggregation *inner-query*) agg-uuid)]
      (&recur agg))

    ;; For some arcane reason we name the results of a distinct aggregation "count", everything else is named the
    ;; same as the aggregation
    [:distinct & _]
    (->honeysql driver (h2x/identifier :field-alias :count))

    [#{:+ :- :* :/} & _]
    (->honeysql driver &match)

    [:offset {:lib/source-name source-name} _expr _n]
    (->honeysql driver (h2x/identifier :field-alias source-name))

    ;; for everything else just use the name of the aggregation as an identifier, e.g. `:sum`
    ;;
    ;; TODO -- I don't think we will ever actually get to this anymore because everything should have been given a name
    ;; by [[metabase.query-processor.middleware.pre-alias-aggregations]]
    [ag-type & _]
    (->honeysql driver (h2x/identifier :field-alias ag-type))))

(mu/defmethod ->honeysql [:sql :absolute-datetime] :- some?
  [driver [_ _opts timestamp unit]]
  (date driver unit (->honeysql driver timestamp)))

(mu/defmethod ->honeysql [:sql :time] :- some?
  [driver [_ _opts value unit]]
  (date driver unit (->honeysql driver value)))

(defmethod ->honeysql [:sql :date]
  [driver [_ _opts value]]
  (->date driver (->honeysql driver value)))

(defmethod ->honeysql [:sql :text]
  [driver [_ _opts value]]
  (->honeysql driver [::cast-to-text {} value]))

(defmethod ->honeysql [:sql :today]
  [driver [_]]
  (->honeysql driver [:date {} [:now {}]]))

(mu/defmethod ->honeysql [:sql :relative-datetime] :- some?
  [driver [_ _opts amount unit]]
  (date driver unit (if (zero? amount)
                      (current-datetime-honeysql-form driver)
                      (add-interval-honeysql-form driver (current-datetime-honeysql-form driver) amount unit))))

(defmethod ->honeysql [:sql :temporal-extract]
  [driver [_ _opts mbql-expr unit]]
  (date driver unit (->honeysql driver mbql-expr)))

(defmethod ->honeysql [:sql :datetime-add]
  [driver [_ _opts arg amount unit]]
  (let [amount (if (number? amount)
                 amount
                 (->honeysql driver amount))]
    (add-interval-honeysql-form driver (->honeysql driver arg) amount (check-interval-unit unit))))

(defmethod ->honeysql [:sql :datetime-subtract]
  [driver [_ _opts arg amount unit]]
  (let [amount (if (number? amount)
                 (- amount)
                 [:- (->honeysql driver amount)])]
    (add-interval-honeysql-form driver (->honeysql driver arg) amount (check-interval-unit unit))))

(defn datetime-diff-check-args
  "This util function is used by SQL implementations of ->honeysql for the `:datetime-diff` clause.
   It raises an exception if the database-type of the arguments `x` and `y` do not match the given predicate.
   Note this doesn't raise an error if the database-type is nil, which can be the case for some drivers."
  [x y pred]
  (doseq [arg [x y]
          :let [db-type (h2x/database-type arg)]
          :when (and db-type (not (pred db-type)))]
    (throw (ex-info (tru "datetimeDiff only allows datetime, timestamp, or date types. Found {0}"
                         (pr-str db-type))
                    {:found db-type
                     :type  driver-api/qp.error-type.invalid-query}))))

(defmethod ->honeysql [:sql :datetime-diff]
  [driver [_ _opts x y unit]]
  (let [x (->honeysql driver x)
        y (->honeysql driver y)]
    (datetime-diff-check-args x y (partial re-find #"(?i)^(timestamp|date)"))
    (datetime-diff driver unit x y)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            Field Aliases (AS Forms)                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

;; TODO -- this name is a bit of a misnomer since it also handles `:aggregation` and `:expression` clauses.
(mu/defn field-clause->alias :- some?
  "Generate HoneySQL for an appropriate alias (e.g., for use with SQL `AS`) for a `:field`, `:expression`, or
  `:aggregation` clause of any type, or `nil` if the Field should not be aliased. By default uses the
  `::add/desired-alias` key in the clause options.

  Optional third parameter `unique-name-fn` is no longer used as of 0.42.0."
  ([driver                                                :- :keyword
    [clause-type opts id-or-name] :- vector?]
   (let [desired-alias (or (get opts driver-api/qp.add.desired-alias)
                           ;; fallback behavior for anyone using SQL QP functions directly without including the stuff
                           ;; from [[metabase.query-processor.util.add-alias-info]]. We should probably disallow this
                           ;; going forward because it is liable to break
                           (when (string? id-or-name)
                             id-or-name)
                           (when (and (= clause-type :field)
                                      (integer? id-or-name))
                             (:name (driver-api/field (driver-api/metadata-provider) id-or-name))))]
     (->honeysql driver (h2x/identifier :field-alias desired-alias))))

  ([driver         :- :keyword
    field-clause    :- vector?
    _unique-name-fn :- [:maybe ifn?]]
   (sql.qp.deprecated/log-deprecation-warning
    driver
    "metabase.driver.sql.query-processor/field-clause->alias with 3 args"
    "0.48.0")
   (field-clause->alias driver field-clause)))

(defn as
  "Generate HoneySQL for an `AS` form (e.g. `<form> AS <field>`) using the name information of a `clause`. The
  HoneySQL representation of on `AS` clause is a tuple like `[<form> <alias>]`.

  In some cases where the alias would be redundant, such as plain field literals, this returns the form as-is for
  Honey SQL 1. It's wrapped in a vector for Honey SQL 2 to eliminate ambiguity if the clause compiles to a Honey SQL
  vector. This is not allowed in Honey SQL 1 -- `[expr alias]` always has to have an alias.

  Honey SQL 2 seems to actually need an additional vector around the `alias` form, otherwise it doesn't work
  correctly. See https://clojurians.slack.com/archives/C1Q164V29/p1675301408026759

    ;; Honey SQL 1
    (as [:field \"x\" {:base-type :type/Text}])
    ;; -> (Identifier ...)
    ;; -> SELECT \"x\"

    ;; Honey SQL 2
    (as [:field \"x\" {:base-type :type/Text}])
    ;; -> [[::h2x/identifier ...]]
    ;; -> SELECT \"x\"

    ;; Honey SQL 1
    (as [:field \"x\" {:base-type :type/Text, :temporal-unit :month}])
    ;; -> [(Identifier ...) (Identifier ...)]
    ;; -> SELECT date_extract(\"x\", 'month') AS \"x\"

    ;; Honey SQL 2
    (as [:field \"x\" {:base-type :type/Text, :temporal-unit :month}])
    ;; -> [[::h2x/identifier ...] [[::h2x/identifier ...]]]
    ;; -> SELECT date_extract(\"x\", 'month') AS \"x\"

    `clause` will be wrapped in a ::cast if ::add-cast is found in the `clause` options

    ;; Honey SQL 2
    (as [:expression \"x\" {:base-type :type/Boolean, ::add-cast :bit}])
    ;; -> [[::h2x/typed [:cast ... [:raw \"bit\"]] {:database-type \"bit\"}] [[::h2x/identifier ...]]]
    ;; -> SELECT CAST(1 AS bit) AS \"x\"

    `clause` will be wrapped in a ::case if ::wrap-in-case is found in the `clause` options

    ;; Honey SQL 2
    (as [:expression \"x\" {:base-type :type/Boolean, ::wrap-in-case true}])
    ;; -> [:case [:> ... ...] [:inline 1] :else [:inline 0]]
    ;; -> SELECT CASE WHEN ... > ... THEN 1 ELSE 0 END AS \"x\""
  [driver clause & _unique-name-fn]
  (let [{cast-type ::add-cast
         wrap-in-case? ::wrap-in-case} (lib/options clause)
        maybe-cast    #(cond-> %
                         wrap-in-case? (as-> <> [::wrap-in-case {} <>])
                         cast-type     (as-> <> [::cast {} <> cast-type]))
        honeysql-form (->honeysql driver (maybe-cast clause))
        field-alias   (field-clause->alias driver clause)]
    (if field-alias
      [honeysql-form [field-alias]]
      [honeysql-form])))

;; Certain SQL drivers require that we refer to Fields using the alias we give in the `SELECT` clause in
;; `ORDER BY` and `GROUP BY` rather than repeating definitions.
;; BigQuery does this generally, other DB's require this in JSON columns.
;;
;; See #17536 and #18742

(defn- force-using-column-alias-opts
  [opts is-breakout]
  (cond-> (assoc opts
                 driver-api/qp.add.source-alias        (get opts driver-api/qp.add.desired-alias)
                 driver-api/qp.add.source-table        driver-api/qp.add.none
                 ;; this key will tell the SQL QP not to apply casting here either.
                 :qp/ignore-coercion       true
                 ;; used to indicate that this is a forced alias
                 ::forced-alias            true)
    ;; don't want to do temporal bucketing or binning inside the order by only.
    ;; That happens inside the `SELECT`
    ;; (#22831) however, we do want it in breakout
    (not is-breakout) (dissoc :temporal-unit :binning)))

(defn rewrite-fields-to-force-using-column-aliases
  "Rewrite `:field` clauses to force them to use the column alias regardless of where they appear."
  ([form]
   (rewrite-fields-to-force-using-column-aliases form {:is-breakout false}))
  ([form {is-breakout :is-breakout}]
   (match/replace form
     [:field opts id-or-name]
     [:field (force-using-column-alias-opts opts is-breakout) id-or-name])))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                Clause Handlers                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

;;; -------------------------------------------------- aggregation ---------------------------------------------------

(defn- aggregation-name
  [_inner-query ag-clause]
  (or (::add/desired-alias (lib/options ag-clause))
      (:name (lib/options ag-clause))
      ;; TODO (Cam 2026-08-11) this won't work because [[lib/column-name]] takes a top-level query, not
      ;; an "inner-query" (stage), so I'm commenting it out for now. Fortunately things must still be working even
      ;; without this fallback.
      ;;
      ;; Once we update this code to take query + stage-number we should use [[driver-api/mbql-5-aggregation-name]]
      ;; directly since it has basically the same logic
      #_(lib/column-name inner-query ag-clause)))

(defmethod apply-top-level-clause [:sql :aggregation]
  [driver _top-level-clause honeysql-form {aggregations :aggregation, :as inner-query}]
  (let [honeysql-ags (vec (for [ag   aggregations
                                :let [ag-expr  (->honeysql driver ag)
                                      ag-name  (aggregation-name inner-query ag)
                                      ag-alias (->honeysql driver (h2x/identifier
                                                                   :field-alias
                                                                   (driver/escape-alias driver ag-name)))]]
                            [ag-expr [ag-alias]]))]
    (reduce (if (:select-top honeysql-form)
              sql.helpers/select-top
              sql.helpers/select)
            honeysql-form
            honeysql-ags)))

;;; ----------------------------------------------- breakout & fields ------------------------------------------------

(defmethod apply-top-level-clause [:sql :breakout]
  [driver _ honeysql-form {breakout-fields :breakout, fields-fields :fields :as _query}]
  (let [select (if (:select-top honeysql-form)
                 sql.helpers/select-top
                 sql.helpers/select)]
    (as-> honeysql-form new-hsql
      (apply select new-hsql (->> breakout-fields
                                  (remove (set fields-fields))
                                  (mapv (fn [field-clause]
                                          (as driver field-clause)))))
      (apply sql.helpers/group-by new-hsql (mapv (partial ->honeysql driver) breakout-fields)))))

(defmethod apply-top-level-clause [:sql :fields]
  [driver _ honeysql-form {fields :fields}]
  (apply (if (:select-top honeysql-form)
           sql.helpers/select-top
           sql.helpers/select)
         honeysql-form
         (for [field-clause fields]
           (as driver field-clause))))

;;; ----------------------------------------------------- filter -----------------------------------------------------

(defn- like-clause
  "Generate honeysql like clause used in `:starts-with`, `:contains` or `:ends-with.
  If matching case insensitively, `pattern` is lowercased earlier in [[generate-pattern]]."
  [field pattern {:keys [case-sensitive] :or {case-sensitive true} :as _options}]
  ;; TODO - don't we need to escape underscores and percent signs in the pattern, since they have special meanings in
  ;; LIKE clauses? That's what we're doing with Druid... (Cam)
  ;;
  ;; TODO - Postgres supports `ILIKE`. Does that make a big enough difference performance-wise that we should do a
  ;; custom implementation? (Cam)
  [:like
   (if case-sensitive
     field
     [:lower field])
   pattern])

(defmulti escape-like-pattern
  "Handle escaping a literal string into a `LIKE` clause pattern which will match literally.

  In particular, any `%` or `_` (the standard metacharacters) should be escaped. In some engines, that's done by a
  preceding backslash `\\_`; in others by wrapping it in a character class `[%]`.

  The default implementation for `:sql` uses backslashes, which appears to be the most common approach. Most SQL-based
  drivers should not need to implement this."
  {:added "0.59.0" :arglists '([driver like-pattern])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod escape-like-pattern :sql [_driver like-pattern]
  (-> like-pattern
      (str/replace "\\" "\\\\")
      (str/replace "_" "\\_")
      (str/replace "%" "\\%")))

(defmulti transform-literal-like-pattern-honeysql
  "When the RHS of a `LIKE` clause is a literal pattern, some drivers require extra HoneySQL clauses, such as
  `:escape`, added to the expression.

  This driver multimethod allows SQL drivers to adjust these clauses for any MBQL expression that uses `LIKE` under
  the hood (eg. `:starts-with`, `:contains`, `:ends-with`), with a single, simpler override.

  The default is to add `ESCAPE '\\'`, adopting a common default. This is compatible with the default
  [[escape-like-pattern]]. Drivers which have an `ESCAPE` character built in can skip editing this clause by inheriting
  from the `:metabase.driver.sql.query-processor.like-escape-char-built-in/like-escape-char-built-in` abstract driver."
  {:added "0.59.0" :arglists '([driver like-rhs-honeysql])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod transform-literal-like-pattern-honeysql :sql
  [_driver like-rhs-honeysql]
  [:escape like-rhs-honeysql [:inline "\\"]])

(mu/defn- generate-pattern
  "Generate pattern to match against in like clause. Lowercasing for case insensitive matching also happens here."
  [driver :- :keyword
   pre    :- [:maybe :string]
   ;; a `:value` clause is valid whatever its type: [[metabase.query-processor.middleware.wrap-value-literals]] gives
   ;; a wrapped literal the type of the column it is compared to, which is not always a string type
   [type _ :as arg] :- [:or
                        [:ref :metabase.lib.schema.expression/string]
                        [:ref :mbql.clause/value]]
   post   :- [:maybe :string]
   {:keys [case-sensitive] :or {case-sensitive true} :as _options}
   :- [:merge :metabase.lib.schema.common/options :metabase.lib.schema.filter/string-filter-options]]
  (if (= :value type)
    (->> (update arg 2 #(cond-> (str pre (escape-like-pattern driver %) post)
                          (not case-sensitive) u/lower-case-en))
         (->honeysql driver)
         (transform-literal-like-pattern-honeysql driver))
    (let [expr (->honeysql driver (into [:concat {}] (remove nil?) [pre arg post]))]
      (if case-sensitive
        expr
        [:lower expr]))))

(defn- uuid-field?
  [x]
  (and (driver-api/is-clause? :field x)
       (let [[_ opts field-id] x]
         (isa? (or (:effective-type opts)
                   (when (pos-int? field-id)
                     (let [{:keys [base-type effective-type]}
                           (driver-api/field (driver-api/metadata-provider) field-id)]
                       (or effective-type base-type)))
                   (:base-type opts))
               :type/UUID))))

(mr/def ::compilable-expression
  "An argument [[->honeysql]] compiles in a filter: an MBQL 5 expression, a UUID, or a driver's own clause (tagged with a
  namespaced keyword, e.g. `:metabase.driver.sqlserver/cast`) wrapping one."
  [:or
   :metabase.lib.schema.expression/expression
   uuid?
   [:tuple [:= ::compiled] [:maybe [:or :keyword :string number? :boolean sequential? inst? [:fn #(instance? java.time.temporal.Temporal %)]]]]
   [:and
    vector?
    [:cat
     qualified-keyword?
     [:? [:or [:= {} {}] :metabase.lib.schema.common/options]]
     [:* [:schema [:or :string [:ref ::compilable-expression]]]]]]])

(mu/defn- maybe-cast-uuid-for-equality
  "For := and :!=. Comparing UUID fields against non-uuid values requires casting."
  [driver :- :keyword
   field  :- ::compilable-expression
   arg    :- ::compilable-expression]
  (if (and (uuid-field? field)
           ;; If the arg is a uuid we are happy especially for joins (#46558)
           (not (uuid-field? arg))
           ;; If we could not convert the arg to a UUID then we have to cast the Field.
           ;; This will not hit indexes, but then we're passing an arg that can only be compared textually.
           (not (uuid? (->honeysql driver arg)))
           ;; Check for inlined values
           (not (= (:database-type (h2x/type-info (->honeysql driver arg))) "uuid")))
    [::cast-to-text {} field]
    field))

(mu/defn maybe-cast-uuid-for-text-compare
  "For :contains, :starts-with, and :ends-with.
   Comparing UUID fields against with these operations requires casting as the right side will have `%` for `LIKE` operations."
  [_driver :- :keyword
   field   :- ::compilable-expression]
  (if (uuid-field? field)
    [::cast-to-text {} field]
    field))

(defmethod ->honeysql [:sql ::cast]
  [driver [_ _opts expr database-type]]
  (h2x/maybe-cast database-type (->honeysql driver expr)))

(defmethod ->honeysql [:sql ::cast-to-text]
  [driver [_ _opts expr]]
  ;; Oracle does not support text type,
  ;; sqlserver limits varchar to 30 in casts,
  ;; athena cannot cast uuid to bounded varchars
  (->honeysql driver [::cast {} expr "text"]))

(defmethod ->honeysql [:sql ::expression-literal-text-value]
  [driver [_ _opts value]]
  ;; When compiling with driver/*compile-with-inline-parameters* bound to false, a literal string expression will
  ;; usually get replaced with a parameter placeholder like ?. For some databases, this causes a problem as the
  ;; database engine cannot determine the type of the value in an expression like `SELECT ? AS "FOO"`. Drivers that
  ;; need special handling for literal string expressions can provide an implementation for this method, e.g. to add
  ;; an explicit CAST to the appropriate text type for the given driver. See the H2 driver for an example. We
  ;; only need to do this for string literals, since numbers and booleans get inlined directly.
  ;;
  ;; Most databases don't require special handling, so just compile the unwrapped value.
  (->honeysql driver value))

(defmethod ->honeysql [:sql :starts-with]
  [driver [_ options field arg]]
  (like-clause (->honeysql driver (maybe-cast-uuid-for-text-compare driver field))
               (generate-pattern driver nil arg "%" options) options))

(defmethod ->honeysql [:sql :contains]
  [driver [_ options field arg]]
  (like-clause (->honeysql driver (maybe-cast-uuid-for-text-compare driver field))
               (generate-pattern driver "%" arg "%" options) options))

(defmethod ->honeysql [:sql :ends-with]
  [driver [_ options field arg]]
  (like-clause (->honeysql driver (maybe-cast-uuid-for-text-compare driver field))
               (generate-pattern driver "%" arg nil options) options))

(defn- parent-honeysql-col-base-type-map
  [field]
  (when (and (vector? field)
             (= 3 (count field))
             (= :field (first field))
             (map? (field 2)))
    (select-keys (field 2) [:base-type])))

(defn- parent-honeysql-col-effective-type-map
  [field]
  (when-let [field-id (and (vector? field)
                           (= 3 (count field))
                           (= :field (first field))
                           (integer? (second field))
                           (second field))]
    (select-keys (driver-api/field (driver-api/metadata-provider) field-id)
                 [:effective-type])))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *parent-honeysql-col-type-info*
  "To be bound in `->honeysql <driver> <op>` where op is on of {:>, :>=, :<, :<=, :=, :between}`. It carries the
  compiled LHS's full HoneySQL type-info (see [[metabase.util.honey-sql-2/type-info]]) merged with `:base-type` and
  `:effective-type` from the MBQL field clause. Driver-specific keys (e.g. Postgres's `::target-timezone` on a
  `convertTimezone` output) round-trip through this map."
  nil)

(defn- parent-honeysql-col-type-info
  [field field-honeysql]
  (merge (h2x/type-info field-honeysql)
         (parent-honeysql-col-effective-type-map field)
         (parent-honeysql-col-base-type-map field)))

(defmethod ->honeysql [:sql :between]
  [driver [_ _opts field min-val max-val]]
  (let [field-honeysql (->honeysql driver field)]
    (binding [*parent-honeysql-col-type-info* (parent-honeysql-col-type-info field field-honeysql)]
      [:between field-honeysql (->honeysql driver min-val) (->honeysql driver max-val)])))

(doseq [operator [:> :>= :< :<=]]
  (defmethod ->honeysql [:sql operator] ; [:> :>= :< :<=] -- For grep.
    [driver [_ _opts field value]]
    (let [field-honeysql (->honeysql driver field)]
      (binding [*parent-honeysql-col-type-info* (parent-honeysql-col-type-info field field-honeysql)]
        [operator field-honeysql (->honeysql driver value)]))))

(defmethod ->honeysql [:sql :=]
  [driver [_ _opts field value]]
  (assert (some? field))
  (let [field-honeysql (->honeysql driver (maybe-cast-uuid-for-equality driver field value))]
    (binding [*parent-honeysql-col-type-info* (parent-honeysql-col-type-info field field-honeysql)]
      [:= field-honeysql (->honeysql driver value)])))

(defn- correct-null-behaviour
  [driver [op & args :as _clause]]
  ;; We must not transform the head again else we'll have an infinite loop
  ;; (and we can't do it at the call-site as then it will be harder to fish out field references)
  (let [honeysql-clause (into [op] (map (partial ->honeysql driver)) args)]
    (if-let [field-arg (match/match-one args
                         [#{:field :expression} & _] &match)]
      [:or
       honeysql-clause
       [:= (->honeysql driver field-arg) nil]]
      honeysql-clause)))

(defn- unwrap-value-literal
  "Extract value literal from `:value` form or returns form as is if not a `:value` form."
  [maybe-value-form]
  (driver-api/match-one maybe-value-form
    [:value _opts x & _] x
    _              maybe-value-form))

(defmethod ->honeysql [:sql :!=]
  [driver [_ _opts field value]]
  (if (nil? (unwrap-value-literal value))
    [:not= (->honeysql driver (maybe-cast-uuid-for-equality driver field value)) (->honeysql driver value)]
    (correct-null-behaviour driver [:not= (maybe-cast-uuid-for-equality driver field value) value])))

(defmethod ->honeysql [:sql :and]
  [driver [_tag _opts & subclauses]]
  (into [:and]
        (map (partial ->honeysql driver))
        subclauses))

(defmethod ->honeysql [:sql :or]
  [driver [_tag _opts & subclauses]]
  (into [:or]
        (map (partial ->honeysql driver))
        subclauses))

(def ^:private clause-needs-null-behaviour-correction?
  (comp #{:contains :starts-with :ends-with} first))

(defmethod ->honeysql [:sql :not]
  [driver [_tag _opts subclause]]
  (if (clause-needs-null-behaviour-correction? subclause)
    (correct-null-behaviour driver [:not subclause])
    [:not (->honeysql driver subclause)]))

(defmethod apply-top-level-clause [:sql :filter]
  [driver _ honeysql-form {clause :filter}]
  (sql.helpers/where honeysql-form (->honeysql driver clause)))

(defn- predicates->honeysql [driver predicates]
  (let [predicates (map #(->honeysql driver %) predicates)]
    (if (= 1 (count predicates))
      (first predicates)
      (into [:and] predicates))))

(defmethod apply-top-level-clause [:sql :filters]
  [driver _ honeysql-form {:keys [filters]}]
  (sql.helpers/where honeysql-form (predicates->honeysql driver filters)))

;;; -------------------------------------------------- join tables ---------------------------------------------------

(declare mbql->honeysql)

(defmulti join->honeysql
  "Compile a single MBQL `join` to HoneySQL."
  {:added "0.32.9" :arglists '([driver join])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmulti join-source
  "Generate HoneySQL for a table or query to be joined."
  {:added "0.32.9" :arglists '([driver join])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(def HoneySQLJoin
  "Schema for HoneySQL for a single JOIN. Used to validate that our join-handling code generates correct clauses."
  [:tuple
   ;;join source and alias
   [:tuple
    ;; join source
    :some
    ;; join alias
    :some]
   ;; join condition
   [:sequential :any]])

(mu/defmethod join->honeysql :sql :- HoneySQLJoin
  [driver {:keys [conditions] :as join} :- [:ref :metabase.lib.schema.join/join]]
  (let [join-alias ((some-fn driver-api/qp.add.alias :alias) join)]
    (assert (string? join-alias))
    [[(join-source driver join)
      [(->honeysql driver (h2x/identifier :table-alias join-alias))]]
     (predicates->honeysql driver conditions)]))

(defn- apply-joins-honey-sql-2
  "Use Honey SQL 2's `:join-by` so the joins are in the same order they are specified in MBQL (#15342).
  See [[metabase.query-processor.explicit-joins-test/join-order-test]]."
  [driver honeysql-form joins]
  (letfn [(append-joins [join-by]
            (into (vec join-by)
                  (mapcat (fn [{:keys [strategy], :as join}]
                            [strategy (join->honeysql driver join)]))
                  joins))]
    (update honeysql-form :join-by append-joins)))

(defmethod apply-top-level-clause [:sql :joins]
  [driver _ honeysql-form {:keys [joins]}]
  (let [f apply-joins-honey-sql-2]
    (f driver honeysql-form joins)))

;;; ---------------------------------------------------- order-by ----------------------------------------------------

(defmethod ->honeysql [:sql :asc]
  [driver [direction _opts field]]
  [(->honeysql driver field) direction])

(defmethod ->honeysql [:sql :desc]
  [driver [direction _opts field]]
  [(->honeysql driver field) direction])

(defmethod apply-top-level-clause [:sql :order-by]
  [driver _ honeysql-form {subclauses :order-by}]
  (reduce sql.helpers/order-by honeysql-form (mapv (partial ->honeysql driver) subclauses)))

;;; -------------------------------------------------- limit & page --------------------------------------------------

(defmethod apply-top-level-clause [:sql :limit]
  [_driver _top-level-clause honeysql-form {value :limit}]
  (sql.helpers/limit honeysql-form (inline-num value)))

(defmethod apply-top-level-clause [:sql :page]
  [_driver _top-level-clause honeysql-form {{:keys [items page]} :page}]
  (-> honeysql-form
      (sql.helpers/limit (inline-num items))
      (sql.helpers/offset (inline-num (* items (dec page))))))

;;; -------------------------------------------------- source-table --------------------------------------------------

;;; This was deprecated in 0.48.0 but not removed until 0.55.0; if any drivers were still using it give them a useful
;;; error. We can probably take this out in 0.56.0
(defmethod ->honeysql [:sql :model/Table]
  [driver _table]
  (throw (ex-info "metabase.driver.sql.query-processor/->honeysql is no longer supported for :model/Table, use :metadata/table instead"
                  {:driver driver, :type driver-api/qp.error-type.driver})))

(defmethod ->honeysql [:sql :metadata/table]
  [driver table]
  ;; `:db` is normally absent on `:metadata/table` — sync doesn't populate it.
  ;; Workspace remap (and any future cross-DB rewriter) can fill it to route the
  ;; query at a database different from the connection's bound one. The
  ;; identifier helper drops nil components, so absent `:db` produces the same
  ;; `schema.table` shape as before.
  (let [{table-name :name, schema :schema, db :db} table]
    (->honeysql driver (h2x/identifier :table db schema table-name))))

(defmethod apply-top-level-clause [:sql :source-table]
  [driver _top-level-clause honeysql-form {source-table-id :source-table}]
  (let [table (driver-api/table (driver-api/metadata-provider) source-table-id)
        expr  (->honeysql driver table)]
    (sql.helpers/from honeysql-form [expr])))

;;; --------------------------------------------------- source-cte ---------------------------------------------------

(defn- cte-aliases
  "UUID -> SQL alias map for user CTEs in the current top-level query compile, cached on the QP store's metadata
  provider for the duration of the query."
  []
  (lib.metadata.protocols/cached-value (driver-api/metadata-provider) ::cte-aliases {}))

(defn- set-cte-aliases!
  "Store the UUID -> SQL alias map for the current compile on the QP store's metadata provider."
  [aliases]
  (lib.metadata.protocols/cache-value! (driver-api/metadata-provider) ::cte-aliases aliases))

(defmethod apply-top-level-clause [:sql :source-cte]
  [driver _top-level-clause honeysql-form {source-cte-uuid :source-cte}]
  (let [aliases (cte-aliases)]
    (if-let [cte-alias (get aliases source-cte-uuid)]
      ;; A CTE alias is NOT a physical table — emit it as a `:table-alias` identifier so drivers that auto-qualify
      ;; `:table` identifiers (e.g. BigQuery prepending a dataset) don't mangle it.
      (let [cte-identifier (->honeysql driver (h2x/identifier :table-alias cte-alias))
            source-alias   (->honeysql driver (h2x/identifier :table-alias source-query-alias))]
        (update honeysql-form :from (fnil conj []) [cte-identifier [source-alias]]))
      (throw (ex-info (tru "No CTE registered for UUID {0}" source-cte-uuid)
                      {:uuid source-cte-uuid, :known (set (keys aliases))})))))

;;; ------------------------------------------------- source-sequence ------------------------------------------------

(defmulti sequence->honeysql
  "HoneySQL for a relation of one integer column named `column-name`, with the rows 0, 1, ..., `row-count` - 1 in any
  order: the source of a stage with a `:source-sequence`. Useful for drivers that support
  `:row-generators`. There is no default implementation."
  {:added "0.67.0", :arglists '([driver row-count column-name])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod apply-top-level-clause [:sql :source-sequence]
  [driver _top-level-clause honeysql-form {source-sequence :source-sequence}]
  (let [relation     (sequence->honeysql driver (:count source-sequence) (lib/sequence-column-name source-sequence))
        source-alias (->honeysql driver (h2x/identifier :table-alias source-query-alias))]
    (update honeysql-form :from (fnil conj []) [relation [source-alias]])))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           Building the HoneySQL Form                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private top-level-clause-application-order
  "Order to apply top-level clauses in. This is important because we build things like the `SELECT` clause progressively
  and MBQL requires us to return results with `:breakout` columns before `:aggregation`, etc.

  Map of clause -> index, e.g.

    {:source-table 0, :breakout 1, ...}"
  (into {} (map-indexed
            #(vector %2 %1)
            ;; `:pivot` runs AFTER `:order-by` so it can prepend its `GROUPING(...) ASC` primary sort to the existing
            ;; ORDER BY entries.
            [:source-table :source-cte :source-sequence :breakout :aggregation :fields :filter :filters :joins :order-by
             :pivot :page :limit])))

(defn- query->keys-in-application-order
  "Return the keys present in an MBQL `inner-query` in the order they should be processed."
  [inner-query]
  ;; sort first by any known top-level clauses according to the `top-level-application-clause-order` defined above,
  ;; then sort any unknown clauses by name.
  (sort-by (fn [clause] [(get top-level-clause-application-order clause Integer/MAX_VALUE) clause])
           (keys inner-query)))

(defn- default-select [driver {[from] :from, :as _honeysql-form}]
  (let [table-identifier (if (sequential? from)
                           ;; Grab the alias part.
                           ;;
                           ;; Honey SQL 2 = [expr [alias]]
                           (first (second from))
                           from)
        [raw-identifier] (when table-identifier
                           (format-honeysql driver table-identifier))
        expr             (if (seq raw-identifier)
                           [:raw (format "%s.*" raw-identifier)]
                           :*)]
    [[expr]]))

(defn- add-default-select
  "Add `SELECT *` to `honeysql-form` if no `:select` clause is present."
  [driver {:keys [select select-top], :as honeysql-form}]
  ;; TODO - this is hacky -- we should ideally never need to add `SELECT *`, because we should know what fields to
  ;; expect from the source query, and middleware should be handling that for us
  (cond
    (and (empty? select)
         (empty? select-top))
    (assoc honeysql-form :select (default-select driver honeysql-form))

    ;; select-top currently only has the first arg, the limit
    (= (count select-top) 1)
    (update honeysql-form :select-top (fn [existing]
                                        (into existing (default-select driver honeysql-form))))

    :else
    honeysql-form))

(defn- apply-top-level-clauses
  "`apply-top-level-clause` for all of the top-level clauses in `inner-query`, progressively building a HoneySQL form.
  Clauses are applied according to the order in `top-level-clause-application-order`."
  ([driver honeysql-form inner-query]
   (apply-top-level-clauses driver honeysql-form inner-query identity))

  ([driver honeysql-form inner-query xform]
   (transduce
    xform
    (fn
      ([honeysql-form]
       (add-default-select driver honeysql-form))
      ([honeysql-form k]
       (apply-top-level-clause driver k honeysql-form inner-query)))
    honeysql-form
    (query->keys-in-application-order inner-query))))

(declare apply-clauses)

(defn needs-cte-for-duplicate-cols?
  "Determines if the source query has ambiguous columns names"
  [source-metadata]
  (let [source-aliases (mapv :lib/source-column-alias source-metadata)
        desired-aliases (mapv :lib/desired-column-alias source-metadata)]
    (and (seq desired-aliases)
         (> (count desired-aliases) 1)
         (apply distinct? desired-aliases)
         (every? string? desired-aliases)
         (> (count source-aliases) 1)
         (not (apply distinct? source-aliases)))))

(defn- resolve-persisted-source-sql
  "If `source-query` came from a card with a valid persisted cache, independently look up the cache from the metadata
  provider and return the native SQL. Returns nil if no cache exists, or if persisted cache use has been disabled for
  this query (e.g. due to sandboxing or connection impersonation — see
  [[metabase.query-processor.middleware.persistence/substitute-persisted-query]])."
  [source-query]
  (when-not (:qp/skip-persisted-cache source-query)
    (when-let [card-id (:qp/stage-is-from-source-card source-query)]
      (let [mp   (driver-api/metadata-provider)
            card (lib.metadata.protocols/card mp card-id)]
        (when-let [persisted-info (:lib/persisted-info card)]
          (when (qp.persisted/can-substitute? card persisted-info)
            (qp.persisted/persisted-info-native-query
             (:id (lib.metadata.protocols/database mp))
             persisted-info)))))))

(defn- apply-source-query
  "Handle a `:source-query` clause by adding a recursive `SELECT` or native query. If the source query has ambiguous
  column names, use a `WITH` statement to rename the source columns. At the time of this writing, all source queries
  are aliased as `__mb_source`."
  [driver honeysql-form {{:keys [native params] :as source-query} :source-query
                         source-metadata :source-metadata}]
  (let [table-alias (->honeysql driver (h2x/identifier :table-alias source-query-alias))
        persisted-sql (resolve-persisted-source-sql source-query)
        source-clause (cond
                        persisted-sql
                        (sql-source-query persisted-sql nil)

                        native
                        (sql-source-query native params)

                        :else
                        (apply-clauses driver {} source-query))
        desired-aliases (mapv :lib/desired-column-alias source-metadata)]
    (merge
     honeysql-form
     (if (needs-cte-for-duplicate-cols? source-metadata)
       ;; HoneySQL cannot expand [::h2x/identifier :table "__mb_source"] in the with alias.
       ;; This is ok since we control the alias.
       {:with [[[source-query-alias {:columns (mapv #(h2x/identifier :field %) desired-aliases)}]
                source-clause]]
        :from [[table-alias]]}
       {:from [[source-clause [table-alias]]]}))))

(defn- apply-clauses
  "Like [[apply-top-level-clauses]], but handles `source-query` as well, which needs to be handled in a special way
  because it is aliased."
  [driver honeysql-form {:keys [source-query], :as inner-query}]
  (binding [*inner-query* inner-query]
    (if source-query
      (apply-top-level-clauses
       driver
       (apply-source-query driver honeysql-form inner-query)
       inner-query
       ;; don't try to do anything with the source query recursively.
       (remove (partial = :source-query)))
      (apply-top-level-clauses driver honeysql-form inner-query))))

(defmulti apply-cte-hoist?
  "True iff a UNION ALL pivot compiled for `driver` should hoist the shared pre-pivot subquery into a
  `WITH` binding that every branch references by alias, rather than inlining it once per branch. On
  by default; drivers whose planner doesn't support the resulting shape override to false."
  {:added "0.64.0", :arglists '([driver])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod apply-cte-hoist? :sql
  [_driver]
  true)

(defmulti preprocess
  "Do miscellaneous transformations to the MBQL before compiling the query. These changes are idempotent, so it is safe
  to use this function in your own implementations of [[driver/mbql->native]], if you want to apply changes to the
  same version of the query that we will ultimately be compiling.

  Wants a `:lib/query` MBQL 5 query as input. Returns a `:lib/query` MBQL 5 query with any preprocessing
  transforms applied."
  {:changelog-test/ignore true, :arglists '([driver mbql5-query]), :added "0.42.0"}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(declare use-stage-ctes?)

(defn- nest-single-row-aggregation?
  [driver query]
  (and (use-stage-ctes? driver query)
       (driver/database-supports? driver
                                  :stage-ctes/nest-single-row-aggregation
                                  (driver-api/database (driver-api/metadata-provider)))))

(defmethod preprocess :sql
  [driver mbql5-query]
  ;; Nest a pivot stage's joins into a prior stage only for drivers that opt into the UA CTE hoist —
  ;; the nesting exists so [[metabase.driver.sql.pivot/compile-union-all-pivot]] can lift the shared
  ;; subquery into a `WITH` binding. Drivers that don't hoist would just carry an unnecessary
  ;; subquery layer on their GS / multi-query paths.
  (-> mbql5-query
      driver-api/nest-breakouts-in-stages-with-window-aggregation
      (cond-> (apply-cte-hoist? driver) driver-api/nest-pivot-joins)
      driver-api/nest-expressions
      ;; Put a single-row aggregation in its own stage CTE, see [[driver-api/nest-single-row-aggregation]].
      (cond-> (nest-single-row-aggregation? driver mbql5-query) driver-api/nest-single-row-aggregation)
      driver-api/add-alias-info))

(defn- desired-col-alias-ident [col]
  (h2x/identifier :field (:lib/desired-column-alias col)))

(defn- cte-binding
  "A `WITH` binding of `hsql` as `cte-name`. Renames the columns if their names are ambiguous."
  [cte-name hsql columns-metadata]
  (if (needs-cte-for-duplicate-cols? columns-metadata)
    [[cte-name {:columns (mapv desired-col-alias-ident columns-metadata)}] hsql]
    [cte-name hsql]))

(defn- stage-source-form
  [driver hsql stage]
  (let [table-alias      (->honeysql driver (h2x/identifier :table-alias source-query-alias))
        columns-metadata (get-in stage [:lib/stage-metadata :columns])]
    (cond
      (nil? hsql)
      {}

      (needs-cte-for-duplicate-cols? columns-metadata)
      {:with [(cte-binding source-query-alias hsql columns-metadata)]
       :from [[table-alias]]}

      :else
      {:from [[hsql [table-alias]]]})))

(defn- stage->honeysql [driver prev-from stage]
  (cond
    (:persisted-info/native stage)
    (sql-source-query (:persisted-info/native stage) nil)

    (= (:lib/type stage) :mbql.stage/native)
    (sql-source-query (:native stage) (:params stage))

    :else
    (binding [*inner-query* stage]
      (apply-top-level-clauses driver prev-from stage))))

(defn- stages->honeysql-subselects
  "Compile `stages` to HoneySQL with each stage nested as a subselect in the `FROM` of the next one."
  [driver stages]
  (first
   (reduce
    (fn [[prev-hsql prev-stage] stage]
      (let [prev-from (stage-source-form driver prev-hsql prev-stage)]
        [(stage->honeysql driver prev-from stage) stage]))
    [nil nil]
    stages)))

(def ^:private stage-cte-prefix "__mb_stage_")

(defn- cte-stage-source-form
  "The CTE is aliased as `__mb_source` so field refs can compile the same as with nested subselects."
  [driver prev-cte-name]
  {:from [[(->honeysql driver (h2x/identifier :table-alias prev-cte-name))
           [(->honeysql driver (h2x/identifier :table-alias source-query-alias))]]]})

(defn- stage-cte
  "Adds the CTE name to the CTE body, e.g. \"SELECT a FROM t\" becomes \"__mb_stage_N AS (SELECT a FROM t)\"."
  [hsql stage]
  (cte-binding (::cte-name stage) hsql (get-in stage [:lib/stage-metadata :columns])))

(defn- first-compiled-stage-index
  "The index of the last stage that reads a persisted model cache, or 0. That stage does not read the stages before
  it, so they do not have to be compiled."
  [stages]
  (or (last (keep-indexed (fn [idx stage] (when (:persisted-info/native stage) idx)) stages))
      0))

(defn- stages->honeysql-ctes
  "Compile `stages` to a HoneySQL CTE, putting each stage in a CTE that the next stage selects from."
  [driver stages]
  (let [stages    (vec stages)
        first-idx (first-compiled-stage-index stages)
        last-idx  (dec (count stages))
        cte-body  (fn [idx]
                    (let [prev-from (if (= idx first-idx)
                                      {}
                                      (cte-stage-source-form driver (::cte-name (stages (dec idx)))))]
                      (stage->honeysql driver prev-from (stages idx))))
        ctes      (mapv #(stage-cte (cte-body %) (stages %)) (range first-idx last-idx))]
    (update (cte-body last-idx) :with #(into ctes %))))

(defn- stages->honeysql*
  [driver stages]
  (if (some ::cte-name stages)
    (stages->honeysql-ctes driver stages)
    (stages->honeysql-subselects driver stages)))

(defmethod join-source :sql
  [driver {:keys [stages]}]
  (stages->honeysql* driver stages))

(defn- all-stages
  "Every stage reachable from `query`: top-level stages, join-body stages, CTE-body stages, and set-operation
  branch stages, in `lib.walk`'s traversal order."
  [query]
  (lib.walk/reduce-walk
   (fn [acc _q path-type _path node]
     (if (= path-type :lib.walk/stage) (conj acc node) acc))
   []
   query))

(defn- hoist-ctes
  "Moves the `WITH` clauses of nested queries, e.g. multi-stage join sources, to one `WITH` clause at the top."
  [hsql]
  (let [ctes (volatile! [])
        hsql (match/replace-all hsql
               {:with with} (do (vswap! ctes into with)
                                (dissoc &match :with)))]
    (cond-> hsql
      (and (map? hsql) (seq @ctes)) (assoc :with @ctes))))

(defn- hoisted-user-ctes
  "The `WITH` tuples of `user-tuples`, each after the CTEs its body declares."
  [user-tuples]
  (into [] (mapcat #(:with (hoist-ctes {:with [%]}))) user-tuples))

(defn- assign-cte-names
  "Gives each stage that compiles to a CTE a unique `::cte-name`. Walks every `:stages` vector in the query —
  top-level, inside joins, inside CTE bodies, and inside set-operation branches — and tags the compiled-stage range
  returned by [[first-compiled-stage-index]] (all stages except the last of each pipeline)."
  [query]
  (let [n (volatile! 0)]
    (letfn [(name-stage [stage]
              (let [cte-name (str stage-cte-prefix @n)]
                (vswap! n inc)
                (assoc stage ::cte-name cte-name)))
            (name-stages [stages]
              (let [first-idx (first-compiled-stage-index stages)
                    last-idx  (dec (count stages))]
                (-> (subvec stages 0 first-idx)
                    (into (map name-stage) (subvec stages first-idx last-idx))
                    (into (subvec stages last-idx)))))]
      (perf/postwalk (fn [form]
                       (cond-> form
                         (and (map? form) (vector? (:stages form))) (update :stages name-stages)))
                     query))))

(defn- raw-sql-matches?
  "Whether `stage` is compiled to raw SQL, and that SQL has a match for the regular expression `re`."
  [re stage]
  (let [sql (or (:persisted-info/native stage)
                (when (lib/native-stage? stage) (:native stage)))]
    (boolean (and (string? sql) (re-find re sql)))))

(defn- native-stage-has-cte?
  "Whether the raw SQL of `stage` contains `WITH`. A false positive only makes the query use subselects."
  [stage]
  (raw-sql-matches? #"(?i)\bwith\b" stage))

(defn- use-stage-ctes?
  [driver query]
  (when-let [db (and (driver-api/initialized?) (driver-api/database (driver-api/metadata-provider)))]
    (and (driver/database-supports? driver :stage-ctes db)
         ;; A card reference like {{#123}} is compiled into a subquery of the native query, and a native stage with a
         ;; CTE would be in the body of a stage CTE. Use subselects for both, so we never put a `WITH` inside a query.
         (not (get-in query [:middleware :card-reference?]))
         (not-any? native-stage-has-cte? (all-stages query)))))

(defn- all-user-ctes
  "Every user CTE reachable from `query`, deduplicated by `:lib/uuid`, topologically sorted so a CTE's
  `:source-cte` dependencies always precede it in the emitted `WITH` clause."
  [query]
  (let [collected (->> (lib.walk/reduce-walk-query-likes (fn [acc query-like _path]
                                                           (into acc (:ctes query-like)))
                                                         [] query)
                       (m/distinct-by :lib/uuid))]
    (vals (u/topological-sort (comp lib/source-cte-uuids :query)
                              (into {} (map (juxt :lib/uuid identity)) collected)))))

(def ^:private user-cte-prefix
  "Starts the SQL alias of every user CTE. In SQL a CTE hides the tables with its name, so the alias can't be just the
  `:cte-name`, which may well be the name of a table."
  "__mb_cte_")

(defn- build-cte-aliases
  "UUID -> SQL alias map for `all-ctes`. An alias is the `:cte-name` with [[user-cte-prefix]], and with a suffix if
  another CTE has the same name."
  [all-ctes]
  (let [gen (lib.util.unique-name-generator/unique-name-generator)]
    (into {} (map (fn [{cte-uuid :lib/uuid, cte-name :cte-name}]
                    [cte-uuid (gen cte-uuid (str user-cte-prefix cte-name))]))
          all-ctes)))

;; HoneySQL ships `:union` and `:union-all`. `:union-distinct` reuses the same formatter — the keyword's name
;; feeds the emitted SQL op — so we just register it.
(sql/register-clause! :union-distinct (get @@#'sql/clause-format :union) :union-all)

(defmulti set-operation-honeysql-op
  "The HoneySQL clause keyword to emit for an MBQL `:set-operation` `:op` on this driver. Defaults to the op
  keyword itself (HoneySQL's `:union`, `:union-all`)."
  {:added    "0.66.0"
   :arglists '([driver op])}
  (fn [driver _op] (driver/dispatch-on-initialized-driver driver))
  :hierarchy #'driver/hierarchy)

(defmethod set-operation-honeysql-op :default
  [_driver op]
  op)

(def ^:private op->feature
  {:union-all :set-operations/union-all
   :union     :set-operations/union})

(defn- assert-set-operation-supported [driver op]
  (let [feature (op->feature op)
        db      (when (driver-api/initialized?)
                  (driver-api/database (driver-api/metadata-provider)))]
    (when-not (driver/database-supports? driver feature db)
      (throw (ex-info (tru "Database {0} does not support set operation {1}" (or (:name db) driver) op)
                      {:db-id (:id db), :driver driver, :op op
                       :type  driver-api/qp.error-type.driver})))))

(defn- only-branch
  "The query that `query-like` compiles as: the only branch, at any depth, of a set-operation with one branch, or else
  `query-like` itself."
  [query-like]
  (let [[branch & more] (get-in query-like [:set-operation :branches])]
    (if (and branch (empty? more))
      (recur branch)
      query-like)))

(def ^:private raw-sql-needs-subselect-re
  "Matches raw SQL that may mean something else, or be invalid, as a branch of a set-operation: SQL with a set
  operation, a `WITH`, or a clause that databases apply to the result of the whole set operation. A false positive only
  matters if the columns of the SQL have duplicate names, or none."
  #"(?i)\b(?:union|intersect|except|minus|with|order|sort|cluster|distribute|window|limit|offset|fetch)\b")

(defn- branch-needs-subselect?
  "Whether `branch` of a set-operation with `op` has to be a subselect, because its SQL, even with no `ORDER BY` of
  ours, may mean something else or be invalid when it is joined to that of the other branches as is."
  [op branch]
  (let [{:keys [set-operation stages]} (only-branch branch)
        last-stage                     (last stages)]
    (boolean
     (if set-operation
       ;; `a UNION ALL b UNION c` removes the duplicates of `a` too.
       (not= op (:op set-operation))
       (or (:limit last-stage)
           (:page last-stage)
           ;; Not all raw SQL, because its columns can have duplicate names, or none, which many databases reject in a
           ;; subselect.
           (raw-sql-matches? raw-sql-needs-subselect-re last-stage))))))

(defn- set-operation-branch
  "The HoneySQL for `branch-hsql`, compiled from `branch`, as one of several branches of a set-operation with `op`."
  [driver op branch branch-hsql]
  (if (branch-needs-subselect? op branch)
    ;; Parentheses would do too, but not every database allows them here.
    (merge {:select [:*]} (stage-source-form driver branch-hsql nil))
    ;; With no limit the order means nothing, and an `ORDER BY` is invalid before the next branch.
    (dissoc branch-hsql :order-by)))

(defn- compile-query-like
  "Compile a `::lib.util/query-like` (a query, a CTE body, or a set-operation branch) to HoneySQL, without top-level
  stage-CTE `:with` assembly. (For that see [[compile-top-level]].)"
  [driver query-like]
  (if-let [{:keys [op branches]} (:set-operation query-like)]
    (let [branch-hsqls (mapv #(compile-query-like driver %) branches)]
      (if (= 1 (count branch-hsqls))
        (first branch-hsqls)
        (do (assert-set-operation-supported driver op)
            {(set-operation-honeysql-op driver op)
             (mapv #(set-operation-branch driver op %1 %2) branches branch-hsqls)})))
    (stages->honeysql* driver (:stages query-like))))

(defn- compile-user-ctes
  "Compile each user CTE body once, returning HoneySQL `:with` tuples `[alias body-hsql]`."
  [driver all-ctes]
  (let [aliases (cte-aliases)]
    (mapv (fn [{cte-uuid :lib/uuid, body-query :query}]
            [(get aliases cte-uuid)
             (compile-query-like driver body-query)])
          all-ctes)))

(defn- compile-top-level
  "Compile a top-level MBQL query to HoneySQL: compile the body via [[compile-query-like]], splice any user-CTE
  `:with` tuples, and handle stage-CTE naming/aliasing for pipeline queries."
  [driver query]
  (let [all-ctes   (all-user-ctes query)
        user-ctes? (seq all-ctes)
        can-cte?   (use-stage-ctes? driver query)]
    (cond
      can-cte?
      (let [query' (assign-cte-names query)]
        (set-cte-aliases! (build-cte-aliases all-ctes))
        ;; Every CTE has to come after the CTEs it reads. A user CTE reads only other user CTEs, which
        ;; [[all-user-ctes]] sorts, and what its own body declares. A stage CTE, including one hoisted out of a
        ;; multi-stage join, can read any user CTE, so the user CTEs all come first.
        (let [main-hsql (hoist-ctes (compile-query-like driver query'))]
          (cond-> main-hsql
            user-ctes? (update :with #(into (hoisted-user-ctes (compile-user-ctes driver all-ctes)) %)))))

      user-ctes?
      (throw (ex-info (tru "Driver {0} does not support :ctes" driver)
                      {:driver driver, :type driver-api/qp.error-type.driver}))

      :else
      (compile-query-like driver query))))

(mu/defn mbql->honeysql :- [:or :map [:tuple [:= :inline] :map]]
  "Build the HoneySQL form we will compile to SQL and execute."
  [driver :- :keyword
   query  :- ::lib.schema/query]
  (binding [driver/*driver* driver]
    (log/trace "Compiling MBQL query")
    (let [preprocessed (preprocess driver query)]
      (u/prog1 (compile-top-level driver preprocessed)
        (log/debug "Compiled HoneySQL form")
        (driver-api/debug> (list '🍯 <>))))))

;;;; MBQL -> Native

(mu/defn mbql->native :- [:map
                          [:query  :string]
                          [:params [:maybe [:sequential :any]]]]
  "Transpile MBQL query into a native SQL statement. This is the `:sql` driver implementation
  of [[driver/mbql->native]] (actual multimethod definition is in [[metabase.driver.sql]]."
  [driver :- :keyword
   query  :- ::lib.schema/query]
  (let [honeysql-form (mbql->honeysql driver query)
        [sql & args]  (format-honeysql driver honeysql-form)]
    {:query sql, :params args}))

;;;; Transforms

(defmethod driver/compile-transform :sql
  [driver {:keys [query output-db output-table]}]
  (let [{sql-query :query sql-params :params} query
        ;; If the workspace remap populated `:output-db`, qualify the output
        ;; table with that DB so the CTAS lands in the iso database. Used by
        ;; MySQL workspace transforms today — the iso namespace lives at the
        ;; AST `:db` position and the canonical `output-table` is bare.
        ;;
        ;; 3-part `db.schema.name` writes (Snowflake / SQL Server / BigQuery
        ;; cross-DB) aren't expressible here; supporting those would need
        ;; `output-table` to carry both qualifiers.
        target-id (cond
                    (and (not (str/blank? output-db))
                         (str/blank? (namespace (keyword output-table))))
                    ;; a dot-joined string, not (keyword output-db name): HoneySQL munges dashes to
                    ;; underscores in a keyword's namespace, so a catalog named test-data would
                    ;; target the nonexistent test_data. A string splits on `.`, quoted verbatim.
                    (str output-db "." (clojure.core/name (keyword output-table)))
                    :else
                    (keyword output-table))]
    [(first (format-honeysql driver
                             {:create-table-as [target-id]
                              :raw sql-query}))
     sql-params]))

(defmethod driver/compile-insert :sql
  [driver {:keys [query output-table]}]
  (let [{sql-query :query sql-params :params} query]
    [(first (format-honeysql driver
                             {:insert-into [(keyword output-table) {:raw sql-query}]}))
     sql-params]))

(defmethod driver/temp-table-name :sql
  [_driver]
  (str "mb_test_" (str/replace (str (random-uuid)) "-" "")))

(defmethod driver/compile-create-temp-table :sql
  [driver {:keys [table query]}]
  (let [{sql-query :query sql-params :params} query]
    [(first (format-honeysql driver [:raw ["CREATE TEMPORARY TABLE " [:inline (keyword table)] " AS " sql-query]]))
     sql-params]))

(defmethod driver/compile-drop-temp-table :sql
  [driver table]
  [(first (format-honeysql driver [:raw ["DROP TABLE IF EXISTS " [:inline (keyword table)]]]))
   []])

(defmethod driver/compile-drop-table :sql
  [driver table]
  (format-honeysql driver {:drop-table [:if-exists (keyword table)]}))
