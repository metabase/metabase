(ns metabase.util.date-2
  "A ClojureScript shim of the JVM namespace `metabase.util.date-2`, for code that both platforms compile. It has only
  the functions that compiling a query uses, each for the arguments that are documented here. The values are those of
  js-joda, the JavaScript port of `java.time`: see [[metabase.util.js-joda]]. The JVM never loads this file."
  (:refer-clojure :exclude [format range])
  (:require
   ["@js-joda/core" :refer [ChronoUnit DateTimeFormatter DayOfWeek Instant LocalDate LocalDateTime LocalTime
                            OffsetDateTime OffsetTime TemporalAdjusters ZonedDateTime]]
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.util.date-2.parser :as u.date.parser]
   [metabase.util.js-joda :as u.js-joda]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(mu/defn parse :- [:maybe ::u.js-joda/temporal]
  "With one arg, parse a temporal literal into a value of the corresponding js-joda class, such as `LocalDate` or
  `OffsetDateTime`. With a second arg, a date or a date and time that does not say its timezone is in
  `default-timezone-id`, and the result is a `ZonedDateTime`. A time alone stays as it is."
  ([s :- [:maybe :string]]
   (u.date.parser/parse s))

  ([s                   :- [:maybe :string]
    default-timezone-id :- [:maybe :string]]
   (let [result (parse s)]
     (cond
       (not default-timezone-id)        result
       (instance? LocalDateTime result) (t/zoned-date-time result (t/zone-id default-timezone-id))
       (instance? LocalDate result)     (t/zoned-date-time result (t/local-time 0) (t/zone-id default-timezone-id))
       :else                            result))))

(def ^:private iso-8601-formatters
  "The ISO-8601 formatter for each class, in the order of the JVM namespace."
  [[Instant        (.-ISO_OFFSET_DATE_TIME DateTimeFormatter)]
   [LocalDate      (.-ISO_LOCAL_DATE DateTimeFormatter)]
   [LocalTime      (.-ISO_LOCAL_TIME DateTimeFormatter)]
   [LocalDateTime  (.-ISO_LOCAL_DATE_TIME DateTimeFormatter)]
   [OffsetTime     (.-ISO_OFFSET_TIME DateTimeFormatter)]
   [OffsetDateTime (.-ISO_OFFSET_DATE_TIME DateTimeFormatter)]
   [ZonedDateTime  (.-ISO_OFFSET_DATE_TIME DateTimeFormatter)]])

(mu/defn- format-with :- :string
  "Format `temporal` with `formatter`. An `Instant` is formatted as its date and time in UTC."
  [^js formatter :- [:fn {:error/message "a js-joda DateTimeFormatter"} #(instance? DateTimeFormatter %)]
   ^js temporal  :- ::u.js-joda/temporal]
  (if (instance? Instant temporal)
    (recur formatter (t/zoned-date-time temporal (t/zone-id "UTC")))
    (.format temporal formatter)))

(mu/defn format :- [:maybe :string]
  "Format the temporal value `temporal`. With one arg, as an ISO-8601 string of the form for its type: a `LocalDate`
  as year-month-day, and an `Instant` or a `ZonedDateTime` as a date and time with an offset. Returns nil for nil.

  With two, as `pattern` says, which is a pattern of `java.time.format.DateTimeFormatter`, such as
  `\"yyyy-MM-dd HH:mm:ss.SSS\"`. A pattern that writes text, such as the name of a month, throws: js-joda has such
  text in another package. The JVM function also takes the name of a predefined formatter, a formatter, and a locale.
  This one does not."
  ([temporal :- [:maybe ::u.js-joda/temporal]]
   (when temporal
     (format-with (some (fn [[temporal-class formatter]]
                          (when (instance? temporal-class temporal)
                            formatter))
                        iso-8601-formatters)
                  temporal)))

  ([pattern  :- :string
    temporal :- ::u.js-joda/temporal]
   (format-with (.ofPattern DateTimeFormatter pattern) temporal)))

(mu/defn format-sql :- :string
  "Format the temporal value `temporal` as a SQL-style literal string (for most SQL databases). This is the same as
  ISO-8601 but uses a space rather than a `T` to separate the date and time components."
  [temporal :- ::u.js-joda/temporal]
  (str/replace-first (format temporal) #"(\d{2})T(\d{2})" "$1 $2"))

(def add-units
  "A list of units that can be added to a temporal value."
  #{:millisecond :second :minute :hour :day :week :month :quarter :year})

(mr/def ::add-unit
  "A unit that [[add]] takes."
  (into [:enum] add-units))

(mr/def ::time-config
  "The time settings that [[truncate]] and [[range]] take: the day that a week starts on."
  ;; Mirrors :metabase.lib.schema.common/time-config, duplicated because util can't depend on lib.
  [:map
   {:closed true}
   [:start-of-week [:enum :monday :tuesday :wednesday :thursday :friday :saturday :sunday]]])

(mu/defn add :- ::u.js-joda/temporal
  "Return a temporal value relative to the temporal value `temporal` by adding (or subtracting) a number of units.
  The returned value is of the same class as `temporal`. Throws when the class has no such unit: a `LocalDate` has no
  hours.

  The JVM function also has an arity without a temporal value, for the current moment. This one does not."
  [^js temporal :- ::u.js-joda/temporal
   unit         :- ::add-unit
   amount       :- :int]
  (if (zero? amount)
    temporal
    (let [[multiplier chrono-unit] (case unit
                                     :millisecond [1 (.-MILLIS ChronoUnit)]
                                     :second      [1 (.-SECONDS ChronoUnit)]
                                     :minute      [1 (.-MINUTES ChronoUnit)]
                                     :hour        [1 (.-HOURS ChronoUnit)]
                                     :day         [1 (.-DAYS ChronoUnit)]
                                     :week        [7 (.-DAYS ChronoUnit)]
                                     :month       [1 (.-MONTHS ChronoUnit)]
                                     :quarter     [3 (.-MONTHS ChronoUnit)]
                                     :year        [1 (.-YEARS ChronoUnit)])]
      (.plus temporal (* amount multiplier) chrono-unit))))

(def ^:private day-of-week
  {:monday    (.-MONDAY DayOfWeek)
   :tuesday   (.-TUESDAY DayOfWeek)
   :wednesday (.-WEDNESDAY DayOfWeek)
   :thursday  (.-THURSDAY DayOfWeek)
   :friday    (.-FRIDAY DayOfWeek)
   :saturday  (.-SATURDAY DayOfWeek)
   :sunday    (.-SUNDAY DayOfWeek)})

(mu/defn- truncate-to :- ::u.js-joda/temporal
  "`temporal` with every field smaller than `chrono-unit` set to zero. A `LocalDate` has no such field for a unit of
  a day or less, and is returned as it is."
  [^js temporal :- ::u.js-joda/temporal
   chrono-unit  :- [:fn {:error/message "a js-joda ChronoUnit"} some?]]
  (if (instance? LocalDate temporal)
    temporal
    (.truncatedTo temporal chrono-unit)))

(mu/defn- first-day-of-quarter :- ::u.js-joda/temporal
  "The first day of the quarter of `temporal`, as a `LocalDate`. Throws when `temporal` has no date."
  [^js temporal :- ::u.js-joda/temporal]
  (let [date (t/local-date temporal)]
    (.of LocalDate (.year ^js date) (inc (* 3 (quot (dec (.monthValue ^js date)) 3))) 1)))

(def truncate-units
  "Valid date truncation units"
  #{:millisecond :second :minute :hour :day :week :month :quarter :year})

(mu/defn truncate :- ::u.js-joda/temporal
  "Truncate the temporal value `temporal` to the beginning of `unit`, e.g. `:hour` or `:day`. Not all truncation units
  are supported on all classes: you can't truncate a `LocalTime` to `:month`, for obvious reasons. `time-config`
  controls the beginning of a week."
  [{:keys [start-of-week]} :- ::time-config
   ^js temporal            :- ::u.js-joda/temporal
   unit                    :- (into [:enum] truncate-units)]
  (let [days (.-DAYS ChronoUnit)]
    (case unit
      :default     temporal
      :millisecond (truncate-to temporal (.-MILLIS ChronoUnit))
      :second      (truncate-to temporal (.-SECONDS ChronoUnit))
      :minute      (truncate-to temporal (.-MINUTES ChronoUnit))
      :hour        (truncate-to temporal (.-HOURS ChronoUnit))
      :day         (truncate-to temporal days)
      :week        (-> (.with temporal (.previousOrSame TemporalAdjusters (day-of-week start-of-week)))
                       (truncate-to days))
      :month       (-> (.with temporal (.firstDayOfMonth TemporalAdjusters))
                       (truncate-to days))
      :quarter     (-> (.with temporal (first-day-of-quarter temporal))
                       (truncate-to days))
      :year        (-> (.with temporal (.firstDayOfYear TemporalAdjusters))
                       (truncate-to days)))))

(mu/defn range :- [:map
                   [:start ::u.js-joda/temporal]
                   [:end   ::u.js-joda/temporal]]
  "Get a start (by default, inclusive) and end (by default, exclusive) pair of instants for a `unit` span of time
  containing `temporal`. e.g.

    (range {:start-of-week :sunday} (parse \"2019-11-01T15:29:00Z\") :week)
    ->
    {:start #t \"2019-10-27T00:00Z[UTC]\"
     :end   #t \"2019-11-03T00:00Z[UTC]\"}

  `time-config` controls the beginning of a week."
  ([time-config :- ::time-config
    temporal    :- ::u.js-joda/temporal
    unit        :- ::add-unit]
   (range time-config temporal unit nil))

  ([time-config :- ::time-config
    temporal    :- ::u.js-joda/temporal
    unit        :- ::add-unit
    {:keys [start end resolution]
     :or   {start      :inclusive
            end        :exclusive
            resolution :millisecond}}
    :- [:maybe [:map {:closed true}
                [:start      {:optional true} [:enum :inclusive :exclusive]]
                [:end        {:optional true} [:enum :inclusive :exclusive]]
                [:resolution {:optional true} ::add-unit]]]]
   (let [truncated (truncate time-config temporal unit)]
     {:start (case start
               :inclusive truncated
               :exclusive (add truncated resolution -1))
      :end   (case end
               :inclusive (add (add truncated unit 1) resolution -1)
               :exclusive (add truncated unit 1))})))
