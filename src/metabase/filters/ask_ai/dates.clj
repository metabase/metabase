(ns metabase.filters.ask-ai.dates
  "Ask AI's operators for date and date-time columns, and the clauses of their filters.

  The filter bar offers a date column shortcuts and date pickers, whose values are not strings, so the model gets
  these operators instead. Each one is one of the date filters that Lib builds, written as a name and value strings.
  Every clause comes from Lib's date filter builders, so the bar reads it back as a date pill."
  (:require
   [java-time.api :as t]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(def operators
  "The date operators, in the order of the prompt."
  ["previous" "next" "current" "more-than-ago" "less-than-ago" "on" "before" "after" "on-or-before" "on-or-after"
   "between" "is-null" "not-null"])

(mu/defn value-kind :- [:enum :amount-unit :unit :single :range :none]
  "How many values the date `operator` takes: `:amount-unit` (a whole number and a unit), `:unit`, `:single`,
  `:range` (two, the start first) or `:none`."
  [operator :- :string]
  (case operator
    ("previous" "next" "more-than-ago" "less-than-ago")  :amount-unit
    "current"                                            :unit
    ("on" "before" "after" "on-or-before" "on-or-after") :single
    "between"                                            :range
    ("is-null" "not-null")                               :none))

(def ^:private date-units
  {"day" :day, "week" :week, "month" :month, "quarter" :quarter, "year" :year})

(def ^:private time-units
  {"minute" :minute, "hour" :hour})

(defn- unit
  "The Lib unit named `s`, or nil when it is not a unit for a column of `kind`: minutes and hours only for `:datetime`."
  [kind s]
  (or (date-units s)
      (when (= :datetime kind) (time-units s))))

(defn- amount
  "`s` as a positive whole number, or nil."
  [s]
  (when-let [n (parse-long s)]
    (when (pos? n) n)))

(defn- date-value
  "`s` as a `LocalDate`, or, for a `:datetime` column, also as a `LocalDateTime`; nil when it doesn't parse."
  [kind s]
  (or (try (t/local-date s) (catch Exception _ nil))
      (when (= :datetime kind)
        (try (t/local-date-time s) (catch Exception _ nil)))))

(defn- ago
  "`n` units of `unit-key` before `now`: a `LocalDate` for a unit of a day or longer, a `LocalDateTime` for minutes
  and hours."
  [now n unit-key]
  (case unit-key
    :minute  (t/local-date-time (t/minus now (t/minutes n)))
    :hour    (t/local-date-time (t/minus now (t/hours n)))
    :day     (t/minus (t/local-date now) (t/days n))
    :week    (t/minus (t/local-date now) (t/weeks n))
    :month   (t/minus (t/local-date now) (t/months n))
    :quarter (t/minus (t/local-date now) (t/months (* 3 n)))
    :year    (t/minus (t/local-date now) (t/years n))))

(defn- has-time?
  [date]
  (instance? java.time.LocalDateTime date))

(defn- one-step
  "The smallest step between two values of a date filter: a day for a `LocalDate`, a minute for a `LocalDateTime`."
  [date]
  (if (has-time? date) (t/minutes 1) (t/days 1)))

(defn- range-values
  "The start and the end of a range, both with a time when one of them has a time: a start date begins at 00:00, and an
  end date ends at 23:59."
  [[start end :as dates]]
  (if (some has-time? dates)
    [(if (has-time? start) start (t/local-date-time start (t/local-time 0 0)))
     (if (has-time? end) end (t/local-date-time end (t/local-time 23 59)))]
    dates))

(defn- specific
  [operator column values]
  (let [with-time? (boolean (some has-time? values))]
    (lib/specific-date-filter-clause operator column values with-time?)))

(defn- unchecked-clause
  "[[clause]], but it throws when a date or an amount is out of range for `java.time`."
  [column kind operator values now]
  (let [[amount-str unit-str] values]
    (case operator
      ("previous" "next")
      (let [n (amount amount-str), u (unit kind unit-str)]
        (when (and n u)
          (lib/relative-date-filter-clause column (if (= "previous" operator) (- n) n) u nil nil nil)))

      "current"
      (when-let [u (unit kind (first values))]
        (lib/relative-date-filter-clause column 0 u nil nil nil))

      ;; a fixed date, so the filter of a saved question doesn't move with today: see the TODO below
      ("more-than-ago" "less-than-ago")
      (let [n (amount amount-str), u (unit kind unit-str)]
        (when (and n u)
          (specific (if (= "more-than-ago" operator) :< :>) column [(ago now n u)])))

      ("on" "before" "after")
      (when-let [date (date-value kind (first values))]
        (specific (case operator "on" := "before" :< "after" :>) column [date]))

      "between"
      (let [dates (mapv #(date-value kind %) values)]
        (when (every? some? dates)
          (specific :between column (range-values dates))))

      ;; Lib's specific date filters have no `<=` or `>=`, and the bar can't read a plain `<=` or `>=` clause back as a
      ;; date pill. So the date moves by one step, and the pill for "since January 15" says "after January 14".
      ;; TODO (Bartosz 2026-12-22) -- consider two more kinds of date filters in Lib that the bar can show as date
      ;; pills: inclusive ones, so that the pill can show the date of the request, and open-ended relative ones, so that
      ;; "more than 30 days ago" moves with today.
      ("on-or-before" "on-or-after")
      (when-let [date (date-value kind (first values))]
        (if (= "on-or-before" operator)
          (specific :< column [(t/plus date (one-step date))])
          (specific :> column [(t/minus date (one-step date))])))

      ("is-null" "not-null")
      (lib/exclude-date-filter-clause (keyword operator) column nil []))))

(mu/defn clause :- [:maybe ::lib.schema.expression/boolean]
  "The filter clause of the date `operator` with the string `values` on `column`, a column of `kind` `:date` or
  `:datetime`, or nil when the values don't fit the operator or are out of range for a date. `now` is the current
  `ZonedDateTime` in the zone the query runs in: `more-than-ago` and `less-than-ago` become `before` and `after` a date
  counted back from it. `on-or-before` and `on-or-after` become `before` the next and `after` the previous day, or
  minute for a value with a time. When only one value of a `between` has a time, the other one covers its whole day."
  [column   :- ::lib.schema.metadata/column
   kind     :- [:enum :date :datetime]
   operator :- :string
   values   :- [:sequential :string]
   now      :- (ms/InstanceOfClass java.time.ZonedDateTime)]
  (try
    (unchecked-clause column kind operator values now)
    (catch java.time.DateTimeException _ nil)
    (catch ArithmeticException _ nil)))
