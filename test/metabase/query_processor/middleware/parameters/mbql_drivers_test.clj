(ns ^:mb/driver-tests metabase.query-processor.middleware.parameters.mbql-drivers-test
  "The tests from [[metabase.query-processor.middleware.parameters.mbql-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.query-processor.middleware.parameters.mbql-drivers-test]}
                                                            metabase.test.data/query          {:namespaces [metabase.query-processor.middleware.parameters.mbql-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.middleware.parameters.mbql-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor.middleware.parameters.mbql-test :as mbql-test]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                END-TO-END TESTS                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

;; for some reason param substitution tests fail on Redshift so just don't run those for now
(defn- params-test-drivers []
  (disj (mt/normal-drivers) :redshift))

(deftest date-ranges-e2e-test
  (mt/test-drivers (params-test-drivers)
    (testing "check that date ranges work correctly"
      ;; Prevent an issue with Snowflake were a previous connection's report-timezone setting can affect this test's
      ;; results
      ;; TODO: Verify we still need the following expression in place. PR #36858 may have addressed that.
      ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
      #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
      (when (= :snowflake driver/*driver*)
        (driver/notify-database-updated driver/*driver* (mt/id)))
      (is (=? [[29]]
              (mt/formatted-rows
               [int]
               (qp/process-query
                (mt/query checkins
                  {:query      {:aggregation [[:count]]}
                   :parameters [{:id   "abc123"
                                 :name   "foo"
                                 :type   "date"
                                 :target [:dimension $date]
                                 :value  "2015-04-01~2015-05-01"}]}))))))))

(deftest ^:parallel ids-e2e-test
  (mt/test-drivers (params-test-drivers)
    (testing "check that IDs work correctly"
      (doseq [[message value] {"passed in as numbers" 100
                               "passed in as strings" "100"}]
        (testing message
          (is (=? [[1]]
                  (mt/formatted-rows
                   [int]
                   (qp/process-query
                    (mt/query checkins
                      {:query      {:aggregation [[:count]]}
                       :parameters [{:id   "abc123"
                                     :name   "foo"
                                     :type   :number
                                     :target [:dimension $id]
                                     :value  value}]}))))))))))

(deftest ^:parallel categories-e2e-test
  (mt/test-drivers (params-test-drivers)
    (testing "check that Categories work correctly (passed in as strings, as the frontend is wont to do; should get converted)"
      (is (=? [[6]]
              (mt/formatted-rows
               [int]
               (qp/process-query
                (mt/query venues
                  {:query      {:aggregation [[:count]]}
                   :parameters [{:name   "price"
                                 :type   :category
                                 :target $price
                                 :value  "4"}]}))))))))

(deftest ^:parallel operations-e2e-test
  (mt/test-drivers (params-test-drivers)
    (testing "check that operations works correctly"
      (let [f #(mt/formatted-rows
                [int]
                (qp/process-query %))]
        (testing "binary numeric"
          (is (=? [[78]]
                  (f (mt/query venues
                       {:query      {:aggregation [[:count]]}
                        :parameters [{:name   "price"
                                      :type   :number/between
                                      :target $price
                                      :value [2 5]}]})))))))))

(deftest ^:parallel operations-e2e-test-2
  (mt/test-drivers (params-test-drivers)
    (testing "check that operations works correctly"
      (let [f #(mt/formatted-rows
                [int]
                (qp/process-query %))]
        (testing "unary string"
          (is (=? (mbql-test/operations-e2e-test-2-expected-rows driver/*driver*)
                  (f (mt/query venues
                       {:query      {:aggregation [[:count]]}
                        :parameters [{:name   "name"
                                      :type   :string/starts-with
                                      :target $name
                                      :value ["B"]}]})))))))))

(deftest ^:parallel basic-where-test
  (mt/test-drivers (params-test-drivers)
    (testing "test that we can inject a basic `WHERE field = value` type param"
      (testing "`:id` param type"
        (is (=? [[9 "Nils Gotam"]]
                (mt/formatted-rows
                 [int str]
                 (qp/process-query
                  (mt/query users
                    {:parameters [{:name   "id"
                                   :type   "id"
                                   :target $id
                                   :value  9}]})))))))))

(deftest ^:parallel basic-where-test-2
  (mt/test-drivers (params-test-drivers)
    (testing "test that we can inject a basic `WHERE field = value` type param"
      (testing "`:category` param type"
        (is (=? [[6]]
                (mt/formatted-rows
                 [int]
                 (qp/process-query
                  (mt/query venues
                    {:query      {:aggregation [[:count]]}
                     :parameters [{:name   "price"
                                   :type   :category
                                   :target $price
                                   :value  4}]})))))))))

(deftest ^:parallel basic-where-test-3
  (mt/test-drivers (params-test-drivers)
    (testing "test that we can inject a basic `WHERE field = value` type param"
      (testing "`:number/>=` param type"
        (is (=? [[78]]
                (mt/formatted-rows
                 [int]
                 (qp/process-query
                  (mt/query venues
                    {:query      {:aggregation [[:count]]}
                     :parameters [{:name   "price"
                                   :type   :number/>=
                                   :target $price
                                   :value  [2]}]})))))))))

;; Make sure that *multiple* values work. This feature was added in 0.28.0. You are now allowed to pass in an array of
;; parameter values instead of a single value, which should stick them together in a single MBQL `:=` clause, which
;; ends up generating a SQL `*or*` clause
(deftest ^:parallel multiple-values-test
  (testing "Make sure that *multiple* values work."
    (mt/test-drivers (params-test-drivers)
      (let [query (mt/query venues
                    {:query      {:aggregation [[:count]]}
                     :parameters [{:name   "price"
                                   :type   :category
                                   :target $price
                                   :value  [3 4]}]})]
        (is (=? [[19]]
                (mt/formatted-rows
                 [int]
                 (qp/process-query query))))))))

(deftest ^:parallel multiple-values-test-3
  (testing "Make sure multiple values with operators works"
    (mt/test-drivers (params-test-drivers)
      (let [query (mt/query venues
                    {:query      {:aggregation [[:count]]}
                     :parameters [{:name   "price"
                                   :type   :number/between
                                   :target $price
                                   :value  [3 4]}]})]
        (is (=? [[19]]
                (mt/formatted-rows
                 [int]
                 (qp/process-query query))))))))

(deftest ^:parallel handle-fk-forms-test
  (mt/test-drivers (params-test-drivers)
    (when (driver.u/supports? driver/*driver* :left-join (mt/db))
      (testing "Make sure we properly handle paramters that have `fk->` forms in `:dimension` targets (#9017)"
        (is (=? [[31 "Bludso's BBQ" 5 33.8894 -118.207 2]
                 [32 "Boneyard Bistro" 5 34.1477 -118.428 3]
                 [33 "My Brother's Bar-B-Q" 5 34.167 -118.595 2]
                 [35 "Smoke City Market" 5 34.1661 -118.448 1]
                 [37 "bigmista's barbecue" 5 34.118 -118.26 2]
                 [38 "Zeke's Smokehouse" 5 34.2053 -118.226 2]
                 [39 "Baby Blues BBQ" 5 34.0003 -118.465 2]]
                (mt/formatted-rows
                 :venues
                 (qp/process-query
                  (mt/query venues
                    {:query      {:order-by [[:asc $id]]}
                     :parameters [{:type   :id
                                   :target [:dimension $category_id->categories.name]
                                   :value  ["BBQ"]}]})))))))))

(deftest ^:parallel handle-fk-forms-test-2
  (mt/test-drivers (params-test-drivers)
    (when (driver.u/supports? driver/*driver* :left-join (mt/db))
      (testing "Operators work on fk"
        (is (=? [[31 "Bludso's BBQ" 5 33.8894 -118.207 2]
                 [32 "Boneyard Bistro" 5 34.1477 -118.428 3]
                 [33 "My Brother's Bar-B-Q" 5 34.167 -118.595 2]
                 [35 "Smoke City Market" 5 34.1661 -118.448 1]
                 [37 "bigmista's barbecue" 5 34.118 -118.26 2]
                 [38 "Zeke's Smokehouse" 5 34.2053 -118.226 2]
                 [39 "Baby Blues BBQ" 5 34.0003 -118.465 2]]
                (mt/formatted-rows
                 :venues
                 (qp/process-query
                  (mt/query venues
                    {:query      {:order-by [[:asc $id]]}
                     :parameters [{:type   :string/starts-with
                                   :target [:dimension $category_id->categories.name]
                                   :value  ["BB"]}]})))))))))
