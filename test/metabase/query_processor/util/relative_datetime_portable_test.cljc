(ns metabase.query-processor.util.relative-datetime-portable-test
  "Tests of [[metabase.query-processor.util.relative-datetime]] that run on the JVM and in ClojureScript, with the
  same expectations. [[metabase.query-processor.util.relative-datetime-test]] has the tests that need a database."
  (:require
   #?(:clj [metabase.test :as mt])
   [clojure.test :refer [deftest is testing]]
   [honey.sql :as sql]
   [java-time.api :as t]
   [metabase.driver.postgres]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.query-processor.lite :as qp.lite]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.query-processor.util.relative-datetime :as qp.relative-datetime]))

(comment metabase.driver.postgres/keep-me)

(defn- relative-datetime-at
  "The SQL and the parameters of a date `amount` of `unit` from the moment `instant`, for a PostgreSQL database of an
  instance with `settings`, compared with a column of `base-type`."
  [instant settings unit amount base-type]
  (let [database {:lib/type :metadata/database, :id 1, :engine :postgres}
        database (assoc database :features (driver.u/features :postgres database))
        query    (lib/named-references->query {:stages [{:source-table ["public" "orders"]}]} database nil settings)]
    (qp.lite/do-with-setup
     query
     (fn []
       (qp.timezone/do-with-pinned-now
        (t/instant instant)
        #(sql/format-expr (qp.relative-datetime/maybe-cacheable-relative-datetime-honeysql
                           :postgres unit amount :base-type base-type)))))))

(deftest ^:parallel computed-relative-datetime-test
  (testing "a date a number of days or more from now is worked out here, and is a parameter of the type of the column"
    ;; 2020-06-17 is a Wednesday
    (doseq [[[unit amount base-type] expected]
            {[:day -30 :type/DateTime]         "2020-05-18 00:00:00"
             [:day 0 :type/DateTime]           "2020-06-17 00:00:00"
             [:day -30 :type/Date]             "2020-05-18"
             [:day -30 :type/DateTimeWithTZ]   "2020-05-18 00:00:00Z"
             ;; a week starts on Sunday
             [:week 0 :type/Date]              "2020-06-14"
             [:week -1 :type/Date]             "2020-06-07"
             [:month 1 :type/Date]             "2020-07-01"
             [:quarter 0 :type/Date]           "2020-04-01"
             [:quarter -2 :type/DateTime]      "2019-10-01 00:00:00"
             [:year -1 :type/Date]             "2019-01-01"}]
      (testing (pr-str [unit amount base-type])
        (is (= ["CAST(? AS timestamp)" expected]
               (relative-datetime-at "2020-06-17T12:34:56Z" nil unit amount base-type))))))
  (testing "a date less than a day from now is worked out by the database, from the pinned moment"
    (is (= ["DATE_TRUNC('hour', (timestamp with time zone '2020-06-17 12:34:56.000 +00:00' + INTERVAL '-3 hour'))"]
           (relative-datetime-at "2020-06-17T12:34:56Z" nil :hour -3 :type/DateTime)))))

;;; not parallel: on the JVM the settings are those of the instance
(deftest computed-relative-datetime-settings-test
  (let [with-settings (fn [settings thunk]
                        #?(:clj  (mt/with-temporary-setting-values [report-timezone (:report-timezone settings)
                                                                    start-of-week   (:start-of-week settings :sunday)]
                                   (thunk))
                           :cljs (thunk)))]
    (testing "the date is that of the moment in the report timezone"
      ;; half past midnight in UTC is the day before in New York
      (let [settings {:report-timezone "America/New_York"}]
        (with-settings settings
          (fn []
            (is (= ["CAST(? AS timestamp)" "2020-06-16"]
                   (relative-datetime-at "2020-06-17T00:30:00Z" settings :day 0 :type/Date)))
            (is (= ["CAST(? AS timestamp)" "2020-06-16 00:00:00-04:00"]
                   (relative-datetime-at "2020-06-17T00:30:00Z" settings :day 0 :type/DateTimeWithTZ)))))))
    (testing "a week starts on the day that the instance starts it on"
      (let [settings {:start-of-week :thursday}]
        (with-settings settings
          (fn []
            (is (= ["CAST(? AS timestamp)" "2020-06-11"]
                   (relative-datetime-at "2020-06-17T12:00:00Z" settings :week 0 :type/Date)))))))))
