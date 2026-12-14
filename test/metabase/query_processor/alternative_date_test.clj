(ns metabase.query-processor.alternative-date-test
  "Tests for columns that mimic dates: integral types as UNIX timestamps and string columns as ISO8601DateTimeString and
  related types."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.alternative-date-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.alternative-date-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.lib.core :as lib]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx])
  (:import
   (java.time OffsetDateTime ZonedDateTime)))

(set! *warn-on-reflection* true)

(deftest ^:parallel semantic-type->unix-timestamp-unit-test
  (testing "every descendant of `:Coercion/UNIXTime->Temporal` has a unit associated with it"
    (doseq [semantic-type (descendants :Coercion/UNIXTime->Temporal)]
      (is (sql.qp/semantic-type->unix-timestamp-unit semantic-type))))
  (testing "throws if argument is not a descendant of `:Coercion/UNIXTime->Temporal`"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Semantic type must be a UNIXTimestamp"
         (sql.qp/semantic-type->unix-timestamp-unit :type/Integer)))))

(mt/defdataset toucan-ms-incidents
  [["incidents" [{:field-name "severity"
                  :base-type  :type/Integer}
                 {:field-name        "timestamp"
                  :base-type         :type/BigInteger
                  :effective-type    :type/DateTime
                  :coercion-strategy :Coercion/UNIXMicroSeconds->DateTime}]
    [[4 1433587200000000]
     [0 1433965860000000]]]])

(deftest double-coercion-through-model
  (testing "Ensure that coerced values only get coerced once. #33861"
    (mt/dataset toucan-ms-incidents
      (let [mp (lib.tu/mock-metadata-provider
                (mt/metadata-provider)
                {:cards [{:id            1
                          :dataset-query {:database (mt/id)
                                          :type     :query
                                          :query    {:source-table (mt/id :incidents)}}}]})]
        (is (= [[1 4 "2015-06-06T10:40:00Z"]
                [2 0 "2015-06-10T19:51:00Z"]]
               (mt/rows
                (qp/process-query
                 (lib/query
                  mp
                  {:database (mt/id)
                   :type     :query
                   :query    {:source-table "card__1"}})))))))))

(defmulti microseconds-test-expected-rows
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod microseconds-test-expected-rows :default
  [_driver]
  [[1 4 "2015-06-06T10:40:00Z"]
   [2 0 "2015-06-10T19:51:00Z"]])

(defmethod microseconds-test-expected-rows :sqlite
  [_driver]
  [[1 4 "2015-06-06 10:40:00.000000"]
   [2 0 "2015-06-10 19:51:00.000000"]])

