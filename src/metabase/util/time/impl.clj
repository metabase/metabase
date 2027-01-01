(ns metabase.util.time.impl
  (:require
   [java-time.api :as t]
   [metabase.util.date-2 :as u.date]
   [metabase.util.i18n :as i18n]
   [metabase.util.time.impl-common :as common])
  (:import
   (java.time.format DateTimeFormatter)
   (java.util Locale)))

(set! *warn-on-reflection* true)

(defn- now [] (t/offset-date-time))

;;; ----------------------------------------------- predicates -------------------------------------------------------
(defn datetime?
  "Given any value, check if it's a datetime object."
  [value]
  (or (t/offset-date-time? value)
      (t/zoned-date-time? value)
      (t/instant? value)))

(defn time?
  "checks if the provided value is a local time value."
  [value]
  (t/local-time? value))

(defn valid?
  "Given a datetime, check that it's valid."
  [value]
  (or (datetime?      value)
      (t/local-date?  value)
      (t/local-date-time?  value)
      (t/offset-time? value)
      (t/local-time?  value)))

(defn normalize
  "Does nothing. Just a placeholder in CLJS; the JVM implementation does some real work."
  [value]
  (t/offset-date-time value))

(defn same-time?
  "True if these two temporal values are equal."
  [d1 d2]
  (= d1 d2))

(defn same-day?
  "Given two platform-specific datetimes, checks if they fall within the same day."
  [d1 d2]
  (= (t/truncate-to d1 :days) (t/truncate-to d2 :days)))

(defn same-year?
  "True if these two datetimes fall in the same year."
  [d1 d2]
  (= (t/year d1) (t/year d2)))

(defn same-month?
  "True if these two datetimes fall in the same (year and) month."
  [d1 d2]
  (and (same-year? d1 d2)
       (= (t/month d1) (t/month d2))))

;;; ---------------------------------------------- information -------------------------------------------------------
(def default-options
  "The default map of options."
  {:locale (Locale/getDefault)})

(defn- start-of-week [{:keys [start-of-week] :as time-config}]
  (or start-of-week
      (throw (ex-info "Week-based time operations require :start-of-week"
                      {:time-config time-config}))))

;; Numbers weeks the way the query processor buckets `:week-of-year`: `ceil(day-of-year(week start) / 7)`.
;; A week that starts in late December keeps that year's number, even when it holds Jan 1.
;; Keep in step with the copy in impl.cljs and with `sql.qp/date [:sql :week-of-year]`.
;; The rules test, `week-of-year-rules-test`, holds both copies to the same rules, and
;; `week-of-year-label-matches-query-test` checks labels against what each driver returns.
(defn- week-of-year [time-config t]
  (let [week-start (t/adjust t :previous-or-same-day-of-week (start-of-week time-config))]
    (-> (t/as week-start :day-of-year) (+ 6) (quot 7))))

;;; ------------------------------------------------ to-range --------------------------------------------------------
(defn- minus-ms [value]
  (t/minus value (t/millis 1)))

(defn- apply-offset
  [value offset-n offset-unit]
  (t/plus
   value
   (case offset-unit
     :minute (t/minutes offset-n)
     :hour (t/hours offset-n)
     :day (t/days offset-n)
     :week (t/weeks offset-n)
     :month (t/months offset-n)
     :year (t/years offset-n)
     (t/minutes 0))))

(defmethod common/to-range :default [value _]
  ;; Fallback: Just return a zero-width at the input time.
  ;; This mimics Moment.js behavior if you `m.startOf("unknown unit")` - it doesn't change anything.
  [value value])

(defmethod common/to-range :minute [value {:keys [n] :or {n 1}}]
  (let [start (-> value
                  (t/truncate-to :minutes))]
    [start (minus-ms (t/plus start (t/minutes n)))]))

(defmethod common/to-range :hour [value {:keys [n] :or {n 1}}]
  (let [start (-> value
                  (t/truncate-to :hours))]
    [start (minus-ms (t/plus start (t/hours n)))]))

(defmethod common/to-range :day [value {:keys [n] :or {n 1}}]
  (let [start (-> value
                  (t/truncate-to :days))]
    [start (minus-ms (t/plus start (t/days n)))]))

(defmethod common/to-range :week [value {:keys [n] :or {n 1} :as options}]
  (let [first-day (start-of-week options)
        start (-> value
                  (t/truncate-to :days)
                  (t/adjust :previous-or-same-day-of-week first-day))]
    [start (minus-ms (t/plus start (t/weeks n)))]))

