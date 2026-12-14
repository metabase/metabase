(ns metabase.query-processor.date-bucketing-test
  "The below tests cover the various date bucketing/grouping scenarios that we support. There are are always two
  timezones in play when querying using these date bucketing features. The most visible is how timestamps are returned
  to the user. With no report timezone specified, the JVM's timezone is used to represent the timestamps regardless of
  timezone of the database. Specifying a report timezone (if the database supports it) will return the timestamps in
  that timezone (manifesting itself as an offset for that time). Using the JVM timezone that doesn't match the
  database timezone (assuming the database doesn't support a report timezone) can lead to incorrect results.

  The second place timezones can impact this is calculations in the database. A good example of this is grouping
  something by day. In that case, the start (or end) of the day will be different depending on what timezone the
  database is in. The start of the day in pacific time is 7 (or 8) hours earlier than UTC. This means there might be a
  different number of results depending on what timezone we're in. Report timezone lets the user specify that, and it
  gets pushed into the database so calculations are made in that timezone.

  If a report timezone is specified and the database supports it, the JVM timezone should have no impact on queries or
  their results."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.query-processor.date-bucketing-test]}
                                                            metabase.test.data/query          {:namespaces [metabase.query-processor.date-bucketing-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.date-bucketing-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test-util :as sql.qp-test-util]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.middleware.format-rows :as format-rows]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.random :as u.random]
   [potemkin.types :as p.types]
   [pretty.core :as pretty])
  (:import
   (java.time LocalDate LocalDateTime)))

(set! *warn-on-reflection* true)

(def timezone
  {:utc "UTC"
   :pacific "America/Los_Angeles"
   :eastern "America/New_York"})

(defn ->timezone-id ^String [x]
  (if (keyword? x)
    (get timezone x)
    x))

(def sanity-check-test-utc-results
  "Default UTC results for [[sanity-check-test]]."
  [[1 "2015-06-06T10:40:00Z" 4]
   [2 "2015-06-10T19:51:00Z" 0]
   [3 "2015-06-09T15:42:00Z" 5]
   [4 "2015-06-22T23:49:00Z" 3]
   [5 "2015-06-20T01:45:00Z" 3]])

