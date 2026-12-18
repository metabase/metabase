(ns java-time.api
  "A ClojureScript shim of `java-time.api`, the JVM library that wraps `java.time`, so that code that both platforms
  compile calls the same constructor functions on both. The values are those of js-joda, a JavaScript port of
  `java.time` with the same classes. The JVM never loads this file: it loads the library.

  It has only the functions that compiling a query uses, each with only the arguments that are documented here. A
  call with other arguments throws."
  (:require
   ["@js-joda/core" :refer [Instant LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime ZoneId
                            ZoneOffset]]
   [metabase.util.js-joda :as u.js-joda]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(mr/def ::argument
  "What a constructor function converts to its type: a string, a number or a js-joda value."
  [:or :string :int ::u.js-joda/temporal ::u.js-joda/zone-id])

(mu/defn- unsupported :- [:fn {:error/message "an ExceptionInfo"} ex-data]
  "The error for a call of constructor function `function-name` with arguments that this shim does not convert."
  [function-name :- :string
   arguments     :- [:sequential ::argument]]
  (ex-info (str "The ClojureScript shim of java-time.api/" function-name " does not take " (pr-str arguments) ".")
           {:arguments arguments}))

(mu/defn zone-id :- ::u.js-joda/zone-id
  "The zone with the ID `id`, such as `\"UTC\"`, `\"America/New_York\"` or `\"+05:30\"`, or `id` itself when it is
  a zone already. Throws when there is no such zone. `\"SYSTEM\"` is none: js-joda takes that ID for the zone of the
  machine, and `java.time` has no such ID."
  [id :- [:or :string ::u.js-joda/zone-id]]
  (when (= id "SYSTEM")
    (throw (ex-info "Unknown time-zone ID: SYSTEM" {:zone-id id})))
  (if (string? id)
    (.of ZoneId id)
    id))

(mu/defn zone-offset :- ::u.js-joda/zone-id
  "The offset of `hours` hours from UTC."
  [hours :- :int]
  (.ofHours ZoneOffset hours))

(mu/defn instant :- ::u.js-joda/temporal
  "With no argument, the current moment. With one, the moment that it is: an ISO-8601 string such as
  `\"2024-01-01T00:00:00Z\"`, an `Instant`, an `OffsetDateTime` or a `ZonedDateTime`."
  ([]
   (.now Instant))

  ([^js x :- ::argument]
   (cond
     (string? x)                  (.parse Instant x)
     (instance? Instant x)        x
     (instance? OffsetDateTime x) (.toInstant x)
     (instance? ZonedDateTime x)  (.toInstant x)
     :else                        (throw (unsupported "instant" [x])))))

(mu/defn local-date :- ::u.js-joda/temporal
  "The date of `x`: an ISO-8601 string such as `\"2024-01-01\"`, or a `LocalDate`, a `LocalDateTime`, an
  `OffsetDateTime` or a `ZonedDateTime`."
  [^js x :- ::argument]
  (cond
    (string? x)                  (.parse LocalDate x)
    (instance? LocalDate x)      x
    (instance? LocalDateTime x)  (.toLocalDate x)
    (instance? OffsetDateTime x) (.toLocalDate x)
    (instance? ZonedDateTime x)  (.toLocalDate x)
    :else                        (throw (unsupported "local-date" [x]))))

(mu/defn local-time :- ::u.js-joda/temporal
  "The time of `x`: an ISO-8601 string such as `\"10:30\"`, an hour of the day as a number, or a `LocalTime`, an
  `OffsetTime`, a `LocalDateTime`, an `OffsetDateTime` or a `ZonedDateTime`."
  [^js x :- ::argument]
  (cond
    (string? x)                  (.parse LocalTime x)
    (int? x)                     (.of LocalTime x 0)
    (instance? LocalTime x)      x
    (instance? OffsetTime x)     (.toLocalTime x)
    (instance? LocalDateTime x)  (.toLocalTime x)
    (instance? OffsetDateTime x) (.toLocalTime x)
    (instance? ZonedDateTime x)  (.toLocalTime x)
    :else                        (throw (unsupported "local-time" [x]))))

(mu/defn local-date-time :- ::u.js-joda/temporal
  "With one argument, its date and time: an ISO-8601 string such as `\"2024-01-01T10:30\"`, or a `LocalDateTime`, an
  `OffsetDateTime` or a `ZonedDateTime`. With two, the `LocalDate` `date` at the `LocalTime` `time-of-day`."
  ([^js x :- ::argument]
   (cond
     (string? x)                  (.parse LocalDateTime x)
     (instance? LocalDateTime x)  x
     (instance? OffsetDateTime x) (.toLocalDateTime x)
     (instance? ZonedDateTime x)  (.toLocalDateTime x)
     :else                        (throw (unsupported "local-date-time" [x]))))

  ([date        :- ::u.js-joda/temporal
    time-of-day :- ::u.js-joda/temporal]
   (when-not (and (instance? LocalDate date) (instance? LocalTime time-of-day))
     (throw (unsupported "local-date-time" [date time-of-day])))
   (.of LocalDateTime date time-of-day)))

(mu/defn zoned-date-time :- ::u.js-joda/temporal
  "With one argument, `x` itself, which is a `ZonedDateTime`. With two, the `LocalDateTime` or the `Instant` `x` in
  `zone`. With three, the `LocalDate` `date` at the `LocalTime` `time-of-day` in `zone`.

  A local date-time that the zone skips moves forward by the length of the gap, and one that the zone has twice gets
  the earlier offset, as in `java.time`."
  ([x :- ::argument]
   (when-not (instance? ZonedDateTime x)
     (throw (unsupported "zoned-date-time" [x])))
   x)

  ([x    :- ::u.js-joda/temporal
    zone :- ::u.js-joda/zone-id]
   (cond
     (instance? LocalDateTime x) (.of ZonedDateTime x zone)
     (instance? Instant x)       (.ofInstant ZonedDateTime x zone)
     :else                       (throw (unsupported "zoned-date-time" [x zone]))))

  ([date        :- ::u.js-joda/temporal
    time-of-day :- ::u.js-joda/temporal
    zone        :- ::u.js-joda/zone-id]
   (zoned-date-time (local-date-time date time-of-day) zone)))

(mu/defn offset-date-time :- ::u.js-joda/temporal
  "With one argument, an `OffsetDateTime`: an ISO-8601 string such as `\"2024-01-01T10:30-05:00\"`, an
  `OffsetDateTime`, or a `ZonedDateTime`. With two, the `LocalDateTime` `local` at the offset that `zone`, a zone or
  the ID of one, has then, by the rules of [[zoned-date-time]]."
  ([^js x :- ::argument]
   (cond
     (string? x)                  (.parse OffsetDateTime x)
     (instance? OffsetDateTime x) x
     (instance? ZonedDateTime x)  (.toOffsetDateTime x)
     :else                        (throw (unsupported "offset-date-time" [x]))))

  ([local :- ::u.js-joda/temporal
    zone  :- [:or :string ::u.js-joda/zone-id]]
   (offset-date-time (zoned-date-time local (zone-id zone)))))

(mu/defn offset-time :- ::u.js-joda/temporal
  "With one argument, an `OffsetTime`: an ISO-8601 string such as `\"10:30-05:00\"`, an `OffsetTime`, or the time and
  the offset of an `OffsetDateTime` or a `ZonedDateTime`. With two, the `LocalTime` `time-of-day` at the offset
  `offset`."
  ([^js x :- ::argument]
   (cond
     (string? x)                  (.parse OffsetTime x)
     (instance? OffsetTime x)     x
     (instance? OffsetDateTime x) (.toOffsetTime x)
     (instance? ZonedDateTime x)  (.toOffsetTime (.toOffsetDateTime x))
     :else                        (throw (unsupported "offset-time" [x]))))

  ([time-of-day :- ::u.js-joda/temporal
    offset      :- ::u.js-joda/zone-id]
   (when-not (and (instance? LocalTime time-of-day) (instance? ZoneOffset offset))
     (throw (unsupported "offset-time" [time-of-day offset])))
   (.of OffsetTime time-of-day offset)))