(defmulti results-test-expected-rows
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod results-test-expected-rows :default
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

(defmethod results-test-expected-rows :sqlite
  [_driver]
  [["2015-06-01"  6]
   ["2015-06-02" 10]
   ["2015-06-03"  4]
   ["2015-06-04"  9]
   ["2015-06-05"  9]
   ["2015-06-06"  8]
   ["2015-06-07"  8]
   ["2015-06-08"  9]
   ["2015-06-09"  7]
   ["2015-06-10"  9]])

;;; :type/ISO8601DateTimeString tests

(mt/defdataset just-dates
  [["just_dates" [{:field-name     "name"
                   :base-type      :type/Text
                   :effective-type :type/Text}
                  {:field-name        "ts"
                   :base-type         :type/Text
                   :effective-type    :type/DateTime
                   :coercion-strategy :Coercion/ISO8601->DateTime}
                  {:field-name        "d"
                   :base-type         :type/Text
                   :effective-type    :type/Date
                   :coercion-strategy :Coercion/ISO8601->Date}]
    [["foo" "2004-10-19 10:23:54" "2004-10-19"]
     ["bar" "2008-10-19 10:23:54" "2008-10-19"]
     ["baz" "2012-10-19 10:23:54" "2012-10-19"]]]])

(mt/defdataset string-times
  [["times" [{:field-name "name"
              :effective-type :type/Text
              :base-type :type/Text}
             {:field-name "ts"
              :base-type :type/Text
              :effective-type :type/DateTime
              :coercion-strategy :Coercion/ISO8601->DateTime}
             {:field-name "d"
              :base-type :type/Text
              :effective-type :type/Date
              :coercion-strategy :Coercion/ISO8601->Date}
             {:field-name "t"
              :base-type :type/Text
              :effective-type :type/Time
              :coercion-strategy :Coercion/ISO8601->Time}]
    [["foo" "2004-10-19 10:23:54" "2004-10-19" "10:23:54"]
     ["bar" "2008-10-19 10:23:54" "2008-10-19" "10:23:54"]
     ["baz" "2012-10-19 10:23:54" "2012-10-19" "10:23:54"]]]])

(defmulti iso-8601-text-fields-query
  "The query to run for the [[iso-8601-text-fields]] test below."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod iso-8601-text-fields-query :default
  [_driver]
  (assoc (mt/mbql-query times {:order-by [[:asc $id]]})
         :middleware {:format-rows? false}))

(defmethod iso-8601-text-fields-query :mongo
  [_driver]
  (assoc (mt/mbql-query times
           {:order-by [[:asc $id]], :fields [$ts]})
         :middleware {:format-rows? false}))

(doseq [driver [:oracle :sparksql]]
  (defmethod iso-8601-text-fields-query driver
    [_driver]
    (mt/dataset just-dates
      (assoc (mt/mbql-query just-dates {:order-by [[:asc $id]]})
             :middleware {:format-rows? false}))))

(defmethod iso-8601-text-fields-query :databricks
  [_driver]
  (mt/dataset
    just-dates
    (assoc (mt/mbql-query just_dates {:order-by [[:asc $id]]})
           :middleware {:format-rows? false})))

(defmulti iso-8601-text-fields-expected-rows
  "Expected rows for the [[iso-8601-text-fields]] test below."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod iso-8601-text-fields-expected-rows :default
  [_driver]
  [[1 "foo" #t "2004-10-19T10:23:54" #t "2004-10-19" #t "10:23:54"]
   [2 "bar" #t "2008-10-19T10:23:54" #t "2008-10-19" #t "10:23:54"]
   [3 "baz" #t "2012-10-19T10:23:54" #t "2012-10-19" #t "10:23:54"]])

;;; SparkSQL returns ZonedDateTime (which isn't really correct if we asked for :type/DateTime) and doesn't have a TIME
;;; type
(defmethod iso-8601-text-fields-expected-rows :sparksql
  [_driver]
  [[1 "foo" #t "2004-10-19T10:23:54Z[UTC]" #t "2004-10-19"]
   [2 "bar" #t "2008-10-19T10:23:54Z[UTC]" #t "2008-10-19"]
   [3 "baz" #t "2012-10-19T10:23:54Z[UTC]" #t "2012-10-19"]])

(defmethod iso-8601-text-fields-expected-rows :databricks
  [_driver]
  [[1 "foo" (t/offset-date-time #t "2004-10-19T10:23:54Z") #t "2004-10-19"]
   [2 "bar" (t/offset-date-time #t "2008-10-19T10:23:54Z") #t "2008-10-19"]
   [3 "baz" (t/offset-date-time #t "2012-10-19T10:23:54Z") #t "2012-10-19"]])

;;; oracle doesn't have a time type
(defmethod iso-8601-text-fields-expected-rows :oracle
  [_driver]
  [[1M "foo" #t "2004-10-19T10:23:54" #t "2004-10-19T00:00"]
   [2M "bar" #t "2008-10-19T10:23:54" #t "2008-10-19T00:00"]
   [3M "baz" #t "2012-10-19T10:23:54" #t "2012-10-19T00:00"]])

;;; sqlite returns as strings
(defmethod iso-8601-text-fields-expected-rows :sqlite
  [_driver]
  [[1 "foo" "2004-10-19 10:23:54" "2004-10-19" "10:23:54"]
   [2 "bar" "2008-10-19 10:23:54" "2008-10-19" "10:23:54"]
   [3 "baz" "2012-10-19 10:23:54" "2012-10-19" "10:23:54"]])

;;; mongo only supports datetime
(defmethod iso-8601-text-fields-expected-rows :mongo
  [_driver]
  [[(t/instant "2004-10-19T10:23:54Z")]
   [(t/instant "2008-10-19T10:23:54Z")]
   [(t/instant "2012-10-19T10:23:54Z")]])

(defmulti iso-8601-text-fields-should-be-queryable-datetime-test-query
  "Query to run for [[iso-8601-text-fields-should-be-queryable-datetime-test]]."
  {:arglists '([driver])}
  mt/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod iso-8601-text-fields-should-be-queryable-datetime-test-query :default
  [_driver]
  (mt/mbql-query times
    {:filter [:= !day.ts "2008-10-19"]}))

(defmethod iso-8601-text-fields-should-be-queryable-datetime-test-query :mongo
  [_driver]
  (mt/mbql-query times
    {:filter [:= !day.ts "2008-10-19"]
     :fields [$ts]}))

(defmethod iso-8601-text-fields-should-be-queryable-datetime-test-query :databricks
  [_driver]
  (mt/mbql-query
    times
    {:filter [:= !day.ts "2008-10-19"]
     :fields [$d $ts]}))

(mt/defdataset yyyymmddhhss-times
  [["times" [{:field-name "name"
              :effective-type :type/Text
              :base-type :type/Text}
             {:field-name "as_text"
              :base-type :type/Text
              :effective-type :type/DateTime
              :coercion-strategy :Coercion/YYYYMMDDHHMMSSString->Temporal}]
    [["foo" "20190421164300"]
     ["bar" "20200421164300"]
     ["baz" "20210421164300"]]]])

(mt/defdataset yyyymmddhhss-binary-times
  [["times" [{:field-name "name"
              :effective-type :type/Text
              :base-type :type/Text}
             {:field-name "as_bytes"
              :base-type {:natives {"postgres" "BYTEA"
                                    "h2"       "BYTEA"
                                    "motherduck" "BLOB"
                                    "mysql"    "VARBINARY(100)"
                                    "redshift" "VARBYTE"
                                    "presto-jdbc" "VARBINARY"
                                    "oracle" "BLOB"
                                    "sqlite" "BLOB"}}
              :effective-type :type/DateTime
              :coercion-strategy :Coercion/YYYYMMDDHHMMSSBytes->Temporal}]
    [["foo" (.getBytes "20190421164300")]
     ["bar" (.getBytes "20200421164300")]
     ["baz" (.getBytes "20210421164300")]]]])

;; we make a fake feature for the tests
(defmethod driver/database-supports? [::driver/driver ::yyyymmddhhss-binary-timestamps]
  [_driver _feature _database]
  true)

(doseq [driver #{:athena
                 :bigquery-cloud-sdk
                 :clickhouse
                 :databricks
                 :snowflake
                 :sparksql
                 :sqlserver
                 :vertica}]
  (defmethod driver/database-supports? [driver ::yyyymmddhhss-binary-timestamps]
    [_driver _feature _database]
    false))

(defmulti yyyymmddhhmmss-binary-dates-expected-rows
  "Expected rows for the [[yyyymmddhhmmss-binary-dates]] test below."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod yyyymmddhhmmss-binary-dates-expected-rows :default
  [_driver]
  :not-implemented)

(doseq [driver [:h2 :postgres :databricks :motherduck]]
  (defmethod yyyymmddhhmmss-binary-dates-expected-rows driver
    [_driver]
    [[1 "foo" (OffsetDateTime/from #t "2019-04-21T16:43Z")]
     [2 "bar" (OffsetDateTime/from #t "2020-04-21T16:43Z")]
     [3 "baz" (OffsetDateTime/from #t "2021-04-21T16:43Z")]]))

(doseq [driver [:mysql :sqlserver :presto-jdbc]]
  (defmethod yyyymmddhhmmss-binary-dates-expected-rows driver
    [_driver]
    [[1 "foo" #t "2019-04-21T16:43"]
     [2 "bar" #t "2020-04-21T16:43"]
     [3 "baz" #t "2021-04-21T16:43"]]))

(defmethod yyyymmddhhmmss-binary-dates-expected-rows :sqlite
  [_driver]
  [[1 "foo" "2019-04-21 16:43:00"]
   [2 "bar" "2020-04-21 16:43:00"]
   [3 "baz" "2021-04-21 16:43:00"]])

(defmethod yyyymmddhhmmss-binary-dates-expected-rows :mongo
  [_driver]
  [[1 "foo" (.toInstant #t "2019-04-21T16:43:00Z")]
   [2 "bar" (.toInstant #t "2020-04-21T16:43:00Z")]
   [3 "baz" (.toInstant #t "2021-04-21T16:43:00Z")]])

(defmethod yyyymmddhhmmss-binary-dates-expected-rows :oracle
  [_driver]
  [[1M "foo" #t "2019-04-21T16:43"]
   [2M "bar" #t "2020-04-21T16:43"]
   [3M "baz" #t "2021-04-21T16:43"]])

(defmulti yyyymmddhhmmss-dates-expected-rows
  "Expected rows for the [[yyyymmddhhmmss-dates]] test below."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod yyyymmddhhmmss-dates-expected-rows :mongo
  [_driver]
  [[1 "foo" (.toInstant #t "2019-04-21T16:43:00Z")]
   [2 "bar" (.toInstant #t "2020-04-21T16:43:00Z")]
   [3 "baz" (.toInstant #t "2021-04-21T16:43:00Z")]])

(doseq [driver [:mysql :sqlserver :bigquery-cloud-sdk :snowflake :vertica :presto-jdbc :starburst :athena]]
  (defmethod yyyymmddhhmmss-dates-expected-rows driver
    [_driver]
    [[1 "foo" #t "2019-04-21T16:43"]
     [2 "bar" #t "2020-04-21T16:43"]
     [3 "baz" #t "2021-04-21T16:43"]]))

(defmethod yyyymmddhhmmss-dates-expected-rows :sparksql
  [_driver]
  [[1 "foo" (ZonedDateTime/from #t "2019-04-21T16:43Z[UTC]")]
   [2 "bar" (ZonedDateTime/from #t "2020-04-21T16:43Z[UTC]")]
   [3 "baz" (ZonedDateTime/from #t "2021-04-21T16:43Z[UTC]")]])

(doseq [driver [:redshift]]
  (defmethod yyyymmddhhmmss-dates-expected-rows driver
    [_driver]
    [[1 "foo" (OffsetDateTime/from #t "2019-04-21T16:43Z[UTC]")]
     [2 "bar" (OffsetDateTime/from #t "2020-04-21T16:43Z[UTC]")]
     [3 "baz" (OffsetDateTime/from #t "2021-04-21T16:43Z[UTC]")]]))

(doseq [driver [:h2 :postgres :clickhouse :databricks :motherduck]]
  (defmethod yyyymmddhhmmss-dates-expected-rows driver
    [_driver]
    [[1 "foo" (OffsetDateTime/from #t "2019-04-21T16:43Z")]
     [2 "bar" (OffsetDateTime/from #t "2020-04-21T16:43Z")]
     [3 "baz" (OffsetDateTime/from #t "2021-04-21T16:43Z")]]))

(defmethod yyyymmddhhmmss-dates-expected-rows :oracle
  [_driver]
  [[1M "foo" #t "2019-04-21T16:43"]
   [2M "bar" #t "2020-04-21T16:43"]
   [3M "baz" #t "2021-04-21T16:43"]])

(defmethod yyyymmddhhmmss-dates-expected-rows :sqlite
  [_driver]
  [[1 "foo" "2019-04-21 16:43:00"]
   [2 "bar" "2020-04-21 16:43:00"]
   [3 "baz" "2021-04-21 16:43:00"]])

;; It's better to fail then test than get an error. This way, we can see the actual vs expected value.
(defmethod yyyymmddhhmmss-dates-expected-rows :default
  [_driver]
  :not-implemented)

(mt/defdataset iso-binary-coercion
  [["times" [{:field-name "name"
              :effective-type :type/Text
              :base-type :type/Text}
             {:field-name "as_bytes"
              :base-type {:natives {"postgres" "BYTEA"
                                    "h2"       "BYTEA"
                                    "motherduck" "BLOB"
                                    "mysql"    "VARBINARY(100)"
                                    "redshift" "VARBYTE"
                                    "presto-jdbc" "VARBINARY"
                                    "oracle" "BLOB"
                                    "sqlite" "BLOB"}}
              :effective-type :type/DateTime
              :coercion-strategy :Coercion/ISO8601Bytes->Temporal}]
    [["foo" (.getBytes "2019-04-21 16:43:00")]
     ["bar" (.getBytes "2020-04-21T16:43:00")]
     ["baz" (.getBytes "2021-04-21 16:43:00")]]]])

(defmulti binary-dates-expected-rows-iso
  "Expected rows for the [[datetime-binary-cast]] test below."
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod binary-dates-expected-rows-iso :default
  [_driver]
  :not-implemented)

(doseq [driver [:databricks]]
  (defmethod binary-dates-expected-rows-iso driver
    [_driver]
    [[1 "foo" (OffsetDateTime/from #t "2019-04-21T16:43Z")]
     [2 "bar" (OffsetDateTime/from #t "2020-04-21T16:43Z")]
     [3 "baz" (OffsetDateTime/from #t "2021-04-21T16:43Z")]]))

(doseq [driver [:mysql :sqlserver :presto-jdbc :postgres :h2 :motherduck]]
  (defmethod binary-dates-expected-rows-iso driver
    [_driver]
    [[1 "foo" #t "2019-04-21T16:43"]
     [2 "bar" #t "2020-04-21T16:43"]
     [3 "baz" #t "2021-04-21T16:43"]]))

(defmethod binary-dates-expected-rows-iso :sqlite
  [_driver]
  [[1 "foo" "2019-04-21 16:43:00"]
   [2 "bar" "2020-04-21 16:43:00"]
   [3 "baz" "2021-04-21 16:43:00"]])

(defmethod binary-dates-expected-rows-iso :mongo
  [_driver]
  [[1 "foo" (.toInstant #t "2019-04-21T16:43:00Z")]
   [2 "bar" (.toInstant #t "2020-04-21T16:43:00Z")]
   [3 "baz" (.toInstant #t "2021-04-21T16:43:00Z")]])

(defmethod binary-dates-expected-rows-iso :oracle
  [_driver]
  [[1M "foo" #t "2019-04-21T16:43"]
   [2M "bar" #t "2020-04-21T16:43"]
   [3M "baz" #t "2021-04-21T16:43"]])

(defmethod driver/database-supports? [::driver/driver ::no-binary-coercion]
  [driver _feature _database]
  (not (driver/database-supports? driver ::yyyymmddhhss-binary-timestamps)))