(defmulti sanity-check-test-expected-rows
  "Expected result rows for [[sanity-check-test]]."
  {:arglists '([driver timezone])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod sanity-check-test-expected-rows :default
  [driver timezone]
  (if (or (= timezone :utc)
          (not (driver.u/supports? driver :set-timezone (mt/db))))
    sanity-check-test-utc-results
    (for [[id s cnt] sanity-check-test-utc-results]
      (let [zone-id (t/zone-id (->timezone-id timezone))
            t (t/offset-date-time (t/with-zone-same-instant (u.date/parse s) zone-id))
            s (t/format :iso-offset-date-time t)]
        [id s cnt]))))

(defmethod sanity-check-test-expected-rows :sqlite
  [_driver timezone]
  (case timezone
    :pacific [[1 "2015-06-06 10:40:00.000" 4]
              [2 "2015-06-10 19:51:00.000" 0]
              [3 "2015-06-09 15:42:00.000" 5]
              [4 "2015-06-22 23:49:00.000" 3]
              [5 "2015-06-20 01:45:00.000" 3]]
    :utc [[1 "2015-06-06 10:40:00.000" 4]
          [2 "2015-06-10 19:51:00.000" 0]
          [3 "2015-06-09 15:42:00.000" 5]
          [4 "2015-06-22 23:49:00.000" 3]
          [5 "2015-06-20 01:45:00.000" 3]]
    :eastern [[1 "2015-06-06 10:40:00.000" 4]
              [2 "2015-06-10 19:51:00.000" 0]
              [3 "2015-06-09 15:42:00.000" 5]
              [4 "2015-06-22 23:49:00.000" 3]
              [5 "2015-06-20 01:45:00.000" 3]]))

(defn- default-timezone-parse-fn
  "Create a date formatter, interpretting the datestring as being in `tz`"
  [default-timezone-id]
  (let [timezone-id (->timezone-id default-timezone-id)]
    (fn [s]
      (u.date/parse s timezone-id))))

(defn- format-in-timezone-fn
  "Create a formatter for converting a date to `tz` and in the format that the query processor would return"
  [results-timezone-id]
  (let [zone-id (-> results-timezone-id ->timezone-id t/zone-id)]
    (fn [t]
      (format-rows/format-value t zone-id))))

(defn- date-without-time-format-fn
  "sqlite returns dates that do not include their time, this formatter is useful for those DBs"
  [t]
  (condp instance? t
    LocalDate (t/format :iso-local-date t)
    LocalDateTime (t/format :iso-local-date t)
    (t/format :iso-offset-date t)))

(def ^:private sad-toucan-dates
  "This is the first 10 sad toucan dates when converted from millis since epoch in the UTC timezone. The timezone is
  left off of the timezone string so that we can emulate how certain conversions work in the code today. As an
  example, the UTC dates in Oracle are interpreted as the reporting timezone when they're UTC"
  ["2015-06-01T10:31:00.000"
   "2015-06-01T16:06:00.000"
   "2015-06-01T17:23:00.000"
   "2015-06-01T18:55:00.000"
   "2015-06-01T21:04:00.000"
   "2015-06-01T21:19:00.000"
   "2015-06-02T02:13:00.000"
   "2015-06-02T05:37:00.000"
   "2015-06-02T08:20:00.000"
   "2015-06-02T11:11:00.000"])

(defn- sad-toucan-result
  "Creates a sad toucan result set by parsing literal strings with `parse-fn` and formatting then in results with
  `format-result-fn`."
  ([parse-fn format-result-fn]
   (sad-toucan-result parse-fn format-result-fn sad-toucan-dates))

  ([parse-fn format-result-fn temporal-literal-strs]
   (for [s temporal-literal-strs]
     [(-> s parse-fn format-result-fn) 1])))

(defmulti group-by-default-test-expected-rows
  "Expected rows for [[group-by-default-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-default-test-expected-rows :default
  [driver]
  (cond
    ;; There's a bug here where we are reading in the UTC time as pacific, so we're 7 hours off
    ;; (This is fixed for Oracle now)
    (and (qp.test-util/tz-shifted-driver-bug? driver) (not= driver :oracle))
    [["2015-06-01T10:31:00-07:00" 1]
     ["2015-06-01T16:06:00-07:00" 1]
     ["2015-06-01T17:23:00-07:00" 1]
     ["2015-06-01T18:55:00-07:00" 1]
     ["2015-06-01T21:04:00-07:00" 1]
     ["2015-06-01T21:19:00-07:00" 1]
     ["2015-06-02T02:13:00-07:00" 1]
     ["2015-06-02T05:37:00-07:00" 1]
     ["2015-06-02T08:20:00-07:00" 1]
     ["2015-06-02T11:11:00-07:00" 1]]

    ;; When the reporting timezone is applied, the same datetime value is returned, but set in the pacific
    ;; timezone
    (qp.test-util/supports-report-timezone? driver)
    [["2015-06-01T03:31:00-07:00" 1]
     ["2015-06-01T09:06:00-07:00" 1]
     ["2015-06-01T10:23:00-07:00" 1]
     ["2015-06-01T11:55:00-07:00" 1]
     ["2015-06-01T14:04:00-07:00" 1]
     ["2015-06-01T14:19:00-07:00" 1]
     ["2015-06-01T19:13:00-07:00" 1]
     ["2015-06-01T22:37:00-07:00" 1]
     ["2015-06-02T01:20:00-07:00" 1]
     ["2015-06-02T04:11:00-07:00" 1]]

    ;; Databases that don't support report timezone will always return the time using the JVM's timezone
    ;; setting Our tests force UTC time, so this should always be UTC
    :else
    [["2015-06-01T10:31:00Z" 1]
     ["2015-06-01T16:06:00Z" 1]
     ["2015-06-01T17:23:00Z" 1]
     ["2015-06-01T18:55:00Z" 1]
     ["2015-06-01T21:04:00Z" 1]
     ["2015-06-01T21:19:00Z" 1]
     ["2015-06-02T02:13:00Z" 1]
     ["2015-06-02T05:37:00Z" 1]
     ["2015-06-02T08:20:00Z" 1]
     ["2015-06-02T11:11:00Z" 1]]))

;;; Timezone is omitted by SQLite
;;;
;;; HACK - SQLite returns datetimes as strings, and we don't re-parse them or do anything smart with them; we just
;;; return them directly. This is less than ideal. TIMEZONE FIXME
(defmethod group-by-default-test-expected-rows :sqlite
  [_driver]
  [["2015-06-01 10:31:00.000" 1]
   ["2015-06-01 16:06:00.000" 1]
   ["2015-06-01 17:23:00.000" 1]
   ["2015-06-01 18:55:00.000" 1]
   ["2015-06-01 21:04:00.000" 1]
   ["2015-06-01 21:19:00.000" 1]
   ["2015-06-02 02:13:00.000" 1]
   ["2015-06-02 05:37:00.000" 1]
   ["2015-06-02 08:20:00.000" 1]
   ["2015-06-02 11:11:00.000" 1]])

(defmulti group-by-default-test-2-expected-rows
  "Expected rows for [[group-by-default-test-2]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-default-test-2-expected-rows :default
  [driver]
  (cond
    (and (qp.test-util/tz-shifted-driver-bug? driver) (not= driver :oracle))
    [["2015-06-01T10:31:00-04:00" 1]
     ["2015-06-01T16:06:00-04:00" 1]
     ["2015-06-01T17:23:00-04:00" 1]
     ["2015-06-01T18:55:00-04:00" 1]
     ["2015-06-01T21:04:00-04:00" 1]
     ["2015-06-01T21:19:00-04:00" 1]
     ["2015-06-02T02:13:00-04:00" 1]
     ["2015-06-02T05:37:00-04:00" 1]
     ["2015-06-02T08:20:00-04:00" 1]
     ["2015-06-02T11:11:00-04:00" 1]]

    ;; The time instant is the same as UTC (or pacific) but should be offset by the eastern timezone
    (qp.test-util/supports-report-timezone? driver)
    [["2015-06-01T06:31:00-04:00" 1]
     ["2015-06-01T12:06:00-04:00" 1]
     ["2015-06-01T13:23:00-04:00" 1]
     ["2015-06-01T14:55:00-04:00" 1]
     ["2015-06-01T17:04:00-04:00" 1]
     ["2015-06-01T17:19:00-04:00" 1]
     ["2015-06-01T22:13:00-04:00" 1]
     ["2015-06-02T01:37:00-04:00" 1]
     ["2015-06-02T04:20:00-04:00" 1]
     ["2015-06-02T07:11:00-04:00" 1]]

    ;; The change in report timezone has no affect on this group
    :else
    [["2015-06-01T10:31:00Z" 1]
     ["2015-06-01T16:06:00Z" 1]
     ["2015-06-01T17:23:00Z" 1]
     ["2015-06-01T18:55:00Z" 1]
     ["2015-06-01T21:04:00Z" 1]
     ["2015-06-01T21:19:00Z" 1]
     ["2015-06-02T02:13:00Z" 1]
     ["2015-06-02T05:37:00Z" 1]
     ["2015-06-02T08:20:00Z" 1]
     ["2015-06-02T11:11:00Z" 1]]))

;;; Always in UTC so isn't impacted by changes in report-timezone
(defmethod group-by-default-test-2-expected-rows :sqlite
  [_driver]
  [["2015-06-01 10:31:00.000" 1]
   ["2015-06-01 16:06:00.000" 1]
   ["2015-06-01 17:23:00.000" 1]
   ["2015-06-01 18:55:00.000" 1]
   ["2015-06-01 21:04:00.000" 1]
   ["2015-06-01 21:19:00.000" 1]
   ["2015-06-02 02:13:00.000" 1]
   ["2015-06-02 05:37:00.000" 1]
   ["2015-06-02 08:20:00.000" 1]
   ["2015-06-02 11:11:00.000" 1]])

(defmulti group-by-default-test-3-expected-rows
  "Expected rows for [[group-by-default-test-3]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-default-test-3-expected-rows :default
  [driver]
  (cond
    (and (qp.test-util/tz-shifted-driver-bug? driver) (not= driver :oracle))
    (sad-toucan-result (default-timezone-parse-fn :eastern) (format-in-timezone-fn :eastern))

    ;; The JVM timezone should have no impact on results from a database that uses a report timezone
    (qp.test-util/supports-report-timezone? driver)
    (sad-toucan-result (default-timezone-parse-fn :utc) (format-in-timezone-fn :eastern))

    :else
    (sad-toucan-result (default-timezone-parse-fn :utc) (format-in-timezone-fn :pacific))))

(defmethod group-by-default-test-3-expected-rows :sqlite
  [_driver]
  [["2015-06-01 10:31:00.000" 1]
   ["2015-06-01 16:06:00.000" 1]
   ["2015-06-01 17:23:00.000" 1]
   ["2015-06-01 18:55:00.000" 1]
   ["2015-06-01 21:04:00.000" 1]
   ["2015-06-01 21:19:00.000" 1]
   ["2015-06-02 02:13:00.000" 1]
   ["2015-06-02 05:37:00.000" 1]
   ["2015-06-02 08:20:00.000" 1]
   ["2015-06-02 11:11:00.000" 1]])

(defmulti group-by-minute-test-expected-rows
  "Expected rows for [[group-by-minute-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-minute-test-expected-rows :default
  [driver]
  (cond
    (qp.test-util/tz-shifted-driver-bug? driver)
    (sad-toucan-result (default-timezone-parse-fn :pacific) (format-in-timezone-fn :pacific))

    (qp.test-util/supports-report-timezone? driver)
    (sad-toucan-result (default-timezone-parse-fn :utc) (format-in-timezone-fn :pacific))

    :else
    (sad-toucan-result (default-timezone-parse-fn :utc) (format-in-timezone-fn :utc))))

(defmethod group-by-minute-test-expected-rows :sqlite
  [_driver]
  (sad-toucan-result (default-timezone-parse-fn :utc) (comp u.date/format-sql t/local-date-time)))

(def ^:private sad-toucan-dates-grouped-by-hour
  "This is the first 10 groupings of sad toucan dates at the same hour when converted from millis since epoch in the UTC
  timezone. The timezone is left off of the timezone string so that we can emulate how certain conversions are broken
  in the code today. As an example, the UTC dates in Oracle are interpreted as the reporting timezone when they're
  UTC"
  ["2015-06-01T10:00:00"
   "2015-06-01T16:00:00"
   "2015-06-01T17:00:00"
   "2015-06-01T18:00:00"
   "2015-06-01T21:00:00"
   "2015-06-02T02:00:00"
   "2015-06-02T05:00:00"
   "2015-06-02T08:00:00"
   "2015-06-02T11:00:00"
   "2015-06-02T13:00:00"])

(defn- results-by-hour [parse-fn format-result-fn]
  (map
   (fn [s cnt]
     [(-> s parse-fn format-result-fn) cnt])
   sad-toucan-dates-grouped-by-hour
   [1 1 1 1 2 1 1 1 1 1]))

(defmulti group-by-hour-test-expected-rows
  "Expected rows for [[group-by-hour-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-hour-test-expected-rows :default
  [driver]
  (cond
    (qp.test-util/tz-shifted-driver-bug? driver)
    (results-by-hour (default-timezone-parse-fn :pacific) (format-in-timezone-fn :pacific))

    (qp.test-util/supports-report-timezone? driver)
    (results-by-hour (default-timezone-parse-fn :utc) (format-in-timezone-fn :pacific))

    :else
    (results-by-hour (default-timezone-parse-fn :utc) (format-in-timezone-fn :utc))))

(defmethod group-by-hour-test-expected-rows :sqlite
  [_driver]
  (results-by-hour (default-timezone-parse-fn :utc) (comp u.date/format-sql t/local-date-time)))

(defn- find-events-in-range
  "Find the number of sad toucan events between `start-date-str` and `end-date-str`"
  [start-date-str end-date-str]
  (-> (mt/dataset sad-toucan-incidents
        (mt/run-mbql-query incidents
          {:aggregation [[:count]]
           :breakout [!day.timestamp]
           :filter [:between !default.timestamp start-date-str end-date-str]}))
      mt/rows
      first
      second
      (or 0)))

;; This test uses H2 (in UTC) to determine the difference in number of events in UTC time vs pacific time. It does
;; this using a the UTC dataset and some math to figure out if our 24 hour window is shifted 7 hours back, how many
;; events to we gain and lose. Although this test is technically covered by the other grouping by day tests, it's
;; useful for debugging to answer why row counts change when the timezone shifts by removing timezones and the related
;; database settings
(deftest new-events-after-timezone-shift-test
  (driver/with-driver :h2
    (doseq [[timezone-id expected-net-gains] {:pacific [2 -1 5 -5 2 0 -2 1 -1 1]
                                              :eastern [1 -1 3 -3 3 -2 -1 0 1 1]}]
      (testing (format "Timezone = %s" timezone-id)
        (doseq [[i expected-net-gain] (map-indexed vector expected-net-gains)
                :let [start (t/local-date 2015 6 (inc i))
                      end (t/plus start (t/days 1))
                      ->tz #(t/zoned-date-time % (t/local-time 0) (t/zone-id (->timezone-id timezone-id)))
                      find-events-in-range (fn [x y]
                                             (find-events-in-range (u.date/format x) (u.date/format y)))
                      num-events-gained (find-events-in-range end (->tz end))
                      num-events-lost (find-events-in-range start (->tz start))]]
          (testing (format "events between %s and %s" start end)
            (is (= expected-net-gain
                   (- num-events-gained num-events-lost))
                (format "When shifting to %s timezone we should lose %d events and gain %d, for a net gain of %d"
                        timezone-id num-events-gained num-events-lost expected-net-gain))))))))

(def ^:private sad-toucan-events-grouped-by-day
  ["2015-06-01"
   "2015-06-02"
   "2015-06-03"
   "2015-06-04"
   "2015-06-05"
   "2015-06-06"
   "2015-06-07"
   "2015-06-08"
   "2015-06-09"
   "2015-06-10"])

(defn- results-by-day [parse-fn format-result-fn counts]
  (map
   (fn [s cnt]
     [(-> s parse-fn format-result-fn) cnt])
   sad-toucan-events-grouped-by-day
   counts))

(defmulti group-by-day-utc-test-expected-rows
  "Expected rows for [[group-by-day-utc-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-day-utc-test-expected-rows :default
  [_driver]
  (results-by-day u.date/parse (format-in-timezone-fn :utc) [6 10 4 9 9 8 8 9 7 9]))

(defmethod group-by-day-utc-test-expected-rows :sqlite
  [_driver]
  (results-by-day u.date/parse date-without-time-format-fn [6 10 4 9 9 8 8 9 7 9]))

(defmulti group-by-day-pacific-test-expected-rows
  "Expected rows for [[group-by-day-pacific-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-day-pacific-test-expected-rows :default
  [driver]
  (cond
    (qp.test-util/tz-shifted-driver-bug? driver)
    [["2015-06-01T00:00:00-07:00" 6]
     ["2015-06-02T00:00:00-07:00" 10]
     ["2015-06-03T00:00:00-07:00" 4]
     ["2015-06-04T00:00:00-07:00" 9]
     ["2015-06-05T00:00:00-07:00" 9]
     ["2015-06-06T00:00:00-07:00" 8]
     ["2015-06-07T00:00:00-07:00" 8]
     ["2015-06-08T00:00:00-07:00" 9]
     ["2015-06-09T00:00:00-07:00" 7]
     ["2015-06-10T00:00:00-07:00" 9]]

    (qp.test-util/supports-report-timezone? driver)
    [["2015-06-01T00:00:00-07:00" 8]
     ["2015-06-02T00:00:00-07:00" 9]
     ["2015-06-03T00:00:00-07:00" 9]
     ["2015-06-04T00:00:00-07:00" 4]
     ["2015-06-05T00:00:00-07:00" 11]
     ["2015-06-06T00:00:00-07:00" 8]
     ["2015-06-07T00:00:00-07:00" 6]
     ["2015-06-08T00:00:00-07:00" 10]
     ["2015-06-09T00:00:00-07:00" 6]
     ["2015-06-10T00:00:00-07:00" 10]]

    :else
    [["2015-06-01T00:00:00Z" 6]
     ["2015-06-02T00:00:00Z" 10]
     ["2015-06-03T00:00:00Z" 4]
     ["2015-06-04T00:00:00Z" 9]
     ["2015-06-05T00:00:00Z" 9]
     ["2015-06-06T00:00:00Z" 8]
     ["2015-06-07T00:00:00Z" 8]
     ["2015-06-08T00:00:00Z" 9]
     ["2015-06-09T00:00:00Z" 7]
     ["2015-06-10T00:00:00Z" 9]]))

(defmethod group-by-day-pacific-test-expected-rows :sqlite
  [_driver]
  [["2015-06-01" 6]
   ["2015-06-02" 10]
   ["2015-06-03" 4]
   ["2015-06-04" 9]
   ["2015-06-05" 9]
   ["2015-06-06" 8]
   ["2015-06-07" 8]
   ["2015-06-08" 9]
   ["2015-06-09" 7]
   ["2015-06-10" 9]])

(defmulti group-by-day-eastern-test-expected-rows
  "Expected rows for [[group-by-day-eastern-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-day-eastern-test-expected-rows :default
  [driver]
  (cond
    (qp.test-util/tz-shifted-driver-bug? driver)
    (results-by-day (default-timezone-parse-fn :eastern)
                    (format-in-timezone-fn :eastern)
                    [6 10 4 9 9 8 8 9 7 9])

    (qp.test-util/supports-report-timezone? driver)
    (results-by-day (default-timezone-parse-fn :eastern)
                    (format-in-timezone-fn :eastern)
                    [7 9 7 6 12 6 7 9 8 10])

    :else
    (results-by-day u.date/parse
                    (format-in-timezone-fn :utc)
                    [6 10 4 9 9 8 8 9 7 9])))

(defmethod group-by-day-eastern-test-expected-rows :sqlite
  [_driver]
  (results-by-day u.date/parse date-without-time-format-fn [6 10 4 9 9 8 8 9 7 9]))

(defmulti group-by-day-jvm-timezone-test-expected-rows
  "Expected rows for [[group-by-day-jvm-timezone-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-day-jvm-timezone-test-expected-rows :default
  [driver]
  (cond
    (qp.test-util/tz-shifted-driver-bug? driver)
    (results-by-day (default-timezone-parse-fn :pacific)
                    (format-in-timezone-fn :pacific)
                    [6 10 4 9 9 8 8 9 7 9])

    (qp.test-util/supports-report-timezone? driver)
    (results-by-day (default-timezone-parse-fn :pacific)
                    (format-in-timezone-fn :pacific)
                    [8 9 9 4 11 8 6 10 6 10])

    :else
    (results-by-day (default-timezone-parse-fn :utc)
                    (format-in-timezone-fn :pacific)
                    [6 10 4 9 9 8 8 9 7 9])))

(defmethod group-by-day-jvm-timezone-test-expected-rows :sqlite
  [_driver]
  (results-by-day u.date/parse date-without-time-format-fn [6 10 4 9 9 8 8 9 7 9]))

;; This test helps in debugging why event counts change with a given timezone. It queries only a UTC H2 datatabase to
;; find how those counts would change if time was in pacific time. The results of this test are also in the UTC test
;; above and pacific test below, but this is still useful for debugging as it doesn't involve changing timezones or
;; database settings
(deftest new-weekly-events-after-tz-shift-test
  (driver/with-driver :h2
    (doseq [[timezone-id start-date->expected-net-gain] {:pacific {"2015-05-31" 3
                                                                   "2015-06-07" 0
                                                                   "2015-06-14" -1
                                                                   "2015-06-21" -2
                                                                   "2015-06-28" 0}
                                                         :eastern {"2015-05-31" 1
                                                                   "2015-06-07" 1
                                                                   "2015-06-14" -1
                                                                   "2015-06-21" -1
                                                                   "2015-06-28" 0}}]
      (testing (format "Timezone = %s" timezone-id)
        (doseq [[start-str expected-net-gain] start-date->expected-net-gain
                :let [start (u.date/parse start-str)
                      end (t/plus start (t/days 7))
                      ->tz #(t/zoned-date-time % (t/local-time 0) (t/zone-id (->timezone-id timezone-id)))
                      find-events-in-range (fn [x y]
                                             (find-events-in-range (u.date/format x) (u.date/format y)))
                      num-events-gained (find-events-in-range end (->tz end))
                      num-events-lost (find-events-in-range start (->tz start))]]
          (testing (format "events between %s and %s" start end)
            (is (= expected-net-gain
                   (- num-events-gained num-events-lost))
                (format "When shifting to %s timezone we should lose %d events and gain %d, for a net gain of %d"
                        timezone-id num-events-gained num-events-lost expected-net-gain))))))))

(defn- results-by-week [parse-fn format-result-fn counts]
  (map
   (fn [s cnt]
     [(-> s parse-fn format-result-fn) cnt])
   ["2015-05-31"
    "2015-06-07"
    "2015-06-14"
    "2015-06-21"
    "2015-06-28"]
   counts))

;;; Sad toucan incidents by week. Databases in UTC that don't support report timezones will be the same as the UTC test
;;; above. Databases that support report timezone will have different counts as the week starts and ends 7 hours earlier

(defmulti group-by-week-utc-test-expected-rows
  "Expected rows for [[group-by-week-utc-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-week-utc-test-expected-rows :default
  [_driver]
  (results-by-week u.date/parse
                   (format-in-timezone-fn :utc)
                   [46 47 40 60 7]))

(defmethod group-by-week-utc-test-expected-rows :sqlite
  [_driver]
  (results-by-week u.date/parse
                   date-without-time-format-fn
                   [46 47 40 60 7]))

(defmulti group-by-week-pacific-test-expected-rows
  "Expected rows for [[group-by-week-pacific-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-week-pacific-test-expected-rows :default
  [driver]
  (cond
    (qp.test-util/tz-shifted-driver-bug? driver)
    (results-by-week (default-timezone-parse-fn :pacific)
                     (format-in-timezone-fn :pacific)
                     [46 47 40 60 7])

    (qp.test-util/supports-report-timezone? driver)
    (results-by-week (default-timezone-parse-fn :pacific)
                     (format-in-timezone-fn :pacific)
                     [49 47 39 58 7])

    :else
    (results-by-week u.date/parse
                     (format-in-timezone-fn :utc)
                     [46 47 40 60 7])))

(defmethod group-by-week-pacific-test-expected-rows :sqlite
  [_driver]
  (results-by-week u.date/parse
                   date-without-time-format-fn
                   [46 47 40 60 7]))

(defmulti group-by-week-eastern-test-expected-rows
  "Expected rows for [[group-by-week-eastern-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-week-eastern-test-expected-rows :default
  [driver]
  (cond
    (qp.test-util/tz-shifted-driver-bug? driver)
    (results-by-week (default-timezone-parse-fn :eastern)
                     (format-in-timezone-fn :eastern)
                     [46 47 40 60 7])

    (qp.test-util/supports-report-timezone? driver)
    (results-by-week (default-timezone-parse-fn :eastern)
                     (format-in-timezone-fn :eastern)
                     [47 48 39 59 7])

    :else
    (results-by-week u.date/parse
                     (format-in-timezone-fn :utc)
                     [46 47 40 60 7])))

(defmethod group-by-week-eastern-test-expected-rows :sqlite
  [_driver]
  (results-by-week u.date/parse
                   date-without-time-format-fn
                   [46 47 40 60 7]))

(defmulti group-by-week-database-timezone-override-test-expected-rows
  "Expected rows for [[group-by-week-database-timezone-override-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-week-database-timezone-override-test-expected-rows :default
  [driver]
  (cond
    ;; TODO - these results are the same as the `:else` results
    (qp.test-util/tz-shifted-driver-bug? driver)
    (results-by-week (default-timezone-parse-fn :pacific)
                     (format-in-timezone-fn :pacific)
                     [46 47 40 60 7])

    (qp.test-util/supports-report-timezone? driver)
    (results-by-week (default-timezone-parse-fn :pacific)
                     (format-in-timezone-fn :pacific)
                     [49 47 39 58 7])

    :else
    (results-by-week u.date/parse
                     (format-in-timezone-fn :pacific)
                     [46 47 40 60 7])))

(defmethod group-by-week-database-timezone-override-test-expected-rows :sqlite
  [_driver]
  (results-by-week u.date/parse
                   date-without-time-format-fn
                   [46 47 40 60 7]))

(defmulti week-of-year-and-week-count-should-be-consistent-test-2-expected-rows
  "Expected rows for [[week-of-year-and-week-count-should-be-consistent-test-2]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod week-of-year-and-week-count-should-be-consistent-test-2-expected-rows :default
  [_driver]
  ["2019-01-01T00:00:00Z" "2019-01-08T00:00:00Z" "2019-01-15T00:00:00Z"])

(defmethod week-of-year-and-week-count-should-be-consistent-test-2-expected-rows :sqlite
  [_driver]
  ["2019-01-01 00:00:00" "2019-01-08 00:00:00" "2019-01-15 00:00:00"])

;;; All of the sad toucan events in the test data fit in June. The results are the same on all databases and the only
;;; difference is how the beginning of hte month is represented, since we always return times with our dates

(defmulti group-by-month-pacific-test-expected-rows
  "Expected rows for [[group-by-month-pacific-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-month-pacific-test-expected-rows :default
  [driver]
  [[(if (qp.test-util/supports-report-timezone? driver)
      "2015-06-01T00:00:00-07:00"
      "2015-06-01T00:00:00Z")
    200]])

(defmethod group-by-month-pacific-test-expected-rows :sqlite
  [_driver]
  [["2015-06-01" 200]])

(defmulti group-by-month-eastern-test-expected-rows
  "Expected rows for [[group-by-month-eastern-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-month-eastern-test-expected-rows :default
  [driver]
  [[(if (qp.test-util/supports-report-timezone? driver)
      "2015-06-01T00:00:00-04:00"
      "2015-06-01T00:00:00Z")
    200]])

(defmethod group-by-month-eastern-test-expected-rows :sqlite
  [_driver]
  [["2015-06-01" 200]])

(defmulti group-by-quarter-pacific-test-expected-rows
  "Expected rows for [[group-by-quarter-pacific-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-quarter-pacific-test-expected-rows :default
  [driver]
  [[(if (qp.test-util/supports-report-timezone? driver)
      "2015-04-01T00:00:00-07:00"
      "2015-04-01T00:00:00Z")
    200]])

(defmethod group-by-quarter-pacific-test-expected-rows :sqlite
  [_driver]
  [["2015-04-01" 200]])

(defmulti group-by-quarter-eastern-test-expected-rows
  "Expected rows for [[group-by-quarter-eastern-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-quarter-eastern-test-expected-rows :default
  [driver]
  [[(if (qp.test-util/supports-report-timezone? driver)
      "2015-04-01T00:00:00-04:00"
      "2015-04-01T00:00:00Z")
    200]])

(defmethod group-by-quarter-eastern-test-expected-rows :sqlite
  [_driver]
  [["2015-04-01" 200]])

(defmulti group-by-year-test-expected-rows
  "Expected rows for [[group-by-year-test]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-year-test-expected-rows :default
  [driver]
  [[(if (qp.test-util/supports-report-timezone? driver)
      "2015-01-01T00:00:00-08:00"
      "2015-01-01T00:00:00Z")
    200]])

(defmethod group-by-year-test-expected-rows :sqlite
  [_driver]
  [["2015-01-01" 200]])

(defmulti group-by-year-test-2-expected-rows
  "Expected rows for [[group-by-year-test-2]]."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod group-by-year-test-2-expected-rows :default
  [_driver]
  [["2013-01-01T00:00:00Z" 235]
   ["2014-01-01T00:00:00Z" 498]
   ["2015-01-01T00:00:00Z" 267]])

(defmethod group-by-year-test-2-expected-rows :sqlite
  [_driver]
  [["2013-01-01" 235]
   ["2014-01-01" 498]
   ["2015-01-01" 267]])

;; RELATIVE DATES
(p.types/deftype+ TimestampDatasetDef [randomName intervalSeconds intervalCount]
  pretty/PrettyPrintable
  (pretty [_]
    (list 'TimestampDatasetDef. randomName intervalSeconds intervalCount)))

(defn- driver->current-datetime-base-type
  "Returns the :base-type of the \"current timestamp\" HoneySQL form defined by the driver `d`. Relies upon the driver
  implementation having set that explicitly via `hx/with-type-info`. Returns `nil` if it can't be determined."
  [d]
  (when (isa? driver/hierarchy driver/*driver* :sql)
    (let [db-type (h2x/database-type (sql.qp/current-datetime-honeysql-form d))]
      (when-not (str/blank? db-type)
        (sql-jdbc.sync/database-type->base-type d db-type)))))

(defmethod mt/get-dataset-definition TimestampDatasetDef
  [^TimestampDatasetDef this]
  (let [interval-seconds (.intervalSeconds this)
        intervalCount (.intervalCount this)]
    (mt/dataset-definition
     (str "interval_" interval-seconds (when-not (= 30 intervalCount) (str "_" intervalCount)) "_" (.randomName this))
     [["checkins"
       [{:field-name "timestamp"
         :base-type (or (driver->current-datetime-base-type driver/*driver*) :type/DateTime)}]
       (mapv (fn [i]
               ;; TIMESTAMP FIXME — not sure if still needed
               ;;
               ;; Create timestamps using relative dates (e.g. `DATEADD(second, -195, GETUTCDATE())` instead of
               ;; generating Java classes here so they'll be in the DB's native timezone. Some DBs refuse to use
               ;; the same timezone we're running the tests from *cough* SQL Server *cough*
               [(u/prog1 (if (and (isa? driver/hierarchy driver/*driver* :sql)
                                  ;; BigQuery/Vertica don't insert rows using SQL statements
                                  ;;
                                  ;; TODO -- make 'insert-rows-using-statements?` a multimethod so we don't need to
                                  ;; hardcode the whitelist here.
                                  (not (#{:vertica :bigquery-cloud-sdk} driver/*driver*)))
                           (sql.qp/compiled
                            (sql.qp/add-interval-honeysql-form driver/*driver*
                                                               (sql.qp/current-datetime-honeysql-form driver/*driver*)
                                                               (* i interval-seconds)
                                                               :second))
                           (u.date/add :second (* i interval-seconds)))
                  (assert <>))])
             (let [shift (quot intervalCount 2)
                   lower-bound (- shift)
                   upper-bound (- intervalCount shift)]
               (range lower-bound upper-bound)))]])))

(defn dataset-def-with-timestamps
  ([interval-seconds]
   (dataset-def-with-timestamps interval-seconds 30))
  ([interval-seconds interval-count]
   (TimestampDatasetDef. (u.random/random-name) interval-seconds interval-count)))

(def checkins:1-per-day
  "Dynamically generated dataset with 30 checkins spaced 24 hours apart, from 15 days ago to 14 days in the future."
  (dataset-def-with-timestamps (* 24 (u/minutes->seconds 60))))

(deftest ^:parallel legacy-default-datetime-bucketing-test
  (testing (str ":type/Date or :type/DateTime fields that don't have `:temporal-unit` clauses should get default `:day` "
                "bucketing for legacy reasons. See #9014")
    (is (=? {:query ["SELECT"
                     "  COUNT(*) AS \"count\""
                     "FROM"
                     "  \"PUBLIC\".\"CHECKINS\""
                     "WHERE"
                     "  \"PUBLIC\".\"CHECKINS\".\"DATE\" = CAST(NOW() AS date)"]}
            (-> (qp.compile/compile
                 (mt/mbql-query checkins
                   {:aggregation [[:count]]
                    :filter [:= $date [:relative-datetime :current]]}))
                (update :query #(str/split-lines (driver/prettify-native-form :h2 %))))))))

(deftest ^:parallel compile-time-interval-test
  (testing "Make sure time-intervals work the way they're supposed to."
    (testing "[:time-interval $date -4 :month] should give us something like Oct 01 2020 - Feb 01 2021 if today is Feb 17 2021"
      (is (= ["SELECT"
              "  CHECKINS.DATE AS DATE"
              "FROM"
              "  CHECKINS"
              "WHERE"
              "  ("
              "    CHECKINS.DATE >= DATE_TRUNC('month', DATEADD('month', -4, NOW()))"
              "  )"
              "  AND (CHECKINS.DATE < DATE_TRUNC('month', NOW()))"
              "GROUP BY"
              "  CHECKINS.DATE"
              "ORDER BY"
              "  CHECKINS.DATE ASC"
              "LIMIT"
              "  1048575"]
             (->> (qp.compile/compile
                   (mt/mbql-query checkins
                     {:filter [:time-interval $date -4 :month]
                      :breakout [!day.date]}))
                  :query
                  sql.qp-test-util/pretty-sql
                  (driver/prettify-native-form :h2)
                  str/split-lines))))))

(deftest field-filter-start-of-week-test
  (testing "Field Filters with relative date ranges should respect the custom start of week setting (#14294)"
    (mt/dataset checkins:1-per-day
      (let [query (mt/native-query {:query (str "SELECT dayname(\"TIMESTAMP\") as \"day\" "
                                                "FROM checkins "
                                                "[[WHERE {{date_range}}]] "
                                                "ORDER BY \"TIMESTAMP\" ASC "
                                                "LIMIT 1")
                                    :template-tags {"date_range"
                                                    {:name "date_range"
                                                     :display-name "Date Range"
                                                     :type :dimension
                                                     :widget-type :date/all-options
                                                     :field-id  (mt/$ids %checkins.timestamp)}}
                                    :parameters [{:type :date/range
                                                  :name "created_at"
                                                  :target [:dimension [:template-tag "date_range"]]
                                                  :value "past1weeks"}]})]
        (doseq [[first-day-of-week expected] {"sunday" ["Sunday"]
                                              "monday" ["Monday"]
                                              "tuesday" ["Tuesday"]
                                              "wednesday" ["Wednesday"]
                                              "thursday" ["Thursday"]
                                              "friday" ["Friday"]
                                              "saturday" ["Saturday"]}]
          (mt/with-temporary-setting-values [start-of-week first-day-of-week]
            (is (= expected
                   (mt/first-row
                    (qp/process-query query))))))))))

(deftest ^:parallel temporal-unit-parameters-test
  (mt/dataset test-data
    (let [query-months (mt/query orders
                         {:type :query
                          :query {:source-table $$orders
                                  :aggregation [[:sum $subtotal]]
                                  :breakout [!month.created_at]
                                  :filter [:between $created_at "2018-01-01T00:00:00Z" "2018-12-31T23:59:59Z"]}
                          ;; The value for this parameter gets overridden below.
                          :parameters [{:type :temporal-unit
                                        :target [:dimension !month.created_at]
                                        :value "month"}]})
          unit-totals (fn [unit]
                        (->> (qp/process-query (assoc-in query-months [:parameters 0 :value] unit))
                             (mt/formatted-rows
                              [identity 2.0])
                             (map second)))]
      (testing "monthly"
        (is (= [37019.52 32923.82 36592.60 35548.11 43556.61 39537.82
                42292.10 42443.71 42077.35 45708.74 44498.55 46245.48]
               (unit-totals "month"))))
      (testing "quarterly"
        (is (= [106535.94 118642.54 126813.16 136452.77]
               (unit-totals "quarter"))))
      (testing "annual"
        (is (= [488444.41] (unit-totals "year")))))))

(deftest ^:parallel incompatible-temporal-unit-parameter-test
  (testing "Incompatible time unit parameter yields expected error"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"\QThis chart can not be broken out by the selected unit of time: minute.\E"
         (qp.preprocess/preprocess
          (mt/$ids checkins
            {:database (mt/id)
             :type :query
             :query {:source-table $$checkins
                     :aggregation [[:count]]
                     :breakout [!day.date]}
             :parameters [{:type :temporal-unit
                           :target [:dimension !day.date]
                           :value "minute"}]}))))))
