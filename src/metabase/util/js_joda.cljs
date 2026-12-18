(ns metabase.util.js-joda
  "Sets up js-joda (`@js-joda/core`), the JavaScript port of `java.time`. ClojureScript code uses its classes where JVM
  code uses those of `java.time`: [[java-time.api]] makes the values, and [[metabase.util.date-2]] parses, formats and
  shifts them. Loading this namespace gives js-joda two things that it does not come with.

  **Time zone rules.** js-joda knows fixed offsets and `UTC`, and asks a provider for the rules of a zone such as
  `America/New_York`. The provider here answers from the `Intl` API of the JavaScript engine, so the rules are those of
  the time zone database that the engine ships with. `Intl` matches a zone ID whatever its case, and knows IDs that
  `java.time` does not, such as `PST`.

  **Clojure values.** Two temporal values are `=` when js-joda says that they are equal, equal values have the same
  hash, and a value prints as `#t \"2024-01-01\"`, as on the JVM."
  (:require
   ["@js-joda/core" :refer [Instant LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime ZoneId
                            ZoneOffset ZoneOffsetTransition ZoneRulesProvider]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(def ^:private temporal-classes
  [Instant LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime])

(defn temporal?
  "Whether `x` is a js-joda value that stands for a `java.time.temporal.Temporal`: an `Instant`, a `LocalDate`, a
  `LocalTime`, a `LocalDateTime`, an `OffsetTime`, an `OffsetDateTime` or a `ZonedDateTime`."
  [x]
  (boolean (some #(instance? % x) temporal-classes)))

(mr/def ::temporal
  "A js-joda temporal value, as [[temporal?]] defines one."
  [:fn {:error/message "a js-joda temporal value"} temporal?])

(mr/def ::zone-id
  "A js-joda `ZoneId`: a zone such as `America/New_York`, or an offset from UTC."
  [:fn {:error/message "a js-joda ZoneId"} #(instance? ZoneId %)])

(doseq [^js temporal-class temporal-classes]
  (specify! (.-prototype temporal-class)
    IEquiv
    (-equiv [this other]
      (.equals ^js this other))

    IHash
    (-hash [this]
      (.hashCode ^js this))

    IPrintWithWriter
    (-pr-writer [this writer _opts]
      (-write writer (str "#t \"" this "\"")))))

(def ^:private seconds-per-day 86400)

(mr/def ::offset-at
  "A function from a moment, in seconds since the epoch, to the offset of a zone from UTC at that moment, in seconds."
  [:=> [:cat :int] :int])

(mu/defn- offset-at-fn :- ::offset-at
  "The `::offset-at` of zone `zone-id`. Throws when `Intl` does not know the zone."
  [zone-id :- :string]
  (let [^js formatter (try
                        (js/Intl.DateTimeFormat. "en-US" #js {:timeZone  zone-id
                                                              :calendar  "iso8601"
                                                              :hourCycle "h23"
                                                              :era       "short"
                                                              :year      "numeric"
                                                              :month     "numeric"
                                                              :day       "numeric"
                                                              :hour      "numeric"
                                                              :minute    "numeric"
                                                              :second    "numeric"})
                        (catch :default e
                          (throw (ex-info (str "Unknown time-zone ID: " zone-id) {:zone-id zone-id} e))))]
    ;; the offset is what the wall clock of the zone shows at the moment, read as a UTC time, minus the moment
    (fn [epoch-second]
      (let [part  (into {}
                        (map (fn [^js formatted-part]
                               [(.-type formatted-part) (.-value formatted-part)]))
                        (.formatToParts formatter (js/Date. (* epoch-second 1000))))
            field #(parse-long (get part %))
            ;; the year 1 BC is the year 0 of `java.time`
            year  (if (= (get part "era") "BC")
                    (- 1 (field "year"))
                    (field "year"))
            wall  (js/Date. 0)]
        ;; `Date.UTC` reads a year below 100 as a year of the 20th century
        (.setUTCFullYear wall year (dec (field "month")) (field "day"))
        (.setUTCHours wall (field "hour") (field "minute") (field "second") 0)
        (- (/ (.getTime wall) 1000) epoch-second)))))

(mr/def ::local-date-time
  "A js-joda `LocalDateTime`: a date and a time of day with no zone."
  [:fn {:error/message "a js-joda LocalDateTime"} #(instance? LocalDateTime %)])

(mu/defn- local-second :- :int
  "`local-date-time` as seconds since the epoch, were it a date-time in UTC."
  [^js local-date-time :- ::local-date-time]
  (.toEpochSecond local-date-time (.-UTC ZoneOffset)))

(mu/defn- offsets-around :- [:tuple :int :int]
  "The offsets of a zone one day before and one day after `local-date-time`, read as a date-time in UTC. An offset is
  at most 18 hours, so whatever the offset, `local-date-time` is a moment between those two. A zone that changes its
  offset twice within those two days is taken to change it once."
  [offset-at       :- ::offset-at
   local-date-time :- ::local-date-time]
  [(offset-at (- (local-second local-date-time) seconds-per-day))
   (offset-at (+ (local-second local-date-time) seconds-per-day))])

(mu/defn- valid-offsets :- [:sequential :int]
  "The offsets with which `local-date-time` is a moment at which the zone has that offset: one as a rule, none in a
  gap, and the earlier and the later one in an overlap."
  [offset-at       :- ::offset-at
   local-date-time :- ::local-date-time]
  (into []
        (comp (distinct)
              (filter #(= (offset-at (- (local-second local-date-time) %)) %)))
        (offsets-around offset-at local-date-time)))

(mu/defn- local-offset :- :int
  "The offset of the zone at `local-date-time`. In a gap that is the offset before the gap, and in an overlap the
  earlier offset, as in `java.time`."
  [offset-at       :- ::offset-at
   local-date-time :- ::local-date-time]
  (or (first (valid-offsets offset-at local-date-time))
      (first (offsets-around offset-at local-date-time))))

(mu/defn- transition-second :- :int
  "The first second at which `offset-at` gives `offset-after`, by bisection: at `low` it gives another offset, at
  `high` it gives `offset-after`, and it changes once in between."
  [offset-at    :- ::offset-at
   offset-after :- :int
   low          :- :int
   high         :- :int]
  (if (= (inc low) high)
    high
    (let [middle (quot (+ low high) 2)]
      (if (= (offset-at middle) offset-after)
        (recur offset-at offset-after low middle)
        (recur offset-at offset-after middle high)))))

(mu/defn- transition :- [:maybe [:fn {:error/message "a js-joda ZoneOffsetTransition"} some?]]
  "The change of offset that puts `local-date-time` in a gap or in an overlap, or nil when it is in neither."
  [offset-at       :- ::offset-at
   local-date-time :- ::local-date-time]
  (when-not (= (count (valid-offsets offset-at local-date-time)) 1)
    (let [[before after] (offsets-around offset-at local-date-time)
          changes-at     (transition-second offset-at
                                            after
                                            (- (local-second local-date-time) seconds-per-day)
                                            (+ (local-second local-date-time) seconds-per-day))
          zone-offset    #(.ofTotalSeconds ZoneOffset %)]
      (.of ZoneOffsetTransition
           (.ofEpochSecond LocalDateTime changes-at 0 (zone-offset before))
           (zone-offset before)
           (zone-offset after)))))

(mu/defn- standard-offset :- :int
  "The offset of the zone without daylight saving time, in the year of `instant`: the least of its offsets in that
  year, looked at every two weeks, because daylight saving time adds to the offset. For a zone that changes its
  standard time during the year, that is the lower of the two offsets."
  [offset-at   :- ::offset-at
   ^js instant :- [:fn {:error/message "a js-joda Instant"} #(instance? Instant %)]]
  (let [year      (.year (.ofInstant LocalDateTime instant (.-UTC ZoneOffset)))
        new-year  (local-second (.of LocalDateTime year 1 1 0 0))
        two-weeks (* 14 seconds-per-day)]
    (transduce (map #(offset-at (+ new-year (* % two-weeks)))) min ##Inf (range 27))))

(mu/defn- zone-rules :- [:fn {:error/message "the rules of a time zone"} some?]
  "The rules of zone `zone-id`: an object with the methods of a js-joda `ZoneRules` that js-joda and
  [[metabase.util.date-2]] call. Throws when `Intl` does not know the zone."
  [zone-id :- :string]
  (let [offset-at   (offset-at-fn zone-id)
        zone-offset #(.ofTotalSeconds ZoneOffset %)
        of-instant  (fn [^js instant]
                      (zone-offset (offset-at (.epochSecond instant))))
        of-local    (fn [local-date-time]
                      (zone-offset (local-offset offset-at local-date-time)))]
    ;; string keys, so that an optimizing compiler leaves the names that js-joda calls as they are
    #js {"isFixedOffset"         (constantly false)
         "offset"                (fn [instant-or-local-date-time]
                                   (if (instance? Instant instant-or-local-date-time)
                                     (of-instant instant-or-local-date-time)
                                     (of-local instant-or-local-date-time)))
         "offsetOfInstant"       of-instant
         "offsetOfEpochMilli"    (fn [epoch-milli]
                                   (zone-offset (offset-at (js/Math.floor (/ epoch-milli 1000)))))
         "offsetOfLocalDateTime" of-local
         "validOffsets"          (fn [local-date-time]
                                   (into-array (map zone-offset (valid-offsets offset-at local-date-time))))
         "isValidOffset"         (fn [local-date-time ^js offset]
                                   (contains? (set (valid-offsets offset-at local-date-time)) (.totalSeconds offset)))
         "transition"            (fn [local-date-time]
                                   (transition offset-at local-date-time))
         "standardOffset"        (fn [instant]
                                   (zone-offset (standard-offset offset-at instant)))
         "toString"              (constantly (str "ZoneRules[" zone-id "]"))}))

;; js-joda asks this for the rules of every zone that is not a fixed offset, `UTC`, `GMT` or `UT`. It does not ask
;; for `SYSTEM` either: to js-joda that ID is the zone of the machine, and [[java-time.api/zone-id]] rejects it.
(set! (.-getRules ZoneRulesProvider) zone-rules)
