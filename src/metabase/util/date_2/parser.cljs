(ns metabase.util.date-2.parser
  "The parser of temporal literals for ClojureScript: what `metabase.util.date-2.parse` is on the JVM. A ClojureScript
  namespace cannot have that name, because it is also the name of the var [[metabase.util.date-2/parse]]. The values
  are those of js-joda: see [[metabase.util.js-joda]].

  The formatter is the one of the JVM namespace, built with the same calls. Two things differ, because js-joda is a
  port of an older `java.time`:

  - js-joda reads an offset only as `+HH:MM`, with optional seconds, or `Z`. The JVM also reads `+HH`, and [[parse]]
    does too.

  - js-joda matches a zone ID against a list of every zone, and `Intl`, where the rules of a zone come from, has no
    such list. So the formatter here ends before the zone ID. It reads as much of a text as it can, as on the JVM,
    and [[parse]] takes what it leaves for the zone ID."
  (:require
   ["@js-joda/core" :refer [ChronoField DateTimeFormatter DateTimeFormatterBuilder Instant LocalDateTime LocalTime
                            OffsetDateTime OffsetTime ParsePosition SignStyle TemporalQueries ZonedDateTime
                            ZoneOffset]]
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.util.js-joda :as u.js-joda]
   [metabase.util.malli :as mu]))