(defmethod common/to-range :month [value {:keys [n] :or {n 1}}]
  (let [value (-> value
                  (t/truncate-to :days)
                  (t/adjust :first-day-of-month))]
    [value (minus-ms (t/plus value (t/months n)))]))

(declare truncate add)

(defmethod common/to-range :quarter [value {:keys [n] :or {n 1}}]
  (let [value (-> (t/adjust value (u.date/adjuster :first-day-of-quarter))
                  (t/truncate-to :days))]
    [value (minus-ms (add value :quarter n))]))

(defmethod common/to-range :year [value {:keys [n] :or {n 1}}]
  (let [value (-> value
                  (t/truncate-to :days)
                  (t/adjust :first-day-of-year))]
    [value (minus-ms (nth (iterate #(t/adjust % :first-day-of-next-year n) value) n))]))

;;; -------------------------------------------- string->timestamp ---------------------------------------------------
(defmethod common/string->timestamp :default [value _]
  ;; Best effort to parse this unknown string format, as a local zoneless datetime, then treating it as UTC.
  (let [base (try (t/local-date-time value)
                  (catch Exception _
                    (try (t/local-date value)
                         (catch Exception _
                           nil))))]
    (when base
      (t/offset-date-time base (t/zone-id)))))

(defmethod common/string->timestamp :day-of-week [value options]
  ;; Try to parse as a regular timestamp; if that fails then try to treat it as a weekday name and adjust from
  ;; the current time.
  (let [as-default (try ((get-method common/string->timestamp :default) value options)
                        (catch Exception _ nil))]
    (if (valid? as-default)
      as-default
      (let [day (try (t/day-of-week "EEE" value)
                     (catch Exception _
                       (try (t/day-of-week "EEEE" value)
                            (catch Exception _
                              (throw (ex-info (str "Failed to coerce '" value "' to day-of-week")
                                              {:value value}))))))]
        (-> (now)
            (t/truncate-to :days)
            (t/adjust :previous-or-same-day-of-week :monday)  ; Move to ISO start of week.
            (t/adjust :next-or-same-day-of-week day))))))    ; Then to the specified day.

;;; -------------------------------------------- number->timestamp ---------------------------------------------------
(def ^:private magic-base-date
  "Some of the date coercions are relative, and not directly involved with any particular month.
  To avoid errors we need to use a reference date that is (a) in a month with 31 days,(b) in a leap year.
  This uses 2016-01-01 for the purpose."
  (t/offset-date-time 2016 01 01))

(defmethod common/number->timestamp :default [value _]
  ;; If no unit is given, or the unit is not recognized, try to parse the number as year number, returning the timestamp
  ;; for midnight UTC on January 1.
  (t/offset-date-time value))

(defmethod common/number->timestamp :minute-of-hour [value _]
  (-> (now) (t/truncate-to :hours) (t/plus (t/minutes value))))

(defmethod common/number->timestamp :hour-of-day [value _]
  (-> (now) (t/truncate-to :days) (t/plus (t/hours value))))

(defn- number->timestamp [value day-of-week]
  (-> (now)
      (t/adjust :previous-or-same-day-of-week day-of-week)
      (t/truncate-to :days)
      (t/plus (t/days (dec value)))))

(defmethod common/number->timestamp :day-of-week [value options]
  ;; Metabase numbers weekdays from 1, starting on the first day of the week in `options`.
  ;; Moment uses 0 as the first day of the week in its configured locale.
  ;; For Java, find that first day and add `(dec value)` days.
  (number->timestamp value (start-of-week options)))

(defmethod common/number->timestamp :day-of-week-iso [value _]
  (number->timestamp value :monday))

(defmethod common/number->timestamp :day-of-month [value _]
  ;; We force the initial date to be in a month with 31 days.
  (t/plus magic-base-date (t/days (dec value))))

(defmethod common/number->timestamp :day-of-year [value _]
  ;; We force the initial date to be in a leap year (2016).
  (t/plus magic-base-date (t/days (dec value))))

(defmethod common/number->timestamp :week-of-year [value options]
  (t/plus (t/offset-date-time (common/week-of-year-base-year (start-of-week options)) 1 1)
          (t/weeks (dec value))))

(defmethod common/number->timestamp :month-of-year [value _]
  (t/offset-date-time (t/year (now)) value 1))

(defmethod common/number->timestamp :quarter-of-year [value _]
  (let [month (inc (* 3 (dec value)))]
    (t/offset-date-time (t/year (now)) month 1)))

(defmethod common/number->timestamp :year [value _]
  (t/offset-date-time value 1 1))

;;; ---------------------------------------------- parsing helpers ---------------------------------------------------
(defn parse-with-zone
  "Parses a timestamp with Z or a timezone offset at the end."
  [value]
  (t/offset-date-time value))

(defn localize
  "Given a freshly parsed `OffsetDateTime`, convert it to a `LocalDateTime`."
  [value]
  (t/local-date-time value))

(defn parse-time-string
  "Parses a time string that has been stripped of any time zone."
  [value]
  (t/local-time value))

;;; ----------------------------------------------- constructors -----------------------------------------------------
(defn local-time
  "Constructs a platform time value (eg. Moment, LocalTime) for the given hour and minute, plus optional seconds and
  milliseconds.

  If called with no arguments, returns the current time."
  ([]
   (t/local-time))
  ([hours minutes]
   (local-time hours minutes 0 0))
  ([hours minutes seconds]
   (local-time hours minutes seconds 0))
  ([hours minutes seconds millis]
   (t/local-time hours minutes seconds (* 1000000 millis))))

(defn local-date
  "Constructs a platform date value (eg. Moment, LocalDate) for the given year, month and day.

  Day is 1-31. January = 1, or you can specify keywords like `:jan`, `:jun`.

  If called with no arguments, returns the current date."
  ([]
   (t/local-date))
  ([year month day]
   (t/local-date year
                 (or (common/month-keywords month) month)
                 day)))

(defn local-date-time
  "Constructs a platform datetime (eg. Moment, LocalDateTime).

  Accepts either:
  - no arguments (returns the current datetime)
  - a local date and local time (see [[local-date]] and [[local-time]]); or
  - year, month, day, hour, and minute, plus optional seconds and millis."
  ([]
   (t/local-date-time))
  ([a-date a-time]
   (t/local-date-time a-date a-time))
  ([year month day hours minutes]
   (local-date-time (local-date year month day) (local-time hours minutes)))
  ([year month day hours minutes seconds]
   (local-date-time (local-date year month day) (local-time hours minutes seconds)))
  ([year month day hours minutes seconds millis]
   (local-date-time (local-date year month day) (local-time hours minutes seconds millis))))

;;; ------------------------------------------------ arithmetic ------------------------------------------------------

(defn unit-diff
  "Return the number of `unit`s between two temporal values `before` and `after`, e.g. maybe there are 32 `:day`s
  between Jan 1st and Feb 2nd."
  [unit before after]
  (let [before   (cond-> before
                   (string? before) u.date/parse)
        after    (cond-> after
                   (string? after) u.date/parse)
        ;; you can't use LocalDates in durations I guess, so just convert them LocalDateTimes with time = 0
        before   (cond-> before
                   (instance? java.time.LocalDate before) (t/local-date-time 0))
        after    (cond-> after
                   (instance? java.time.LocalDate after) (t/local-date-time 0))
        duration (t/duration before after)]
    (case unit
      :millisecond (.toMillis duration)
      :second      (.toSeconds duration)
      :minute      (.toMinutes duration)
      :hour        (.toHours duration)
      :day         (.toDays duration)

      :week
      (long (/ (unit-diff :day before after) 7))

      :month
      (let [options     {:start-of-week :sunday}
            diff-months (- (u.date/extract options after :month-of-year)
                           (u.date/extract options before :month-of-year))
            diff-years  (- (u.date/extract options after :year)
                           (u.date/extract options before :year))]
        (+ diff-months (* diff-years 12)))

      :quarter
      (long (/ (unit-diff :month before after) 3))

      :year
      (let [options {:start-of-week :sunday}]
        (- (u.date/extract options after :year)
           (u.date/extract options before :year))))))

(defn day-diff
  "Returns the time elapsed between `before` and `after` in days (an integer)."
  [before after]
  (unit-diff :day before after))

(defn- coerce-local-date-time [input]
  (cond-> input
    (re-find #"(?:Z|[+-]\d\d(?::?\d\d)?)$" input) (t/offset-date-time)
    :always (localize)))

(def ^:private unit-formats
  {:day-of-week        "EEEE"
   :day-of-week-abbrev "EEE"
   :day-of-week-iso    "EEEE"
   :month-of-year      "MMM"
   :month-of-year-full "MMMM"
   :minute-of-hour     "m"
   :hour-of-day        "h a"
   :hour-of-day-24     "H"
   :day-of-month       "d"
   :day-of-year        "D"
   :quarter-of-year    "'Q'Q"})

(defn ^:private format-extraction-unit
  "Formats a date-time value given the temporal extraction unit.
  If unit is not supported, returns nil."
  [time-config t unit {:keys [locale]}]
  (if (= unit :week-of-year)
    (str (week-of-year time-config t))
    (when-let [^DateTimeFormatter formatter (some-> unit
                                                    unit-formats
                                                    t/formatter
                                                    (cond-> #_formatter locale
                                                            (.withLocale (i18n/locale locale))))]
      (.format formatter t))))

(defn format-unit
  "Formats a temporal-value (iso date/time string, int for extraction units) given the temporal-bucketing unit.
   If unit is nil, formats the full date/time"
  ([time-config input unit]
   (format-unit time-config input unit {}))
  ([time-config input unit format-options]
   (cond
     (string? input)
     (let [time? (common/matches-time? input)
           date? (common/matches-date? input)
           date-time? (common/matches-date-time? input)
           t (cond
               time? (t/local-time input)
               date? (t/local-date input)
               date-time? (coerce-local-date-time input))]
       (if t
         (or
          (format-extraction-unit time-config t unit format-options)
          (cond
            time? (t/format "h:mm a" t)
            date? (t/format "MMM d, yyyy" t)
            :else (t/format "MMM d, yyyy, h:mm a" t)))
         input))

     (number? input)
     (case (keyword unit)
       :hour-of-day  (str (cond (zero? input) "12" (<= input 12) input :else (- input 12))
                          " "
                          (if (<= input 11) "AM" "PM"))
       ;; some drivers return the week as a decimal, such as 52.0
       :week-of-year (str (if (== input (long input)) (long input) input))
       (or
        (format-extraction-unit time-config
                                (common/number->timestamp input (assoc time-config :unit unit))
                                unit
                                format-options)
        (str input)))

     (instance? java.time.temporal.TemporalAccessor input)
     (let [input ^java.time.temporal.TemporalAccessor input]
       (or (format-extraction-unit time-config input unit format-options)
           (cond
             ;; no hour, must be date
             (not (.isSupported input (t/field :hour-of-day)))
             (t/format "MMM d, yyyy" input)

             ;; no day, must be time
             (not (.isSupported input (t/field :day-of-month)))
             (t/format "h:mm a" input)

             :else ;; otherwise both date and time
             (t/format "MMM d, yyyy, h:mm a" input))
           (str input))))))

(defn parse-unit
  "Parse a unit of time/date, e.g., 'Wed' or 'August' or '14'."
  ([str unit]
   (parse-unit str unit nil))
  ([str unit locale]
   (if (= unit :week-of-year)
     ;; A week number stands for itself, since `format-unit` numbers weeks by `:start-of-week`, not the locale.
     (parse-long str)
     (some-> unit
             unit-formats
             t/formatter
             (cond-> #_formatter
              locale (.withLocale (i18n/locale locale)))
             (.parse str)))))

(defn format-diff
  "Formats a time difference between two temporal values.
   Drops redundant information."
  [temporal-value-1 temporal-value-2]
  ;; This is a placeholder, not the instance's real setting.
  ;; Formatting a diff never resolves a week-based unit, but format-unit's schema still requires a full
  ;; time-config map.
  (let [time-config  {:start-of-week :sunday}
        default-format #(str (format-unit time-config temporal-value-1 nil)
                             " – "
                             (format-unit time-config temporal-value-2 nil))]
    (cond
      (some (complement string?) [temporal-value-1 temporal-value-2])
      (default-format)

      (= temporal-value-1 temporal-value-2)
      (format-unit time-config temporal-value-1 nil)

      (and (common/matches-time? temporal-value-1)
           (common/matches-time? temporal-value-2))
      (default-format)

      (and (common/matches-date-time? temporal-value-1)
           (common/matches-date-time? temporal-value-2))
      (let [lhs (coerce-local-date-time temporal-value-1)
            rhs (coerce-local-date-time temporal-value-2)
            year-matches? (= (t/year lhs) (t/year rhs))
            month-matches? (= (t/month lhs) (t/month rhs))
            day-matches? (= (t/day-of-month lhs) (t/day-of-month rhs))
            hour-matches? (= (t/format "H" lhs) (t/format "H" rhs))
            [lhs-fmt rhs-fmt] (cond
                                (and year-matches? month-matches? day-matches? hour-matches?)
                                ["MMM d, yyyy, h:mm a " " h:mm a"]

                                (and year-matches? month-matches? day-matches?)
                                ["MMM d, yyyy, h:mm a " " h:mm a"]

                                year-matches?
                                ["MMM d, h:mm a " " MMM d, yyyy, h:mm a"])]
        (if lhs-fmt
          (str (t/format lhs-fmt lhs) "–" (t/format rhs-fmt rhs))
          (default-format)))

      (and (common/matches-date? temporal-value-1)
           (common/matches-date? temporal-value-2))
      (let [lhs (t/local-date temporal-value-1)
            rhs (t/local-date temporal-value-2)
            year-matches? (= (t/year lhs) (t/year rhs))
            month-matches? (= (t/month lhs) (t/month rhs))
            [lhs-fmt rhs-fmt] (cond
                                (and year-matches? month-matches?)
                                ["MMM d" "d, yyyy"]

                                year-matches?
                                ["MMM d " " MMM d, yyyy"])]
        (if lhs-fmt
          (str (t/format lhs-fmt lhs) "–" (t/format rhs-fmt rhs))
          (default-format)))

      :else
      (default-format))))

(defn format-relative-date-range
  "Given a `n` `unit` time interval and the current date, return a string representing the date-time range.
   When `n` is zero, return the current unit whether or not `:include-current` is true.
   Provide an `offset-n` and `offset-unit` time interval to change the date used relative to the current date.
   `options` is a map and supports `:include-current` to include the current given unit of time in the range."
  ([time-config n unit offset-n offset-unit options]
   (format-relative-date-range time-config (now) n unit offset-n offset-unit options))
  ([time-config t n unit offset-n offset-unit {:keys [include-current] :as options}]
   (let [offset-now (cond-> t
                      (neg? n) (apply-offset n unit)
                      (and (pos? n) (not include-current)) (apply-offset 1 unit)
                      (and offset-n offset-unit) (apply-offset offset-n offset-unit))
         pos-n (max 1 (cond-> (abs n)
                        include-current inc))
         date-ranges (map (if (#{:hour :minute} unit)
                            #(t/format "yyyy-MM-dd'T'HH:mm" (t/local-date-time %))
                            #(str (t/local-date %)))
                          (common/to-range offset-now
                                           (merge time-config
                                                  options
                                                  {:unit        unit
                                                   :n           pos-n
                                                   :offset-n    offset-n
                                                   :offset-unit offset-unit})))]
     (apply format-diff date-ranges))))

(defn truncate
  "Clojure implementation of [[metabase.util.time/truncate]]; basically the same as [[u.date/truncate]] but also
  handles ISO-8601 strings."
  [time-config t unit]
  (let [unit (keyword unit)]
    (if (string? t)
      (str (truncate time-config (u.date/parse t) unit))
      (u.date/truncate time-config t unit))))

(defn add
  "Clojure implementation of [[metabase.util.time/add]]; basically the same as [[u.date/add]] but also handles
  ISO-8601 strings."
  [t unit amount]
  (if (string? t)
    (str (add (u.date/parse t) unit amount))
    (u.date/add t unit amount)))

(defn format-for-base-type
  "Clojure implementation of [[metabase.util.time/format-for-base-type]]; format a temporal value as an ISO-8601
  string appropriate for a value of the given `base-type`, e.g. a `:type/Time` gets formatted as a `HH:mm:ss.SSS`
  string."
  [t base-type]
  (if (string? t)
    t
    (let [format (condp #(isa? %2 %1) base-type
                   :type/TimeWithTZ     "HH:mm:ss.SSSZ"
                   :type/Time           "HH:mm:ss.SSS"
                   :type/DateTimeWithTZ "yyyy-MM-dd'T'HH:mm:ss.SSSZ"
                   :type/DateTime       "yyyy-MM-dd'T'HH:mm:ss.SSS"
                   :type/Date           "yyyy-MM-dd")]
      (t/format format t))))

(defn format-date-for-filter
  "Format a value as a date or datetime string for filter clauses.
   See CLJS implementation for full behavior - this JVM version just formats."
  [t with-time?]
  (if (string? t)
    t
    (let [format (if with-time?
                   "yyyy-MM-dd'T'HH:mm:ss"
                   "yyyy-MM-dd")]
      (t/format format t))))

(defn extract
  "Extract a field such as `:minute-of-hour` from a temporal value `t`.
  Week-of-year numbers match how queries group `:week-of-year`, whatever the locale."
  [time-config t unit]
  (if (= unit :week-of-year)
    (week-of-year time-config t)
    (u.date/extract time-config t unit)))
