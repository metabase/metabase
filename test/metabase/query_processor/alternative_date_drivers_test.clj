(ns ^:mb/driver-tests metabase.query-processor.alternative-date-drivers-test
  "The tests from [[metabase.query-processor.alternative-date-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.alternative-date-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.alternative-date-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.alternative-date-test :as alternative-date-test]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(deftest ^:parallel microseconds-test
  (mt/test-drivers (mt/normal-drivers)
    (mt/dataset alternative-date-test/toucan-ms-incidents
      (is (= (alternative-date-test/microseconds-test-expected-rows driver/*driver*)
             (sort-by first (mt/formatted-rows
                             [int int str]
                             (mt/run-mbql-query incidents))))))))

(deftest filter-test
  (mt/test-drivers (mt/normal-drivers)
    (mt/dataset sad-toucan-incidents
      (let [query (mt/mbql-query incidents
                    {:filter   [:= !day.timestamp "2015-06-02"]
                     :order-by [[:asc $timestamp]]})]
        ;; There's a race condition with this test. If we happen to grab a connection that is in a session with the
        ;; timezone set to pacific, we'll get 9 results even when the above if statement is true. It seems to be pretty
        ;; rare, but explicitly specifying UTC will make the issue go away
        (mt/with-temporary-setting-values [report-timezone "UTC"]
          (testing "There were 10 'sad toucan incidents' on 2015-06-02 in UTC"
            (mt/with-native-query-testing-context query
              (is (= 10
                     (count (mt/rows (qp/process-query query))))))))))))

(deftest results-test
  (mt/test-drivers (mt/normal-drivers)
    (mt/with-temporary-setting-values [report-timezone "America/Los_Angeles"]
      (mt/dataset sad-toucan-incidents
        (is (= (alternative-date-test/results-test-expected-rows driver/*driver*)
               (mt/formatted-rows
                [identity int]
                (mt/run-mbql-query incidents
                  {:aggregation [[:count]]
                   :breakout    [$timestamp]
                   :limit       10}))))))))

(deftest ^:parallel substitute-native-parameters-test
  (mt/test-drivers (mt/normal-drivers-with-feature :native-parameters)
    (testing "Make sure `:date/range` SQL field filters work correctly with UNIX timestamps (#11934)"
      (mt/dataset tupac-sightings
        (let [query (mt/native-query
                     (merge (mt/count-with-field-filter-query driver/*driver* :sightings :timestamp)
                            (mt/$ids sightings
                              {:template-tags {"timestamp" {:name         "timestamp"
                                                            :display-name "Sighting Timestamp"
                                                            :type         :dimension
                                                            :field-id     %timestamp
                                                            :widget-type  :date/range}}
                               :parameters    [{:type   :date/range
                                                :target [:dimension [:template-tag "timestamp"]]
                                                :value  "2014-02-01~2015-02-29"}]})))]
          (testing (format "\nquery = %s" (u/pprint-to-str query))
            (is (= [[41]]
                   (mt/formatted-rows
                    [int]
                    (qp/process-query query))))))))))

;;; TODO -- instead of having 5 different hardcoded versions of the test, maybe we should make a `iso-8601-text-fields`
;;; multimethod with a `:default` implementation and different driver implementations as needed so third-party driver
;;; authors can pass this test too.
(deftest ^:parallel iso-8601-text-fields
  (testing "text fields with semantic_type :type/ISO8601DateTimeString"
    (testing "return as dates"
      (mt/test-drivers (mt/normal-drivers)
        (mt/dataset alternative-date-test/string-times
          (let [query (alternative-date-test/iso-8601-text-fields-query driver/*driver*)]
            (mt/with-native-query-testing-context query
              (is (= (alternative-date-test/iso-8601-text-fields-expected-rows driver/*driver*)
                     ;; string-times dataset has three text fields, ts, d, t for timestamp, date, and time
                     (mt/rows (qp/process-query query)))))))))))

(defmethod driver/database-supports? [::driver/driver ::iso-8601-test-fields-are-queryable]
  [_driver _feature _database]
  true)

;;; TODO: why does this fail on oracle? gives a NPE
(doseq [driver [:oracle :sparksql]]
  (defmethod driver/database-supports? [driver ::iso-8601-test-fields-are-queryable]
    [_driver _feature _database]
    false))

(deftest ^:parallel iso-8601-text-fields-should-be-queryable-datetime-test
  (testing "text fields with semantic_type :type/ISO8601DateTimeString"
    (testing "are queryable as dates"
      (mt/dataset alternative-date-test/string-times
        (testing "a datetime field"
          (mt/test-drivers (mt/normal-drivers-with-feature ::iso-8601-test-fields-are-queryable)
            (let [query (alternative-date-test/iso-8601-text-fields-should-be-queryable-datetime-test-query driver/*driver*)]
              (mt/with-native-query-testing-context query
                (is (= 1
                       (->> (qp/process-query query)
                            mt/rows
                            count)))))))))))

(defmethod driver/database-supports? [::driver/driver ::parse-string-to-date]
  [_driver _feature _database]
  true)

;;; MongoDB does not support parsing strings as dates
(defmethod driver/database-supports? [:mongo ::parse-string-to-date]
  [_driver _feature _database]
  false)

(deftest ^:parallel iso-8601-text-fields-should-be-queryable-date-test
  (testing "text fields with semantic_type :type/ISO8601DateTimeString"
    (testing "are queryable as dates"
      (mt/dataset alternative-date-test/string-times
        (testing "a date field"
          (mt/test-drivers (mt/normal-drivers-with-feature ::iso-8601-test-fields-are-queryable ::parse-string-to-date)
            (is (= 1
                   (->> (mt/run-mbql-query times
                          {:fields [$d]
                           :filter [:= !day.d "2008-10-19"]})
                        mt/rows
                        count)))))))))

(deftest ^:parallel yyyymmddhhmmss-binary-dates
  (mt/test-drivers (mt/normal-drivers-with-feature :metabase.query-processor.alternative-date-test/yyyymmddhhss-binary-timestamps)
    (mt/dataset alternative-date-test/yyyymmddhhss-binary-times
      (is (= (alternative-date-test/yyyymmddhhmmss-binary-dates-expected-rows driver/*driver*)
             (sort-by
              first
              (mt/rows
               (qp/process-query
                (assoc (mt/mbql-query times)
                       :middleware {:format-rows? false})))))))))

;; Make a fake feature just for tests
(defmethod driver/database-supports? [::driver/driver ::yyyymmddhhss-string-timestamps]
  [_driver _feature _database]
  true)

(deftest ^:parallel yyyymmddhhmmss-dates
  (mt/test-drivers (mt/normal-drivers-with-feature ::yyyymmddhhss-string-timestamps)
    (mt/dataset alternative-date-test/yyyymmddhhss-times
      (is (= (alternative-date-test/yyyymmddhhmmss-dates-expected-rows driver/*driver*)
             ;; string-times dataset has three text fields, ts, d, t for timestamp, date, and time
             (sort-by
              first
              (mt/rows (qp/process-query
                        (assoc (mt/mbql-query times)
                               :middleware {:format-rows? false})))))))))

(deftest ^:parallel yyyymmddhhmmss-binary-dates-iso
  (mt/test-drivers (mt/normal-drivers-with-feature :metabase.query-processor.alternative-date-test/yyyymmddhhss-binary-timestamps)
    (mt/dataset alternative-date-test/iso-binary-coercion
      (is (= (alternative-date-test/binary-dates-expected-rows-iso driver/*driver*)
             (sort-by
              first
              (mt/rows
               (qp/process-query
                (assoc (mt/mbql-query times)
                       :middleware {:format-rows? false})))))))))

(deftest ^:parallel no-binary-drivers-throws-exception
  (mt/test-drivers (mt/normal-drivers-with-feature :metabase.query-processor.alternative-date-test/no-binary-coercion)
    (doseq [coercion-strategy [:Coercion/YYYYMMDDHHMMSSBytes->Temporal
                               :Coercion/ISO8601Bytes->Temporal]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not support"
                            (sql.qp/cast-temporal-byte driver/*driver* coercion-strategy nil))))))

(deftest ^:parallel unix-timestamp-columns-stay-temporal-in-saved-question-metadata-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expressions/date :nested-queries)
    (mt/dataset sad-toucan-incidents
      (let [mp (mt/metadata-provider)
            timestamp (lib.metadata/field mp (mt/id :incidents :timestamp))
            source-query (-> (lib/query mp (lib.metadata/table mp (mt/id :incidents)))
                             (lib/expression "day" (lib/date timestamp)))
            source-metadata (-> (qp/process-query source-query) :data :results_metadata :columns)
            card-metadata {:cards [{:id 1
                                    :dataset-query source-query
                                    :result-metadata source-metadata}]}
            card-mp (lib.tu/mock-metadata-provider mp card-metadata)
            card-query     (lib/query card-mp (lib.metadata/card card-mp 1))
            temporal-col-names (fn [cols]
                                 (into #{}
                                       (for [col   cols
                                             :let  [col-name (u/lower-case-en (:name col))]
                                             :when (and (#{"timestamp" "day"} col-name)
                                                        (isa? (:effective_type col) :type/Temporal))]
                                         col-name)))]
        (testing "the result metadata on the source query should keep the temporal types"
          (is (= #{"timestamp" "day"}
                 (temporal-col-names source-metadata))))
        (testing "a query using the source query as its source should return temporal columns"
          (is (= #{"timestamp" "day"}
                 (temporal-col-names (mt/cols (qp/process-query card-query))))))))))