(defn- normalize
  "`s` with the offset that ends it written with a colon, as the JVM namespace rewrites a text before it parses it:
  `+0530` as `+05:30`, and `+05` after a time with minutes as `+05:00`."
  [s]
  (-> s
      (str/replace #"([+-][0-2]\d)([0-5]\d)$" "$1:$2")
      (str/replace #"([0-2]\d:[0-5]\d(?::[0-5]\d(?:\.\d{1,9})?)?[+-][0-2]\d$)" "$1:00")))

(def ^:private ^js date-formatter
  (-> (DateTimeFormatterBuilder.)
      (.appendValue (.-YEAR ChronoField) 4 10 (.-EXCEEDS_PAD SignStyle))
      (.optionalStart)
      (.appendLiteral "-")
      (.appendValue (.-MONTH_OF_YEAR ChronoField) 2)
      (.optionalStart)
      (.appendLiteral "-")
      (.appendValue (.-DAY_OF_MONTH ChronoField) 2)
      (.optionalEnd)
      (.optionalEnd)
      (.parseDefaulting (.-MONTH_OF_YEAR ChronoField) 1)
      (.parseDefaulting (.-DAY_OF_MONTH ChronoField) 1)
      (.toFormatter)))

(def ^:private ^js time-formatter
  (-> (DateTimeFormatterBuilder.)
      (.appendValue (.-HOUR_OF_DAY ChronoField) 2)
      (.optionalStart)
      (.appendLiteral ":")
      (.appendValue (.-MINUTE_OF_HOUR ChronoField) 2)
      (.optionalStart)
      (.appendLiteral ":")
      (.appendValue (.-SECOND_OF_MINUTE ChronoField) 2)
      (.optionalStart)
      (.appendFraction (.-NANO_OF_SECOND ChronoField) 0 9 true)
      (.optionalEnd)
      (.optionalEnd)
      (.optionalEnd)
      (.parseDefaulting (.-MINUTE_OF_HOUR ChronoField) 0)
      (.parseDefaulting (.-SECOND_OF_MINUTE ChronoField) 0)
      (.parseDefaulting (.-NANO_OF_SECOND ChronoField) 0)
      (.toFormatter)))

(def ^:private ^js formatter
  "The formatter of the JVM namespace, up to its zone ID: an optional date, an optional `T`, an optional space, an
  optional time, an optional space and an optional offset, in any case."
  (-> (DateTimeFormatterBuilder.)
      (.parseCaseInsensitive)
      (.optionalStart)
      (.append date-formatter)
      (.optionalEnd)
      (.optionalStart)
      (.appendLiteral "T")
      (.optionalEnd)
      (.optionalStart)
      (.appendLiteral " ")
      (.optionalEnd)
      (.optionalStart)
      (.append time-formatter)
      (.optionalEnd)
      (.optionalStart)
      (.appendLiteral " ")
      (.optionalEnd)
      (.optionalStart)
      (.appendOffsetId)
      (.optionalEnd)
      (.toFormatter)))

(def ^:private utc-zone-region (t/zone-id "UTC"))

(mu/defn- formatter-end :- nat-int?
  "How much of `s` [[formatter]] reads: the index of the first character that it does not read. It reads each of its
  parts when the part is there, and never gives one back to read the rest another way, as on the JVM."
  [s :- :string]
  (let [position (ParsePosition. 0)]
    (.parseUnresolved formatter s position)
    (.getIndex position)))

(mu/defn- with-minutes-in-hour-offset :- :string
  "`s` with `:00` after an offset of hours alone, such as `+05`, when that offset is where [[formatter]] stops
  reading `s`: the JVM reads such an offset, and js-joda does not."
  [s :- :string]
  (let [end (formatter-end s)]
    (if (re-find #"^[+-]\d{2}(?![\d:])" (subs s end))
      (str (subs s 0 (+ end 3)) ":00" (subs s (+ end 3)))
      s)))

(mu/defn- standard-offset :- [:fn {:error/message "a js-joda ZoneOffset"} #(instance? ZoneOffset %)]
  "The offset of `zone` without daylight saving time in the current year, for a time that has no date to take the
  offset of."
  [^js zone :- ::u.js-joda/zone-id]
  (.standardOffset (.rules zone) (.now Instant)))

(mu/defn- temporal :- ::u.js-joda/temporal
  "The value of the type that the JVM namespace makes from what a text has: `fields`, which [[formatter]] read, and
  `parsed-zone`, the zone that followed them, if any. `s` is the text, for the error."
  [s           :- :string
   ^js fields  :- [:fn {:error/message "a js-joda TemporalAccessor"} some?]
   parsed-zone :- [:maybe ::u.js-joda/zone-id]]
  (let [date        (.query fields (.localDate TemporalQueries))
        time-of-day (.query fields (.localTime TemporalQueries))
        ^js offset  (.query fields (.offset TemporalQueries))
        ;; a text with the offset of UTC is in the zone UTC
        zone-id     (or parsed-zone
                        (when (some-> offset (.equals (.-UTC ZoneOffset)))
                          utc-zone-region))
        midnight    (.-MIDNIGHT LocalTime)]
    (cond
      (and zone-id date time-of-day) (.of ZonedDateTime date time-of-day zone-id)
      (and offset date time-of-day)  (.of OffsetDateTime date time-of-day offset)
      (and date time-of-day)         (.of LocalDateTime date time-of-day)
      (and zone-id date)             (.of ZonedDateTime date midnight zone-id)
      (and offset date)              (.of OffsetDateTime date midnight offset)
      date                           date
      (and zone-id time-of-day)      (.of OffsetTime time-of-day (or offset (standard-offset zone-id)))
      (and offset time-of-day)       (.of OffsetTime time-of-day offset)
      time-of-day                    time-of-day
      :else                          (throw (ex-info (str "Don't know how to parse " (pr-str s)) {:s s})))))

(def ^:private zone-id-pattern
  "A zone ID, with or without square brackets around it: a region such as `America/New_York`; `UTC`, `GMT` or `UT`,
  with or without an offset; or an offset alone. The offset is hours, with optional minutes and seconds, such as
  `+05`, `+05:30` and `+05:30:15`."
  #"(?i)\[?([a-z][a-z0-9~/._+-]*(?::\d{2}){0,2}|[+-]\d{2}(?::\d{2}){0,2})\]?")

(mu/defn- named-zone :- ::u.js-joda/zone-id
  "The zone with the ID `zone-text`, which can be in any case. Throws when there is no such zone."
  [zone-text :- :string]
  (let [[_ prefix offset] (re-matches #"(?i)(UTC|GMT|UT)?([+-].*)?" zone-text)]
    ;; js-joda reads an offset in more forms than the JVM reads in a zone ID, such as `UTC+5` and `+0530`
    (when (and offset (not (re-matches #"[+-]\d{2}(?::\d{2}){0,2}" offset)))
      (throw (ex-info (str "Invalid offset in the zone ID " (pr-str zone-text)) {:zone-id zone-text})))
    ;; js-joda knows `UTC`, `GMT` and `UT` in upper case only
    (t/zone-id (if prefix
                 (str (str/upper-case prefix) offset)
                 zone-text))))

(mu/defn- parse-iso-instant :- [:maybe ::u.js-joda/temporal]
  "`s` as a `ZonedDateTime` in UTC when it is an ISO-8601 instant with seconds, such as `2024-01-01T00:00:00Z`, and
  nil otherwise. The JVM namespace tries this first, for speed."
  [s :- :string]
  (when (and (<= (count "1970-01-01T00:00:00Z") (count s) (count "1970-01-01T00:00:00.000Z"))
             (str/ends-with? s "Z"))
    (try
      (.atZone (.from Instant (.parse (.-ISO_INSTANT DateTimeFormatter) s)) utc-zone-region)
      (catch :default _
        nil))))

(mu/defn- parse-normalized :- ::u.js-joda/temporal
  "The value of `s`, a text that [[normalize]] has rewritten: what [[formatter]] reads of it, in the zone whose ID
  is the rest of it, if there is a rest. Throws when `s` is not a date or a time, or when the rest is not the ID of
  a zone."
  [s :- :string]
  (let [s         (with-minutes-in-hour-offset s)
        end       (formatter-end s)
        zone-text (when (< end (count s))
                    (or (second (re-matches zone-id-pattern (subs s end)))
                        (throw (ex-info (str "Unparsed text at index " end) {:s s, :index end}))))]
    (temporal s (.parse formatter (subs s 0 end)) (some-> zone-text named-zone))))

(mu/defn parse :- [:maybe ::u.js-joda/temporal]
  "Parse `s`, a date, a time or a date and time as text, into a js-joda value of the type that the JVM namespace
  gives for it: a `LocalDate`, a `LocalTime`, a `LocalDateTime`, an `OffsetTime`, an `OffsetDateTime` or a
  `ZonedDateTime`. Returns nil for a blank string, and throws for any other text that is none of those."
  [s :- [:maybe :string]]
  (when-not (str/blank? s)
    (or (parse-iso-instant s)
        (let [s (normalize s)]
          (try
            (parse-normalized s)
            (catch :default e
              (throw (ex-info (str "Text " (pr-str s) " could not be parsed as a date or a time.") {:s s} e))))))))
