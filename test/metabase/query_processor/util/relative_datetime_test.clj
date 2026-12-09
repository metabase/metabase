(ns metabase.query-processor.util.relative-datetime-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.util.relative-datetime-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.util.relative-datetime-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.query-processor.util.relative-datetime :as qp.relative-datetime]
   [metabase.test :as mt]
   [metabase.test.util.timezone :as test.tz]))

(defn- run-native-query [sql & params]
  (-> (mt/native-query {:query sql
                        :params params})
      qp/process-query))

(defn- getdate-vs-ss-ts-test-thunk-generator!
  [unit value]
  (fn []
    ;; Pin both paths to the same instant in the results timezone. A database's live clock otherwise uses its
    ;; session timezone, which can differ from the timezone overrides exercised by these tests.
    (doseq [instant ["2026-11-29T01:30:00Z" "2026-11-29T12:30:00Z"]]
      (testing instant
        (qp.timezone/with-pinned-now (t/instant instant)
          (let [rel-dt-clause [:relative-datetime {} value unit]
                honey {:select [[(mt/with-dynamic-fn-redefs [qp.relative-datetime/use-server-side-relative-datetime? (constantly false)]
                                   (sql.qp/->honeysql driver/*driver* rel-dt-clause))]
                                [(sql.qp/->honeysql driver/*driver* rel-dt-clause)]]}
                sql (sql/format honey)
                result (apply run-native-query sql)
                [db-generated ss-generated] (-> result mt/rows first)]
            (is (= db-generated ss-generated))))))))

;; See #38779
(defmethod driver/database-supports? [::driver/driver ::server-side-relative-datetime]
  [_driver _feature _database]
  false)

(doseq [driver [:redshift :snowflake]]
  (defmethod driver/database-supports? [driver ::server-side-relative-datetime]
    [_driver _feature _database]
    true))

(deftest ^:mb/driver-tests server-side-relative-datetime-test
  (mt/test-drivers (mt/normal-drivers-with-feature ::server-side-relative-datetime)
    (testing "Values of getdate() and server side generated timestamp are equal"
      (mt/with-metadata-provider (mt/id)
        (let [test-thunk (getdate-vs-ss-ts-test-thunk-generator! :week -1)]
          (doseq [tz-setter [qp.test-util/do-with-report-timezone-id!
                             test.tz/do-with-system-timezone-id!
                             qp.test-util/do-with-database-timezone-id
                             qp.test-util/do-with-results-timezone-id]
                  timezone ["America/Los_Angeles"
                            "Europe/Prague"
                            "UTC"]]
            (testing (str tz-setter " " timezone)
              (tz-setter timezone test-thunk))))))))

(deftest ^:mb/driver-tests server-side-relative-datetime-multiple-tz-settings-test
  (mt/test-drivers (mt/normal-drivers-with-feature ::server-side-relative-datetime)
    (mt/with-metadata-provider (mt/id)
      (testing "Value of server side generated timestamp matches the one from getdate() with multiple timezone settings"
        (mt/with-results-timezone-id "UTC"
          (mt/with-database-timezone-id "America/Los_Angeles"
            (mt/with-report-timezone-id! "America/Los_Angeles"
              (mt/with-system-timezone-id! "Europe/Prague"
                (let [test-thunk (getdate-vs-ss-ts-test-thunk-generator! :week -1)]
                  (test-thunk))))))))))

(deftest ^:mb/driver-tests server-side-relative-datetime-various-units-test
  (mt/test-drivers (mt/normal-drivers-with-feature ::server-side-relative-datetime)
    (mt/with-metadata-provider (mt/id)
      (testing "Value of server side generated timestamp matches the one from getdate() with multiple timezone settings"
        (doseq [unit [:day :week :month :quarter :year]
                value [-30 0 7]
                :let [test-thunk (getdate-vs-ss-ts-test-thunk-generator! unit value)]]
          (test-thunk))))))

(deftest ^:mb/driver-tests server-side-relative-datetime-truncation-test
  (mt/test-drivers (mt/normal-drivers-with-feature ::server-side-relative-datetime)
    (testing "Datetime _truncation_ works correctly over different timezones"
      ;; Sunday is the first week day. System is in UTC and has 2014 Aug 10 Sunday 12:30:01 AM. Report is required
      ;; for New York, where there's still Saturday. So the time span that we'd like to see the results for
      ;; is 2014 Jul 27 12:00 AM <= x < 2014 Aug 03 12:00 AM. If we were using local date as a base
      ;; (in driver.snowflake/server-side-relative-datetime-honeysql-form), that would be correctly adjusted by the jdbc driver
      ;; to match timezone of the session. However that adjustment would come _after the truncation and addition_
      ;; that :relative-datetime does, hence would produce incorrect results. This test verifies the situation
      ;; is correctly handled.
      (mt/with-report-timezone-id! "America/New_York"
        (mt/with-system-timezone-id! "UTC"
          (mt/with-clock (t/zoned-date-time (t/local-date-time 2014 8 10 0 30 1 0) "UTC")
            (is (= [[13 "Dwight Gresham" "2014-08-01T10:30:00-04:00"]
                    [15 "Rüstem Hebel" "2014-08-01T12:45:00-04:00"]
                    [7 "Conchúr Tihomir" "2014-08-02T09:30:00-04:00"]
                    [6 "Shad Ferdynand" "2014-08-02T12:30:00-04:00"]]
                   (->> (mt/run-mbql-query
                          users
                          {:fields [$id $name $last_login]
                           :filter [:and
                                    [:>= $last_login [:relative-datetime -1 :week]]
                                    [:< $last_login [:relative-datetime 0 :week]]]
                           :order-by [[:asc $last_login]]})
                        (mt/formatted-rows [int str str]))))))))))

(deftest ^:parallel ^:mb/driver-tests text-to-date-coercion-relative-time-filter-test
  (testing "text fields that have been casted to dates can be filtered by relative time"
    (mt/with-clock #t "2025-01-30T12:00:00-00:00[UTC]"
      (mt/test-drivers (mt/normal-drivers-with-feature ::server-side-relative-datetime)
        (mt/dataset (mt/dataset-definition
                     "coerced-date-times-db"
                     [["coerced-date-times-table"
                       [{:field-name "text_date_time", :base-type :type/Text, :coercion-strategy :Coercion/ISO8601->DateTime, :effective-type :type/DateTime}
                        {:field-name "text_date", :base-type :type/Text, :coercion-strategy :Coercion/ISO8601->Date, :effective-type :type/Date}]
                       [["2025-01-30T12:00" "2025-01-30"]
                        ["2025-01-20T12:00" "2025-01-20"]
                        ["2025-01-10T12:00" "2025-01-10"]]]])
          (is (= [[1 "2025-01-30T12:00:00Z" "2025-01-30T00:00:00Z"]
                  [2 "2025-01-20T12:00:00Z" "2025-01-20T00:00:00Z"]]
                 (-> (mt/run-mbql-query coerced-date-times-table
                       {:filter [:and
                                 [:time-interval
                                  [:field (mt/id :coerced-date-times-table :text_date_time) {:base-type :type/Text}]
                                  -15 :day {:include-current true}]
                                 [:time-interval
                                  [:field (mt/id :coerced-date-times-table :text_date) {:base-type :type/Text}]
                                  -15 :day {:include-current true}]]})
                     mt/rows))))))))

(deftest server-side-relative-datetime-reads-the-pinned-clock-test
  (testing "a relative date computed in the JVM starts from the moment `with-pinned-now` fixed"
    (mt/with-driver :h2
      (mt/with-results-timezone-id "UTC"
        (let [thirty-days-ago #(-> (qp.relative-datetime/maybe-cacheable-relative-datetime-honeysql
                                    :h2 :day -30 :base-type :type/DateTime)
                                   sql/format-expr)]
          (is (= ["CAST(? AS timestamp)" "2020-05-18 00:00:00"]
                 (qp.timezone/with-pinned-now (t/instant "2020-06-17T12:00:00Z")
                   (thirty-days-ago))))
          (testing "control: unpinned, the real clock"
            (is (not= ["CAST(? AS timestamp)" "2020-05-18 00:00:00"] (thirty-days-ago)))))))))
