(ns ^:mb/driver-tests metabase.query-processor.date-bucketing-drivers-test
  "The tests from [[metabase.query-processor.date-bucketing-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.query-processor.date-bucketing-drivers-test]}
                                                            metabase.test.data/query          {:namespaces [metabase.query-processor.date-bucketing-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.date-bucketing-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.query-processor.date-bucketing-test :as date-bucketing-test]
   ;; reads the provider that mt/with-metadata-provider binds in the ambient store
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.test.data.dataset-definitions :as defs]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.log :as log]
   [metabase.util.regex :as u.regex]
   [toucan2.core :as t2])
  (:import
   (metabase.query_processor.date_bucketing_test TimestampDatasetDef)))

(set! *warn-on-reflection* true)

(defn- ->long-if-number [x]
  (if (number? x)
    (long x)
    x))

(defmethod driver/database-supports? [::driver/driver ::sanity-check-test]
  [_driver _database _db]
  true)

;;; TODO -- this actually does seem to run for Redshift, but the results have a TZ shift error. TIMEZONE FIXME
(defmethod driver/database-supports? [:redshift ::sanity-check-test]
  [_driver _database _db]
  false)

(deftest ^:mb/report-timezone-parallel sanity-check-test
  (mt/test-drivers (mt/normal-drivers-with-feature ::sanity-check-test)
    (testing "\nRegardless of report timezone, UNIX timestamps should always be interpreted a being in UTC."
      (doseq [timezone [:pacific :utc :eastern]]
        (testing "\nResults should be returned in report timezone, if supported by driver."
          (testing (format "\ntimezone = %s" timezone)
            (let [local-results (date-bucketing-test/sanity-check-test-expected-rows driver/*driver* timezone)]
              (mt/with-report-timezone-id! (date-bucketing-test/->timezone-id timezone)
                (mt/dataset sad-toucan-incidents
                  (is (= local-results
                         (mt/formatted-rows
                          [int identity int]
                          (mt/run-mbql-query incidents
                            {:fields [$id $timestamp $severity]
                             :order-by [[:asc $id]]
                             :limit 5})))))))))))))

(defn- sad-toucan-incidents-with-bucketing!
  "Returns 10 sad toucan incidents grouped by `unit`"
  ([unit]
   (->> (mt/dataset sad-toucan-incidents
          (mt/run-mbql-query incidents
            {:aggregation [[:count]]
             :breakout [[:field %timestamp {:temporal-unit unit}]]
             :limit 10}))
        mt/rows
        (mt/format-rows-by [->long-if-number int])))

  ([unit timezone-id]
   (mt/initialize-if-needed! :db)
   (mt/with-report-timezone-id! (date-bucketing-test/->timezone-id timezone-id)
     (sad-toucan-incidents-with-bucketing! unit))))

(deftest ^:mb/report-timezone-parallel group-by-default-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nPacific timezone"
      (is (= (date-bucketing-test/group-by-default-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :default :pacific))))))

(deftest ^:mb/report-timezone-parallel group-by-default-test-2
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nEastern timezone"
      (is (= (date-bucketing-test/group-by-default-test-2-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :default :eastern))))))

(deftest group-by-default-test-3
  ;; Changes the JVM timezone from UTC to Pacific, this test isn't run on H2 as the database stores it's timezones in
  ;; the JVM timezone (UTC on startup). When we change that timezone, it then assumes the data was also stored in that
  ;; timezone. This leads to incorrect results. In this example it applies the pacific offset twice
  ;;
  ;; The exclusions here are databases that give incorrect answers when the JVM timezone doesn't match the databases
  ;; timezone
  ;;
  ;; TIMEZONE FIXME
  (mt/test-drivers (mt/normal-drivers-with-feature :test/jvm-timezone-setting)
    (testing "Change JVM timezone from UTC to Pacific"
      (mt/with-system-timezone-id! (date-bucketing-test/timezone :pacific)
        (is (= (date-bucketing-test/group-by-default-test-3-expected-rows driver/*driver*)
               (sad-toucan-incidents-with-bucketing! :default :eastern)))))))

(deftest ^:mb/report-timezone-parallel group-by-minute-test
  (testing "This dataset doesn't have multiple events in a minute, the results are the same as the default grouping"
    (mt/test-drivers (mt/normal-drivers)
      (is (= (date-bucketing-test/group-by-minute-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :minute :pacific))))))

(deftest ^:mb/report-timezone-parallel group-by-minute-of-hour-test
  (testing "Grouping by minute of hour is not affected by timezones"
    (mt/test-drivers (mt/normal-drivers)
      (is (= [[0 5]
              [1 4]
              [2 2]
              [3 4]
              [4 4]
              [5 3]
              [6 5]
              [7 1]
              [8 1]
              [9 1]]
             (sad-toucan-incidents-with-bucketing! :minute-of-hour :pacific))))))

;; For this test, the results are the same for each database, but the formatting of the time for that given count is
;; different depending on whether the database supports a report timezone and what timezone that database is in
(deftest ^:mb/report-timezone-parallel group-by-hour-test
  (mt/test-drivers (mt/normal-drivers)
    (is (= (date-bucketing-test/group-by-hour-test-expected-rows driver/*driver*)
           (sad-toucan-incidents-with-bucketing! :hour :pacific)))))

;; The counts are affected by timezone as the times are shifted back by 7 hours. These count changes can be validated
;; by matching the first three results of the pacific results to the last three of the UTC results (i.e. pacific is 7
;; hours back of UTC at that time)
(deftest ^:mb/report-timezone-parallel group-by-hour-of-day-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "results in pacific timezone"
      (is (= (if (and (not (qp.test-util/tz-shifted-driver-bug? driver/*driver*))
                      (qp.test-util/supports-report-timezone? driver/*driver*))
               [[0 8] [1 9] [2 7] [3 10] [4 10] [5 9] [6 6] [7 5] [8 7] [9 7]]
               [[0 13] [1 8] [2 4] [3 7] [4 5] [5 13] [6 10] [7 8] [8 9] [9 7]])
             (sad-toucan-incidents-with-bucketing! :hour-of-day :pacific))))
    (testing "results in UTC"
      (is (= [[0 13] [1 8] [2 4] [3 7] [4 5] [5 13] [6 10] [7 8] [8 9] [9 7]]
             (sad-toucan-incidents-with-bucketing! :hour-of-day :utc))
          "With all databases in UTC, the results should be the same for all DBs"))))

(deftest ^:mb/report-timezone-parallel group-by-day-utc-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nUTC timezone"
      (is (= (date-bucketing-test/group-by-day-utc-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :day :utc))))))

(deftest ^:mb/report-timezone-parallel group-by-day-pacific-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nPacific timezone"
      (is (= (date-bucketing-test/group-by-day-pacific-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :day :pacific))))))

(deftest ^:mb/report-timezone-parallel group-by-day-eastern-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nEastern timezone"
      (is (= (date-bucketing-test/group-by-day-eastern-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :day :eastern))))))

(deftest group-by-day-jvm-timezone-test
  (testing "\nWith JVM timezone set to Pacific time"
    ;; This tests out the JVM timezone's impact on the results. For databases supporting a report timezone, this should
    ;; have no affect on the results. When no report timezone is used it should convert dates to the JVM's timezone
    ;;
    ;; H2 doesn't support us switching timezones after the dates have been stored. This causes H2 to (incorrectly) apply
    ;; the timezone shift twice, so instead of -07:00 it will become -14:00. Leaving out the test rather than validate
    ;; wrong results.
    ;;
    ;; The exclusions here are databases that give incorrect answers when the JVM timezone doesn't match the databases
    ;; timezone
    ;;
    ;; TIMEZONE FIXME
    (mt/test-drivers (mt/normal-drivers-with-feature :test/jvm-timezone-setting)
      (is (= (date-bucketing-test/group-by-day-jvm-timezone-test-expected-rows driver/*driver*)
             (mt/with-system-timezone-id! (date-bucketing-test/timezone :pacific)
               (sad-toucan-incidents-with-bucketing! :day :pacific)))))))

(deftest ^:mb/report-timezone-parallel group-by-day-of-week-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nPacific timezone"
      (is (= (if (and (not (qp.test-util/tz-shifted-driver-bug? driver/*driver*))
                      (qp.test-util/supports-report-timezone? driver/*driver*))
               [[1 29] [2 36] [3 33] [4 29] [5 13] [6 38] [7 22]]
               [[1 28] [2 38] [3 29] [4 27] [5 24] [6 30] [7 24]])
             (sad-toucan-incidents-with-bucketing! :day-of-week :pacific))))
    (testing "\nUTC timezone"
      (is (= [[1 28] [2 38] [3 29] [4 27] [5 24] [6 30] [7 24]]
             (sad-toucan-incidents-with-bucketing! :day-of-week :utc))))))

(deftest ^:mb/report-timezone-parallel group-by-day-of-month-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nPacific timezone"
      (is (= (if (and (not (qp.test-util/tz-shifted-driver-bug? driver/*driver*))
                      (qp.test-util/supports-report-timezone? driver/*driver*))
               [[1 8] [2 9] [3 9] [4 4] [5 11] [6 8] [7 6] [8 10] [9 6] [10 10]]
               [[1 6] [2 10] [3 4] [4 9] [5 9] [6 8] [7 8] [8 9] [9 7] [10 9]])
             (sad-toucan-incidents-with-bucketing! :day-of-month :pacific))))
    (testing "\nUTC timezone"
      (is (= [[1 6] [2 10] [3 4] [4 9] [5 9] [6 8] [7 8] [8 9] [9 7] [10 9]]
             (sad-toucan-incidents-with-bucketing! :day-of-month :utc))))))

(deftest ^:mb/report-timezone-parallel group-by-day-of-year-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nPacific timezone"
      (is (= (if (and (not (qp.test-util/tz-shifted-driver-bug? driver/*driver*))
                      (qp.test-util/supports-report-timezone? driver/*driver*))
               [[152 8] [153 9] [154 9] [155 4] [156 11] [157 8] [158 6] [159 10] [160 6] [161 10]]
               [[152 6] [153 10] [154 4] [155 9] [156 9] [157 8] [158 8] [159 9] [160 7] [161 9]])
             (sad-toucan-incidents-with-bucketing! :day-of-year :pacific))))
    (testing "\nUTC timezone"
      (is (= [[152 6] [153 10] [154 4] [155 9] [156 9] [157 8] [158 8] [159 9] [160 7] [161 9]]
             (sad-toucan-incidents-with-bucketing! :day-of-year :utc))))))

(deftest ^:mb/report-timezone-parallel group-by-week-utc-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nUTC timezone"
      (is (= (date-bucketing-test/group-by-week-utc-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :week :utc))))))

(deftest ^:mb/report-timezone-parallel group-by-week-pacific-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nPacific timezone"
      (is (= (date-bucketing-test/group-by-week-pacific-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :week :pacific))))))

(deftest ^:mb/report-timezone-parallel group-by-week-eastern-test
  (mt/test-drivers (mt/normal-drivers)
    ;; Tests eastern timezone grouping by week, UTC databases don't change, databases with reporting timezones need to
    ;; account for the 4-5 hour difference
    (testing "\nEastern timezone"
      (mt/test-drivers (mt/normal-drivers)
        (is (= (date-bucketing-test/group-by-week-eastern-test-expected-rows driver/*driver*)
               (sad-toucan-incidents-with-bucketing! :week :eastern)))))))

(defmethod driver/database-supports? [::driver/driver ::group-by-week-database-timezone-override-test]
  [_driver _feature _database]
  true)

;;; The exclusions here are databases that give incorrect answers when the JVM timezone doesn't match the databases
;;; timezone (TIMEZONE FIXME)
(defmethod driver/database-supports? [:sparksql ::group-by-week-database-timezone-override-test]
  [_driver _feature _database]
  false)

(deftest group-by-week-database-timezone-override-test
  ;; Setting database timezone id will change how the datetime results are displayed, unless report timezone is set.
  ;; If so, the report timezone takes precedence and result values are formatted according to that. Overriding
  ;; database timezone id has no impact on beginning/end of week during calculation.
  (testing "Database timezone override set to Pacific"
    (mt/test-drivers (mt/normal-drivers-with-feature ::group-by-week-database-timezone-override-test)
      (is (= (date-bucketing-test/group-by-week-database-timezone-override-test-expected-rows driver/*driver*)
             (mt/with-database-timezone-id (date-bucketing-test/timezone :pacific)
               (sad-toucan-incidents-with-bucketing! :week :pacific)))))))

(deftest ^:mb/report-timezone-parallel group-by-week-of-year-test
  (mt/test-drivers (mt/normal-drivers)
    (is (= [[22 46] [23 47] [24 40] [25 60] [26 7]]
           (sad-toucan-incidents-with-bucketing! :week-of-year :utc)))))

(defn- fmt-str-or-int
  [x]
  (if (string? x)
    x
    (int x)))

(defn- week-of-year-and-week-count-should-be-consistent-test-break-out [unit]
  (->> (mt/mbql-query orders
         {:filter [:between $created_at "2019-01-01" "2019-12-31"]
          :breakout [:field $created_at {:temporal-unit unit}]
          :aggregation [[:count]]})
       mt/process-query
       (mt/formatted-rows
        [fmt-str-or-int int])))

(deftest week-of-year-and-week-count-should-be-consistent-test
  (testing "consistent break out between weeks and week-of-year (#4910)"
    (mt/test-drivers (mt/normal-drivers)
      ;; 2019-01-01 is Tuesday, so set start-of-week to tuesday so
      ;; breakout by week-of-year will have first row is the 1st week of year
      (mt/with-temporary-setting-values [start-of-week :tuesday]
        (testing "count result should be the same between week and week-of-year"
          (is (= (map second (week-of-year-and-week-count-should-be-consistent-test-break-out :week))
                 (map second (week-of-year-and-week-count-should-be-consistent-test-break-out :week-of-year))))
          (is (= [127 124 136]
                 (->> (week-of-year-and-week-count-should-be-consistent-test-break-out :week)
                      (map second)
                      (take 3)))))))))

(deftest week-of-year-and-week-count-should-be-consistent-test-2
  (testing "consistent break out between weeks and week-of-year (#4910)"
    (mt/test-drivers (mt/normal-drivers)
      ;; 2019-01-01 is Tuesday, so set start-of-week to tuesday so
      ;; breakout by week-of-year will have first row is the 1st week of year
      (mt/with-temporary-setting-values [start-of-week :tuesday]
        (testing "make sure all drivers returns the same week column"
          (is (= (date-bucketing-test/week-of-year-and-week-count-should-be-consistent-test-2-expected-rows driver/*driver*)
                 (->> (week-of-year-and-week-count-should-be-consistent-test-break-out :week)
                      (map first)
                      (take 3)))))))))

(deftest week-of-year-and-week-count-should-be-consistent-test-3
  (testing "consistent break out between weeks and week-of-year (#4910)"
    (mt/test-drivers (mt/normal-drivers)
      ;; 2019-01-01 is Tuesday, so set start-of-week to tuesday so
      ;; breakout by week-of-year will have first row is the 1st week of year
      (mt/with-temporary-setting-values [start-of-week :tuesday]
        (testing "make sure all drivers returns the same week-of-year column"
          (is (= [1 2 3]
                 (->> (week-of-year-and-week-count-should-be-consistent-test-break-out :week-of-year)
                      (map first)
                      (take 3)))))))))

(deftest ^:mb/report-timezone-parallel group-by-month-pacific-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nPacific timezone"
      (is (= (date-bucketing-test/group-by-month-pacific-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :month :pacific))))))

(deftest ^:mb/report-timezone-parallel group-by-month-eastern-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nEastern timezone"
      (mt/test-drivers (mt/normal-drivers)
        (is (= (date-bucketing-test/group-by-month-eastern-test-expected-rows driver/*driver*)
               (sad-toucan-incidents-with-bucketing! :month :eastern)))))))

(deftest ^:mb/report-timezone-parallel group-by-month-of-year-test
  (mt/test-drivers (mt/normal-drivers)
    (is (= [[6 200]]
           (sad-toucan-incidents-with-bucketing! :month-of-year :pacific)))))

(deftest ^:mb/report-timezone-parallel group-by-quarter-pacific-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nPacific timezone"
      (is (= (date-bucketing-test/group-by-quarter-pacific-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :quarter :pacific))))))

(deftest ^:mb/report-timezone-parallel group-by-quarter-eastern-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "\nEastern timezone"
      (is (= (date-bucketing-test/group-by-quarter-eastern-test-expected-rows driver/*driver*)
             (sad-toucan-incidents-with-bucketing! :quarter :eastern))))))

(deftest ^:mb/report-timezone-parallel group-by-quarter-of-year-test
  (mt/test-drivers (mt/normal-drivers)
    (is (= [[2 200]]
           (sad-toucan-incidents-with-bucketing! :quarter-of-year :pacific)))))

(deftest ^:parallel group-by-quarter-of-year-test-2
  (mt/test-drivers (mt/normal-drivers)
    (is (= [[1 200]
            [2 284]
            [3 278]
            [4 238]]
           (mt/formatted-rows
            [int int]
            (mt/run-mbql-query checkins
              {:aggregation [[:count]]
               :breakout [!quarter-of-year.date]}))))))

(deftest ^:mb/report-timezone-parallel group-by-year-test
  (mt/test-drivers (mt/normal-drivers)
    (is (= (date-bucketing-test/group-by-year-test-expected-rows driver/*driver*)
           (sad-toucan-incidents-with-bucketing! :year :pacific)))))

(deftest ^:parallel group-by-year-test-2
  (mt/test-drivers (mt/normal-drivers)
    (is (= (date-bucketing-test/group-by-year-test-2-expected-rows driver/*driver*)
           (mt/formatted-rows
            [str int]
            (mt/run-mbql-query checkins
              {:aggregation [[:count]]
               :breakout [!year.date]}))))))

(def ^:private checkins:4-per-minute
  "Dynamically generated dataset with 30 checkins spaced 15 seconds apart, from 3 mins 45 seconds ago to 3 minutes 30
  seconds in the future."
  (date-bucketing-test/dataset-def-with-timestamps 15))

(def ^:private checkins:4-per-hour
  "Dynamically generated dataset with 30 checkins spaced 15 minutes apart, from 3 hours 45 minutes ago to 3 hours 30
  minutes in the future."
  (date-bucketing-test/dataset-def-with-timestamps (u/minutes->seconds 15)))

(def ^:private checkins:1-per-day:60
  "Dynamically generated dataset with 60 checkins spaced 24 hours apart, from 30 days ago to 29 days in the future."
  (date-bucketing-test/dataset-def-with-timestamps (* 24 (u/minutes->seconds 60)) 60))

(def ^:private checkins:1-per-10-days
  "Dynamically generated dataset with 240 checkins spaced 10 days apart, from 1200 days ago to 1190 days in the future."
  (date-bucketing-test/dataset-def-with-timestamps (* 10 24 (u/minutes->seconds 60)) 240))

(defn- checkins-db-is-old?
  "Determine whether we need to recreate one of the dynamically-generated datasets above, if the data has grown a little
  stale."
  [max-age-seconds]
  (u.date/greater-than-period-duration? (u.date/period-duration (:created_at (mt/db)) (t/zoned-date-time))
                                        (t/seconds max-age-seconds)))

(def ^:private ^:dynamic *recreate-db-if-stale?* true)

(defn- count-of-grouping! [^TimestampDatasetDef dataset field-grouping & relative-datetime-args]
  (mt/dataset dataset
    ;; DB has values in the range of now() - (interval-seconds * 15) and now() + (interval-seconds * 15). So if it
    ;; was created more than (interval-seconds * 5) seconds ago, delete the Database and recreate it to make sure
    ;; the tests pass.
    ;;
    ;; TODO - perhaps this should be rolled into `mt/dataset` itself -- it seems like a useful feature?
    (if (and (checkins-db-is-old? (* (.intervalSeconds dataset) 5)) *recreate-db-if-stale?*)
      (binding [*recreate-db-if-stale?* false]
        (log/infof "DB for %s is stale! Deleteing and running test again\n" dataset)
        (t2/delete! :model/Database :id (mt/id))
        (tx/destroy-db! driver/*driver* (tx/get-dataset-definition dataset))
        (apply count-of-grouping! dataset field-grouping relative-datetime-args))
      ;; Use UTC timezone for queries to match the timezone used during data insertion (see
      ;; metabase.test.data.sql-jdbc.load-data/do-insert! which sets timezone to UTC before inserting).
      ;; Without this, drivers like Redshift that use GETDATE() for relative datetime comparisons
      ;; will fail when the JVM's system timezone differs from UTC.
      (mt/with-report-timezone-id! "UTC"
        (let [results (mt/run-mbql-query checkins
                        {:aggregation [[:count]]
                         :filter [:=
                                  [:field %timestamp {:temporal-unit field-grouping}]
                                  (cons :relative-datetime relative-datetime-args)]})]
          (or (some-> results mt/first-row first int)
              results))))))

(deftest count-of-grouping-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (testing "4 checkins per minute dataset"
      (testing "group by minute"
        (doseq [args [[:current] [-1 :minute] [1 :minute]]]
          (is (= 4
                 (apply count-of-grouping! checkins:4-per-minute :minute args))
              (format "filter by minute = %s" (into [:relative-datetime] args))))))))

(deftest count-of-grouping-test-2
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (testing "4 checkins per hour dataset"
      (testing "group by hour"
        (doseq [args [[:current] [-1 :hour] [1 :hour]]]
          (is (= 4
                 (apply count-of-grouping! checkins:4-per-hour :hour args))
              (format "filter by hour = %s" (into [:relative-datetime] args))))))))

(deftest count-of-grouping-test-3
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (testing "1 checkin per day dataset"
      (testing "group by day"
        (doseq [args [[:current] [-1 :day] [1 :day]]]
          (is (= 1
                 (apply count-of-grouping! date-bucketing-test/checkins:1-per-day :day args))
              (format "filter by day = %s" (into [:relative-datetime] args))))))))

(deftest count-of-grouping-test-4
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (testing "1 checkin per day dataset"
      (testing "group by week"
        (is (= 7
               (count-of-grouping! date-bucketing-test/checkins:1-per-day :week :current))
            "filter by week = [:relative-datetime :current]")))))

(deftest ^:parallel time-interval-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (testing "Syntactic sugar (`:time-interval` clause)"
      (mt/dataset date-bucketing-test/checkins:1-per-day
        (is (= 1
               (ffirst
                (mt/formatted-rows
                 [int]
                 (mt/run-mbql-query checkins
                   {:aggregation [[:count]]
                    :filter [:time-interval $timestamp :current :day]})))))))))

(deftest ^:parallel time-interval-test-2
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (testing "Syntactic sugar (`:time-interval` clause)"
      (mt/dataset date-bucketing-test/checkins:1-per-day
        (is (= 7
               (ffirst
                (mt/formatted-rows
                 [int]
                 (mt/run-mbql-query checkins
                   {:aggregation [[:count]]
                    :filter [:time-interval $timestamp :last :week]})))))))))

(deftest ^:parallel time-interval-expression-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (mt/dataset date-bucketing-test/checkins:1-per-day
      (let [metadata-provider (mt/metadata-provider)
            orders (lib.metadata/table metadata-provider (mt/id :checkins))
            query (lib/query metadata-provider orders)
            timestamp-col (m/find-first (comp #{(mt/id :checkins :timestamp)} :id) (lib/visible-columns query))
            query (-> query
                      (lib/expression "Date" timestamp-col)
                      (lib/filter (lib/time-interval timestamp-col :current :week))
                      (as-> $q (lib/filter $q (lib/time-interval
                                               (m/find-first (comp #{"Date"} :name) (lib/visible-columns $q))
                                               :current :week))))]
        (is (= 7
               (count (mt/rows (qp/process-query query)))))))))

(deftest ^:parallel relative-time-interval-test
  (mt/test-drivers
    (mt/normal-drivers-with-feature :date-arithmetics :test/dynamic-dataset-loading)
    ;; Following verifies #45942 is solved. Changing the offset ensures that intervals do not overlap.
    (testing "Syntactic sugar (`:relative-time-interval` clause) (#45942)"
      (mt/dataset checkins:1-per-day:60
        (is (= 7
               (ffirst
                (mt/formatted-rows
                 [int]
                 (mt/run-mbql-query
                   checkins
                   {:aggregation [[:count]]
                    :filter [:relative-time-interval $timestamp -1 :week -1 :week]})))
               (ffirst
                (mt/formatted-rows
                 [int]
                 (mt/run-mbql-query
                   checkins
                   {:aggregation [[:count]]
                    :filter [:relative-time-interval $timestamp -1 :week 0 :week]})))))))))

(deftest ^:parallel relative-time-interval-positive-offset-test
  (mt/test-drivers
    (mt/normal-drivers-with-feature :date-arithmetics :test/dynamic-dataset-loading)
    (testing "positive-offset relative-time-interval (\"Next N, starting N from now\") executes and returns the shifted window"
      (mt/dataset checkins:1-per-day:60
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                        (lib/aggregate (lib/count))
                        (lib/filter (lib/relative-time-interval
                                     (lib.metadata/field mp (mt/id :checkins :timestamp))
                                     1 :week 1 :week)))]
          (is (= 7
                 (ffirst
                  (mt/formatted-rows [int] (qp/process-query query))))))))))

(deftest ^:parallel relative-time-interval-per-unit-test
  (mt/test-drivers
    (mt/normal-drivers-with-feature :date-arithmetics :test/dynamic-dataset-loading)
    (testing "\"Previous/Next 1 unit, starting 1 unit ago/from now\" returns the rows of the bucket 2 units away"
      (let [check-units (fn [units]
                          (doseq [unit units
                                  n    [-1 1]]
                            (testing (format "%s %s" n unit)
                              (let [timestamp [:field (mt/id :checkins :timestamp) nil]
                                    ;; Count, first and last timestamp: windows of the same size can have the same count.
                                    summary   (fn [filter-clause]
                                                (mt/first-row
                                                 (mt/run-mbql-query checkins
                                                   {:aggregation [[:count] [:min timestamp] [:max timestamp]]
                                                    :filter      filter-clause})))
                                    expected  (summary [:= (assoc timestamp 2 {:temporal-unit unit})
                                                        [:relative-datetime (* 2 n) unit]])]
                                (is (pos? (first expected)))
                                (is (= expected
                                       (summary [:relative-time-interval timestamp n unit n unit])))))))]
        (mt/dataset checkins:1-per-day:60
          (check-units [:day :week]))
        (mt/dataset checkins:1-per-10-days
          (check-units [:month :quarter :year]))))))

;; Make sure that when referencing the same field multiple times with different units we return the one that actually
;; reflects the units the results are in. eg when we breakout by one unit and filter by another, make sure the results
;; and the col info use the unit used by breakout
(defn- date-bucketing-unit-when-you [& {:keys [breakout-by filter-by with-interval]
                                        :or {with-interval :current}}]
  (let [results (mt/dataset date-bucketing-test/checkins:1-per-day
                  (mt/run-mbql-query checkins
                    {:aggregation [[:count]]
                     :breakout [[:field %timestamp {:temporal-unit breakout-by}]]
                     :filter [:time-interval $timestamp with-interval filter-by]}))]
    {:rows (or (-> results :row_count)
               (throw (ex-info "Query failed!" results)))
     :unit (-> results :data :cols first :unit)}))

(deftest ^:parallel date-bucketing-when-you-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (is (= {:rows 1, :unit :day}
           (date-bucketing-unit-when-you :breakout-by "day", :filter-by "day")))
    (is (= {:rows 7, :unit :day}
           (date-bucketing-unit-when-you :breakout-by "day", :filter-by "week")))
    (is (= {:rows 1, :unit :week}
           (date-bucketing-unit-when-you :breakout-by "week", :filter-by "day")))
    (is (= {:rows 1, :unit :quarter}
           (date-bucketing-unit-when-you :breakout-by "quarter", :filter-by "day")))
    (is (= {:rows 1, :unit :hour}
           (date-bucketing-unit-when-you :breakout-by "hour", :filter-by "day")))
    ;; make sure if you use a relative date bucket in the past (e.g. "past 2 months") you get the correct amount of rows
    ;; (#3910)
    (is (= {:rows 2, :unit :day}
           (date-bucketing-unit-when-you :breakout-by "day", :filter-by "day", :with-interval -2)))
    (is (= {:rows 2, :unit :day}
           (date-bucketing-unit-when-you :breakout-by "day", :filter-by "day", :with-interval 2)))))

;; Filtering by a unbucketed datetime Field should automatically bucket that Field by day if not already done (#8927)
;;
;; This should only apply when comparing Fields to `yyyy-MM-dd` date strings.
;;
;; e.g. `[:= <field> "2018-11-19"] should get rewritten as `[:= [:field <field> {:temporal-unit :day}] "2018-11-19"]` if
;; `<field>` is a `:type/DateTime` Field
;;
;; We should get count = 1 for the current day, as opposed to count = 0 if we weren't auto-bucketing
;; (e.g. 2018-11-19T00:00 != 2018-11-19T12:37 or whatever time the checkin is at)
(deftest ^:parallel default-bucketing-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (mt/dataset date-bucketing-test/checkins:1-per-day
      (is (= [[1]]
             (mt/formatted-rows
              [int]
              (mt/run-mbql-query checkins
                {:aggregation [[:count]]
                 :filter [:= [:field $timestamp nil]
                          (t/format "yyyy-MM-dd" (t/zoned-date-time))]})))))))

(deftest ^:parallel default-bucketing-test-2
  ;; this is basically the same test as above, but using the office-checkins dataset instead of the dynamically
  ;; created checkins DBs so we can run it against Snowflake as well.
  (mt/test-drivers (mt/normal-drivers)
    (mt/dataset office-checkins
      (is (= [[1]]
             (mt/formatted-rows
              [int]
              (mt/run-mbql-query checkins
                {:aggregation [[:count]]
                 :filter [:= [:field $timestamp nil] "2019-01-16"]})))))))

(deftest ^:parallel default-bucketing-test-3
  (mt/test-drivers (mt/normal-drivers)
    (mt/dataset office-checkins
      (testing "Check that automatic bucketing still happens when using compound filter clauses (#9127)"
        (is (= [[1]]
               (mt/formatted-rows
                [int]
                (mt/run-mbql-query checkins
                  {:aggregation [[:count]]
                   :filter [:and
                            [:= [:field $timestamp nil] "2019-01-16"]
                            [:= [:field $id nil] 6]]}))))))))

(defmethod driver/database-supports? [::driver/driver ::empty-results-wrong-because-of-issue-5419]
  [_driver _feature _database]
  false)

;;; Mongo returns empty row for count = 0. We should fix that (#5419)
(defmethod driver/database-supports? [:mongo ::empty-results-wrong-because-of-issue-5419]
  [_driver _feature _database]
  true)

(deftest ^:parallel default-bucketing-test-4
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
    (testing "if datetime string is not yyyy-MM-dd no date bucketing should take place, and thus we should get no (exact) matches"
      (mt/dataset date-bucketing-test/checkins:1-per-day
        (is (= (if (driver/database-supports? driver/*driver* ::empty-results-wrong-because-of-issue-5419 (mt/db))
                 []
                 [[0]])
               (mt/formatted-rows
                [int]
                (mt/run-mbql-query checkins
                  {:aggregation [[:count]]
                   :filter [:= [:field $timestamp nil] (str (t/format "yyyy-MM-dd" (t/zoned-date-time))
                                                            "T14:16:00Z")]}))))))))

(def ^:private addition-unit-filtering-vals
  [[3 :day "2014-03-03"]
   [135 :day-of-week 1]
   [36 :day-of-month 1]
   [9 :day-of-year 214]
   [11 :week "2014-03-03"]
   [7 :week-of-year 2]
   [48 :month "2014-03"]
   [38 :month-of-year 1]
   [107 :quarter "2014-01"]
   [200 :quarter-of-year 1]
   [498 :year "2014"]])

(defn- count-of-checkins [unit filter-value]
  (ffirst
   (mt/formatted-rows
    [int]
    (mt/run-mbql-query checkins
      {:aggregation [[:count]]
       :filter [:= [:field %date {:temporal-unit unit}] filter-value]}))))

(deftest additional-unit-filtering-tests
  (testing "Additional tests for filtering against various datetime bucketing units that aren't tested above"
    (mt/with-temporary-setting-values [start-of-week :sunday]
      (mt/test-drivers (mt/normal-drivers)
        (doseq [[expected-count unit filter-value] addition-unit-filtering-vals]
          (doseq [tz [nil "UTC"]] ;iterate on at least two report time zones to suss out bugs related to that
            (mt/with-report-timezone-id! tz
              (testing (format "\nunit = %s" unit)
                (is (= expected-count (count-of-checkins unit filter-value))
                    (format
                     "count of rows where (= (%s date) %s) should be %d"
                     (name unit)
                     filter-value
                     expected-count))))))))))

(deftest ^:parallel native-query-datetime-filter-test
  (mt/test-drivers (mt/normal-drivers-with-feature :native-parameters)
    (testing "Field Filters with datetime values should behave like gui questions (#33492)"
      (are [native-type native-value mbql-filter expected-row-count]
           (let [mbql-count   (->> (mt/mbql-query orders {:aggregation [[:count]]
                                                          :filter      mbql-filter})
                                   qp/process-query
                                   (mt/formatted-rows [int]))
                 native-count (->> {:database   (mt/id)
                                    :type       :native
                                    :native     (assoc (mt/count-with-field-filter-query driver/*driver* :orders :created_at)
                                                       :template-tags {"created_at"
                                                                       {:name         "created_at"
                                                                        :display-name "Created At"
                                                                        :type         :dimension
                                                                        :widget-type  native-type
                                                                        :field-id     (mt/id :orders :created_at)}})
                                    :parameters [{:type   native-type
                                                  :name   "created_at"
                                                  :target [:dimension [:template-tag "created_at"]]
                                                  :value  native-value}]}
                                   qp/process-query
                                   (mt/formatted-rows [int]))]
             (is (= [[expected-row-count]] native-count))
             (is (= mbql-count native-count)))

        :date/range
        "2020-03-04~2020-03-04"
        [:between !day.created_at "2020-03-04" "2020-03-04"]
        13

        :date/range
        "2020-03-04T07:19:00~2020-03-04T07:20:00"
        [:between !minute.created_at "2020-03-04T07:19:00" "2020-03-04T07:20:00"]
        2

        :date/all-options
        "2020-03-04~2020-03-04"
        [:between !day.created_at "2020-03-04" "2020-03-04"]
        13

        :date/all-options
        "2020-03-04T07:19:00~2020-03-04T07:20:00"
        [:between !minute.created_at "2020-03-04T07:19:00" "2020-03-04T07:20:00"]
        2

        :date/single
        "2020-03-04"
        [:= !day.created_at "2020-03-04"]
        13

        :date/single
        "2020-03-04T07:20:00"
        [:= !minute.created_at "2020-03-04T07:20"]
        2))))

(deftest day-of-week-custom-start-of-week-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "`:day-of-week` bucketing should respect the `start-of-week` Setting (#13604)"
      (testing "filter by `:day-of-week` should work correctly (#15044)"
        (doseq [[day [thursday-day-of-week saturday-day-of-week]] {:sunday [5 7]
                                                                   :monday [4 6]
                                                                   :tuesday [3 5]}]
          (mt/with-temporary-setting-values [start-of-week day]
            (is (= (sort-by
                    first
                    [[thursday-day-of-week 2]
                     [saturday-day-of-week 1]])
                   (mt/formatted-rows
                    [int int]
                    (mt/run-mbql-query checkins
                      {:aggregation [[:count]]
                       :breakout [!day-of-week.date]
                       :filter [:between $date "2013-01-03" "2013-01-20"]}))))))))))

(deftest first-day-of-week-for-day-of-week-bucketing-test
  (testing "First day of week for `:day-of-week` bucketing should be the consistent (#17801)"
    (mt/test-drivers (mt/normal-drivers-with-feature :basic-aggregations)
      (let [query (mt/mbql-query checkins
                    {:aggregation [[:count]]
                     :breakout [!day-of-week.date]})]
        (doseq [[first-day-of-week expected-rows] {:sunday [[1 135] [2 143] [3 153] [4 136] [5 139] [6 160] [7 134]]
                                                   :monday [[1 143] [2 153] [3 136] [4 139] [5 160] [6 134] [7 135]]
                                                   :tuesday [[1 153] [2 136] [3 139] [4 160] [5 134] [6 135] [7 143]]
                                                   :wednesday [[1 136] [2 139] [3 160] [4 134] [5 135] [6 143] [7 153]]
                                                   :thursday [[1 139] [2 160] [3 134] [4 135] [5 143] [6 153] [7 136]]
                                                   :friday [[1 160] [2 134] [3 135] [4 143] [5 153] [6 136] [7 139]]
                                                   :saturday [[1 134] [2 135] [3 143] [4 153] [5 136] [6 139] [7 160]]}]
          (mt/with-temporary-setting-values [start-of-week first-day-of-week]
            (mt/with-native-query-testing-context query
              (is (= expected-rows
                     (mt/formatted-rows
                      [int int] (qp/process-query query)))))))))))

(deftest ^:parallel filter-by-current-quarter-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "Should be able to filter by current quarter (#20683)"
      (let [query (mt/mbql-query checkins
                    {:aggregation [[:count]]
                     :filter [:= !quarter.date [:relative-datetime :now]]})]
        (mt/with-native-query-testing-context query
          (is (= (if (driver/database-supports? driver/*driver* ::empty-results-wrong-because-of-issue-5419 (mt/db))
                   []
                   [[0]])
                 (mt/formatted-rows
                  [int] (qp/process-query query)))))))))

(deftest ^:parallel filter-by-expression-time-interval-test
  (testing "Datetime expressions can filter to a date range (#33528)"
    (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
      (mt/dataset date-bucketing-test/checkins:1-per-day
        (let [mp (mt/metadata-provider)
              query (as-> (lib/query mp (lib.metadata/table mp (mt/id :checkins))) $q
                      (lib/expression $q "customdate" (m/find-first (comp #{(mt/id :checkins :timestamp)} :id) (lib/visible-columns $q)))
                      (lib/filter $q (lib/time-interval (lib/expression-ref $q "customdate") :current :week)))
              mbql-query (mt/mbql-query
                           checkins
                           {:expressions {"customdate" $timestamp}
                            :filter [:time-interval [:expression "customdate" {:base-type :type/DateTime}] :current :week]})
              processed (qp/process-query query)
              mbql-processed (qp/process-query mbql-query)]
          ;; Test both path ways since only mbql-queries were affected.
          (is (= 7 (count (mt/rows processed))))
          (is (= 7 (count (mt/rows mbql-processed))))
          (is (= (get-in (qp/process-query mbql-query) [:data :native_form])
                 (get-in (qp/process-query (lib.convert/->mbql5 mbql-query)) [:data :native_form])
                 (get-in (qp/process-query query) [:data :native_form]))))))))

(deftest ^:parallel filter-by-expression-relative-time-interval-test
  (testing "Datetime expressions can filter to a date range"
    (mt/test-drivers
      (mt/normal-drivers-with-feature :date-arithmetics :test/dynamic-dataset-loading)
      (mt/dataset checkins:1-per-day:60
        (let [mp (mt/metadata-provider)
              query (as-> (lib/query mp (lib.metadata/table mp (mt/id :checkins))) $q
                      (lib/expression $q "customdate" (m/find-first (comp #{(mt/id :checkins :timestamp)} :id)
                                                                    (lib/visible-columns $q)))
                      (lib/filter $q (lib/relative-time-interval
                                      (lib/expression-ref $q "customdate") -1 :week -1 :week)))
              mbql-query (mt/mbql-query
                           checkins
                           {:expressions {"customdate" $timestamp}
                            :filter [:relative-time-interval
                                     [:expression "customdate" {:base-type :type/DateTime}] -1 :week -1 :week]})
              processed (qp/process-query query)
              mbql-processed (qp/process-query mbql-query)]
          (is (= 7 (count (mt/rows processed))))
          (is (= 7 (count (mt/rows mbql-processed))))
          (is (= (get-in (qp/process-query mbql-query) [:data :native_form])
                 (get-in (qp/process-query (lib.convert/->mbql5 mbql-query)) [:data :native_form])
                 (get-in (qp/process-query query) [:data :native_form]))))))))

;; TODO -- is this really date BUCKETING? Does this BELONG HERE?!
(deftest june-31st-test
  (testing "What happens when you try to add 3 months to March 31st? It should still work (#10072, #21968, #21969)"
    (mt/with-report-timezone-id! "UTC"
      ;; only testing the SQL drivers for now since I'm not 100% sure how to mock this for everyone else. Maybe one day
      ;; when we support expressions like `+` for temporal types we can do an `:absolute-datetime` plus
      ;; `:relative-datetime` expression and do this directly in MBQL.
      (mt/test-drivers (filter #(isa? driver/hierarchy (driver/the-initialized-driver %) :sql)
                               (mt/normal-drivers))
        (mt/with-metadata-provider (mt/id)
          (doseq [[n unit] [[3 :month]
                            [1 :quarter]]
                  t [#t "2022-03-31"
                     #t "2022-03-31T00:00:00"
                     #t "2022-03-31T00:00:00-00:00"]]
            (testing (format "%d %s ^%s %s" n unit (.getCanonicalName (class t)) (pr-str t))
              (let [march-31 (sql.qp/->honeysql driver/*driver* [:absolute-datetime {} t :day])
                    june-31 (sql.qp/add-interval-honeysql-form driver/*driver* march-31 n unit)
                    checkins (mt/with-metadata-provider (mt/id)
                               (sql.qp/->honeysql driver/*driver* (lib.metadata/table (qp.store/metadata-provider) (mt/id :checkins))))
                    honeysql {:select [[june-31 :june_31]]
                              :from [[checkins]]}
                    honeysql (sql.qp/apply-top-level-clause driver/*driver* :limit honeysql {:limit 1})
                    [sql & args] (sql.qp/format-honeysql driver/*driver* honeysql)
                    query (mt/native-query {:query sql, :params args})]
                (mt/with-native-query-testing-context query
                  (is (re= (u.regex/rx #"^2022-"
                                       ;; We don't really care if someone returns June 29th or 30th or July 1st here. I
                                       ;; guess you could make a case for either June 30th or July 1st. I don't really know
                                       ;; how you can get June 29th from this, but that's what Vertica returns. :shrug: The
                                       ;; main thing here is that it's not barfing.
                                       [:or [:and "06-" [:or "29" "30"]] "07-01"]
                                       ;; We also don't really care if this is returned as a date or a timestamp with or
                                       ;; without time zone.
                                       [:? [:or "T" #"\s"] "00:00:00" [:? "Z"]])
                           (first (mt/first-row (qp/process-query query))))))))))))))

(deftest ^:mb/report-timezone-parallel date-bucketed-values-through-aggregation-test
  (mt/test-drivers (into #{}
                         (remove qp.test-util/tz-shifted-driver-bug?)
                         (mt/normal-drivers-with-feature :nested-queries :set-timezone))
    ;; no daylight saving, and a negative offset: a date taken as midnight UTC falls on the day before
    (mt/with-report-timezone-id! "America/Phoenix"
      (let [mp       (mt/metadata-provider)
            orders   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
            col      (fn [query column-name]
                       (lib.tu.notebook/find-col-with-spec query (lib/visible-columns query) {} {:name column-name}))
            user-id  (mt/format-name "user_id")
            ;; each person's first and last orders, at `unit`
            people   (fn [unit]
                       (let [query (-> orders
                                       (lib/aggregate (lib/count))
                                       (lib/breakout (col orders user-id))
                                       (lib/breakout (lib/with-temporal-bucket (col orders (mt/format-name "created_at"))
                                                       unit))
                                       lib/append-stage)
                             truncated (col query (mt/format-name "created_at"))]
                         (-> query
                             (lib/aggregate (lib/min truncated))
                             (lib/aggregate (lib/max truncated))
                             (lib/breakout (col query user-id))
                             lib/append-stage)))
            ;; the same, from the dataset definition: user ID -> [first last]
            expected (let [{:keys [table-definitions]} (tx/get-dataset-definition defs/test-data)
                           {:keys [field-definitions rows]} (m/find-first (comp #{"orders"} :table-name)
                                                                          table-definitions)
                           field-index (into {} (map-indexed (fn [i {:keys [field-name]}] [field-name i]))
                                             field-definitions)]
                       (fn [unit]
                         (-> (group-by #(nth % (field-index "user_id")) rows)
                             (update-vals (fn [person-rows]
                                            (let [dates (for [row person-rows]
                                                          (u.date/truncate {:start-of-week :sunday}
                                                                           (-> (nth row (field-index "created_at"))
                                                                               (t/with-zone-same-instant "America/Phoenix")
                                                                               t/local-date)
                                                                           unit))]
                                              [(apply t/min dates) (apply t/max dates)]))))))
            ->date   (comp t/local-date u.date/parse str)]
        (doseq [unit [:week :month :quarter :year]]
          (testing (str "orders bucketed by " unit)
            (let [query (people unit)]
              (testing "first orders re-bucketed by week"
                (is (= (->> (vals (expected unit))
                            (map #(u.date/truncate {:start-of-week :sunday} (first %) :week))
                            frequencies
                            (sort-by key))
                       (mt/formatted-rows
                        [->date int]
                        (qp/process-query (-> query
                                              (lib/aggregate (lib/count))
                                              (lib/breakout (lib/with-temporal-bucket (col query "min") :week))))))))
              (when (driver/database-supports? driver/*driver* :datetime-diff (mt/db))
                (testing "weeks between first and last orders"
                  (let [query (lib/expression query "weeks" (lib/expression-clause
                                                             :datetime-diff
                                                             [(col query "min") (col query "max") :week]
                                                             nil))]
                    (is (= (sort (for [[person [first-date last-date]] (expected unit)]
                                   [person (quot (t/time-between first-date last-date :days) 7)]))
                           (mt/formatted-rows
                            [int int]
                            (qp/process-query (-> query
                                                  (lib/with-fields [(col query user-id)
                                                                    (lib/expression-ref query "weeks")])
                                                  (lib/order-by (col query user-id)))))))))))))))))
