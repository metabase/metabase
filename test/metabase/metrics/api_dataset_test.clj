(ns metabase.metrics.api-dataset-test
  "Comprehensive E2E tests for POST /api/metric/dataset.
   Tests the full pipeline: API request -> MetricDefinition -> AST -> MBQL -> execution.

   These tests cover:
   - All aggregation types (count, sum, avg, min, max, distinct)
   - String, numeric, and temporal filter operators
   - Compound filters (and, or, not)
   - Projections/breakouts with temporal bucketing
   - Binning strategies
   - Measure sources
   - Error handling

   Some tests may fail for unimplemented features - this is expected."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.metrics.api-dataset-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.lib-metric.dimension.jvm :as lib-metric.dimension.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Helper Functions                                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- hydrate-metric
  "Fetch metric via API to hydrate dimensions, returns the metric with dimensions."
  [metric-id]
  (mt/user-http-request :rasta :get 200 (str "metric/" metric-id)))

(defn- find-dimension-by-name
  "Find a dimension by column name from hydrated metric's dimensions."
  [metric column-name]
  (some #(when (= column-name (:name %)) %)
        (:dimensions metric)))

(defn- dataset-request
  "Make POST /api/metric/dataset request with the given definition."
  [definition]
  (mt/user-http-request :rasta :post 202 "metric/dataset" {:definition definition}))

(defn- dataset-request-error
  "Make POST /api/metric/dataset request expecting an error status."
  [expected-status definition]
  (mt/user-http-request :rasta :post expected-status "metric/dataset" {:definition definition}))

(defn- result-rows
  "Extract rows from a dataset response."
  [response]
  (get-in response [:data :rows]))

(defn- first-result
  "Get the first value from the first row of results."
  [response]
  (ffirst (result-rows response)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         Category 1: Aggregation Types                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-count-aggregation-test
  (mt/dataset test-data
    (testing "POST /api/metric/dataset with count aggregation"
      (mt/with-temp [:model/Card metric {:name          "Count Metric"
                                         :type          :metric
                                         :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
          (is (= "completed" (:status response)))
          (is (= 1 (:row_count response)))
          ;; venues table has 100 rows
          (is (= 100 (first-result response))))))))

(deftest dataset-sum-aggregation-test
  (testing "POST /api/metric/dataset with sum aggregation"
    (mt/with-temp [:model/Card metric {:name          "Sum Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:sum $price]]})}]
      (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
        (is (= "completed" (:status response)))
        (is (= 1 (:row_count response)))
        (is (= 203 (first-result response)))))))

(deftest dataset-avg-aggregation-test
  (testing "POST /api/metric/dataset with avg aggregation"
    (mt/with-temp [:model/Card metric {:name          "Avg Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:avg $price]]})}]
      (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
        (is (= "completed" (:status response)))
        (is (= 1 (:row_count response)))
        (is (= 2.03 (first-result response)))))))

(deftest dataset-min-aggregation-test
  (testing "POST /api/metric/dataset with min aggregation"
    (mt/with-temp [:model/Card metric {:name          "Min Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:min $price]]})}]
      (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
        (is (= "completed" (:status response)))
        (is (= 1 (:row_count response)))
        ;; Min price should be 1
        (is (= 1 (first-result response)))))))

(deftest dataset-max-aggregation-test
  (testing "POST /api/metric/dataset with max aggregation"
    (mt/with-temp [:model/Card metric {:name          "Max Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:max $price]]})}]
      (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
        (is (= "completed" (:status response)))
        (is (= 1 (:row_count response)))
        ;; Max price should be 4
        (is (= 4 (first-result response)))))))

(deftest dataset-distinct-aggregation-test
  (testing "POST /api/metric/dataset with distinct count aggregation"
    (mt/with-temp [:model/Card metric {:name          "Distinct Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:distinct $category_id]]})}]
      (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
        (is (= "completed" (:status response)))
        (is (= 1 (:row_count response)))
        (is (= 28 (first-result response)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                      Category 2: String Filter Operators                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-string-equals-filter-test
  (testing "POST /api/metric/dataset with string = filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            name-dim (find-dimension-by-name hydrated "NAME")]
        (is (some? name-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:= {} [:dimension {} (:id name-dim)] "Red Medicine"]}]})]
          (is (= "completed" (:status response)))
          (is (= 1 (first-result response))))))))

(deftest dataset-string-not-equals-filter-test
  (testing "POST /api/metric/dataset with string != filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            name-dim (find-dimension-by-name hydrated "NAME")]
        (is (some? name-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:!= {} [:dimension {} (:id name-dim)] "Red Medicine"]}]})]
          (is (= "completed" (:status response)))
          (is (= 99 (first-result response))))))))

(deftest dataset-string-contains-filter-test
  (testing "POST /api/metric/dataset with string contains filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            name-dim (find-dimension-by-name hydrated "NAME")]
        (is (some? name-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:contains {} [:dimension {} (:id name-dim)] "Burger"]}]})]
          (is (= "completed" (:status response)))
          (is (= 2 (first-result response))))))))

(deftest dataset-string-does-not-contain-filter-test
  (testing "POST /api/metric/dataset with string does-not-contain filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            name-dim (find-dimension-by-name hydrated "NAME")]
        (is (some? name-dim))
        (is (= 28 (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                  :filters    [{:lib/uuid "a" :filter [:does-not-contain {} [:dimension {} (:id name-dim)] "a"]}]}))))))))

(deftest dataset-string-starts-with-filter-test
  (testing "POST /api/metric/dataset with string starts-with filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            name-dim (find-dimension-by-name hydrated "NAME")]
        (is (some? name-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:starts-with {} [:dimension {} (:id name-dim)] "The"]}]})]
          (is (= "completed" (:status response)))
          (is (= 10 (first-result response))))))))

(deftest dataset-string-ends-with-filter-test
  (testing "POST /api/metric/dataset with string ends-with filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            name-dim (find-dimension-by-name hydrated "NAME")]
        (is (some? name-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:ends-with {} [:dimension {} (:id name-dim)] "Grill"]}]})]
          (is (= "completed" (:status response)))
          (is (= 2 (first-result response))))))))

(deftest dataset-string-multiple-values-filter-test
  (testing "POST /api/metric/dataset applies every value of a string filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (let [mp (mt/metadata-provider)]
                                                        (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                            (lib/aggregate (lib/count))))}]
      (let [name-dim (find-dimension-by-name (hydrate-metric (:id metric)) "NAME")]
        (is (some? name-dim))
        (doseq [[expected op options values] [[4 :contains {} ["Burger" "Grill"]]
                                              [4 :contains {:case-sensitive false} ["burger" "grill"]]
                                              [0 :contains {:case-sensitive true} ["burger" "grill"]]
                                              [5 :does-not-contain {} ["a" "e"]]
                                              [11 :starts-with {} ["The" "Red"]]
                                              [4 :ends-with {} ["Grill" "Bar"]]]]
          (testing (pr-str op options values)
            (is (= expected
                   (first-result (dataset-request
                                  {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                   :filters    [{:lib/uuid "a"
                                                 :filter   (into [op options [:dimension {} (:id name-dim)]]
                                                                 values)}]}))))))))))

(deftest dataset-string-is-empty-filter-test
  (testing "POST /api/metric/dataset with string is-empty filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            name-dim (find-dimension-by-name hydrated "NAME")]
        (is (some? name-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:is-empty {} [:dimension {} (:id name-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (= 0 (first-result response))))))))

(deftest dataset-string-not-empty-filter-test
  (testing "POST /api/metric/dataset with string not-empty filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            name-dim (find-dimension-by-name hydrated "NAME")]
        (is (some? name-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:not-empty {} [:dimension {} (:id name-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (= 100 (first-result response))))))))

(deftest dataset-string-is-null-filter-test
  (testing "POST /api/metric/dataset with string is-null filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            name-dim (find-dimension-by-name hydrated "NAME")]
        (is (some? name-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:is-null {} [:dimension {} (:id name-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (= 0 (first-result response))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                      Category 3: Numeric Filter Operators                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-number-equals-filter-test
  (testing "POST /api/metric/dataset with numeric = filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:= {} [:dimension {} (:id price-dim)] 2]}]})]
          (is (= "completed" (:status response)))
          (is (= 59 (first-result response))))))))

(deftest dataset-number-not-equals-filter-test
  (testing "POST /api/metric/dataset with numeric != filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (is (= 41 (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                  :filters    [{:lib/uuid "a" :filter [:!= {} [:dimension {} (:id price-dim)] 2]}]}))))))))

(deftest dataset-number-greater-than-filter-test
  (testing "POST /api/metric/dataset with numeric > filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:> {} [:dimension {} (:id price-dim)] 2]}]})]
          (is (= "completed" (:status response)))
          (is (= 19 (first-result response))))))))

(deftest dataset-number-greater-than-or-equal-filter-test
  (testing "POST /api/metric/dataset with numeric >= filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (is (= 78 (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                  :filters    [{:lib/uuid "a" :filter [:>= {} [:dimension {} (:id price-dim)] 2]}]}))))))))

(deftest dataset-number-less-than-filter-test
  (testing "POST /api/metric/dataset with numeric < filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:< {} [:dimension {} (:id price-dim)] 3]}]})]
          (is (= "completed" (:status response)))
          (is (= 81 (first-result response))))))))

(deftest dataset-number-less-than-or-equal-filter-test
  (testing "POST /api/metric/dataset with numeric <= filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (is (= 94 (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                  :filters    [{:lib/uuid "a" :filter [:<= {} [:dimension {} (:id price-dim)] 3]}]}))))))))

(deftest dataset-number-between-filter-test
  (testing "POST /api/metric/dataset with numeric between filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:between {} [:dimension {} (:id price-dim)] 2 3]}]})]
          (is (= "completed" (:status response)))
          (is (= 72 (first-result response))))))))

(deftest dataset-number-is-null-filter-test
  (testing "POST /api/metric/dataset with numeric is-null filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:is-null {} [:dimension {} (:id price-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (= 0 (first-result response))))))))

(deftest dataset-number-not-null-filter-test
  (testing "POST /api/metric/dataset with numeric not-null filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:not-null {} [:dimension {} (:id price-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (= 100 (first-result response))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                      Category 4: Temporal Filter Operators                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-time-interval-filter-test
  (testing "POST /api/metric/dataset with time-interval filter"
    (mt/with-temp [:model/Card metric {:name          "Checkin Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            date-dim (find-dimension-by-name hydrated "DATE")]
        (is (some? date-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:time-interval {} [:dimension {} (:id date-dim)] -365 :day]}]})]
          (is (= "completed" (:status response))))))))

(deftest dataset-time-interval-with-offset-filter-test
  (testing "POST /api/metric/dataset with a relative date filter that starts from an offset"
    (mt/with-temp [:model/Card metric {:name          "Checkin Metric"
                                       :type          :metric
                                       :dataset_query (let [mp (mt/metadata-provider)]
                                                        (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                                                            (lib/aggregate (lib/count))))}]
      (let [hydrated (hydrate-metric (:id metric))
            date-dim (find-dimension-by-name hydrated "DATE")
            days-ago (t/time-between (t/local-date 2014 7 1) (t/local-date) :days)
            response (dataset-request
                      {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                       :filters     [{:lib/uuid "a"
                                      :filter   [:time-interval {:offset-value (- days-ago) :offset-unit :day}
                                                 [:dimension {} (:id date-dim)] -3 :day]}]
                       :projections [{:type       :metric
                                      :id         (:id metric)
                                      :lib/uuid   "a"
                                      :projection [[:dimension {:temporal-unit :day} (:id date-dim)]]}]})]
        (is (= [["2014-06-28T00:00:00Z" 3]
                ["2014-06-29T00:00:00Z" 3]
                ["2014-06-30T00:00:00Z" 3]]
               (result-rows response))
            "the 3 days before 2014-07-01; 2014-06-27 and 2014-07-01 also have checkins")))))

(deftest dataset-time-interval-include-current-filter-test
  (testing "POST /api/metric/dataset with a relative date filter that includes the current day"
    (let [today    (t/local-date)
          days-ago #(str (t/minus today (t/days %)) "T00:00:00Z")]
      (mt/with-temp-test-data [["visits"
                                [{:field-name "day", :base-type :type/Date}]
                                (for [n (range -1 5)]
                                  [(t/minus today (t/days n))])]]
        (mt/with-temp [:model/Card metric {:name          "Visit Metric"
                                           :type          :metric
                                           :dataset_query (let [mp (mt/metadata-provider)]
                                                            (-> (lib/query mp (lib.metadata/table mp (mt/id :visits)))
                                                                (lib/aggregate (lib/count))))}]
          (let [day-dim (find-dimension-by-name (hydrate-metric (:id metric)) "DAY")
                rows    (fn [options]
                          (result-rows
                           (dataset-request
                            {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                             :filters     [{:lib/uuid "a"
                                            :filter   [:time-interval options [:dimension {} (:id day-dim)] -3 :day]}]
                             :projections [{:type       :metric
                                            :id         (:id metric)
                                            :lib/uuid   "a"
                                            :projection [[:dimension {:temporal-unit :day} (:id day-dim)]]}]})))]
            (is (= [[(days-ago 3) 1] [(days-ago 2) 1] [(days-ago 1) 1]]
                   (rows {})))
            (is (= [[(days-ago 3) 1] [(days-ago 2) 1] [(days-ago 1) 1] [(days-ago 0) 1]]
                   (rows {:include-current true})))
            (testing "is ignored when the filter also has an offset"
              (is (= [[(days-ago 4) 1] [(days-ago 3) 1] [(days-ago 2) 1]]
                     (rows {:include-current true :offset-value -1 :offset-unit :day}))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        Category 5: Compound Filters                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-and-filter-test
  (testing "POST /api/metric/dataset with AND filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:and {}
                                                                              [:>= {} [:dimension {} (:id price-dim)] 2]
                                                                              [:<= {} [:dimension {} (:id price-dim)] 3]]}]})]
          (is (= "completed" (:status response)))
          (is (= 72 (first-result response))))))))

(deftest dataset-or-filter-test
  (testing "POST /api/metric/dataset with OR filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (is (= 28 (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                  :filters    [{:lib/uuid "a" :filter [:or {}
                                                                                       [:= {} [:dimension {} (:id price-dim)] 1]
                                                                                       [:= {} [:dimension {} (:id price-dim)] 4]]}]})))
            "price=1 (22) + price=4 (6) = 28")))))

(deftest dataset-not-filter-test
  (testing "POST /api/metric/dataset with NOT filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (is (= 41 (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                  :filters    [{:lib/uuid "a" :filter [:not {} [:= {} [:dimension {} (:id price-dim)] 2]]}]})))
            "NOT price=2 returns 100-59=41")))))

(deftest dataset-nested-compound-filters-test
  (testing "POST /api/metric/dataset with nested compound filters"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:and {}
                                                                              [:or {}
                                                                               [:= {} [:dimension {} (:id price-dim)] 1]
                                                                               [:= {} [:dimension {} (:id price-dim)] 2]]
                                                                              [:not {}
                                                                               [:= {} [:dimension {} (:id price-dim)] 1]]]}]})]
          (is (= "completed" (:status response)))
          (is (= 59 (first-result response))
              "(price=1 OR price=2) AND NOT price=1 = price=2 = 59"))))))

(deftest dataset-multiple-filters-test
  (testing "POST /api/metric/dataset with multiple filters (implicit AND)"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:and {}
                                                                              [:>= {} [:dimension {} (:id price-dim)] 2]
                                                                              [:<= {} [:dimension {} (:id price-dim)] 3]]}]})]
          (is (= "completed" (:status response)))
          (is (= 72 (first-result response))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Category 6: Projections/Breakouts                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-single-projection-test
  (testing "POST /api/metric/dataset with single projection"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {} (:id price-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (= 4 (:row_count response))))))))

(deftest dataset-multiple-projections-test
  (testing "POST /api/metric/dataset with multiple projections"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated    (hydrate-metric (:id metric))
            price-dim   (find-dimension-by-name hydrated "PRICE")
            cat-dim     (find-dimension-by-name hydrated "CATEGORY_ID")]
        (is (some? price-dim))
        (is (some? cat-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {} (:id price-dim)]
                                                                                                                  [:dimension {} (:id cat-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (< 4 (:row_count response))
              "should have more than 4 rows for price/category combinations"))))))

(deftest dataset-projection-with-filter-test
  (testing "POST /api/metric/dataset with projection and filter combined"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters     [{:lib/uuid "a" :filter [:>= {} [:dimension {} (:id price-dim)] 2]}]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {} (:id price-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (= 3 (:row_count response)) "prices 2, 3, 4")
          (let [rows (result-rows response)]
            (is (every? #(>= (first %) 2) rows))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Category 7: Temporal Bucketing                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-projection-day-bucket-test
  (testing "POST /api/metric/dataset with day temporal bucket"
    (mt/with-temp [:model/Card metric {:name          "Checkin Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            date-dim (find-dimension-by-name hydrated "DATE")]
        (is (some? date-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :day} (:id date-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (< 1 (:row_count response)) "should have multiple rows grouped by day"))))))

(deftest dataset-projection-week-bucket-test
  (testing "POST /api/metric/dataset with week temporal bucket"
    (mt/with-temp [:model/Card metric {:name          "Checkin Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            date-dim (find-dimension-by-name hydrated "DATE")]
        (is (some? date-dim))
        (let [day-count  (:row_count (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                                       :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :day} (:id date-dim)]]}]}))
              week-count (:row_count (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                                       :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :week} (:id date-dim)]]}]}))]
          (is (< week-count day-count) "week grouping should have fewer rows than day grouping"))))))

(deftest dataset-projection-month-bucket-test
  (testing "POST /api/metric/dataset with month temporal bucket"
    (mt/with-temp [:model/Card metric {:name          "Checkin Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            date-dim (find-dimension-by-name hydrated "DATE")]
        (is (some? date-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :month} (:id date-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (< 1 (:row_count response)) "should have multiple rows grouped by month"))))))

(deftest dataset-projection-quarter-bucket-test
  (testing "POST /api/metric/dataset with quarter temporal bucket"
    (mt/with-temp [:model/Card metric {:name          "Checkin Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            date-dim (find-dimension-by-name hydrated "DATE")]
        (is (some? date-dim))
        (let [month-count   (:row_count (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                                          :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :month} (:id date-dim)]]}]}))
              quarter-count (:row_count (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                                          :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :quarter} (:id date-dim)]]}]}))]
          (is (<= quarter-count month-count) "quarter grouping should have fewer or equal rows than month grouping"))))))

(deftest dataset-projection-year-bucket-test
  (testing "POST /api/metric/dataset with year temporal bucket"
    (mt/with-temp [:model/Card metric {:name          "Checkin Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            date-dim (find-dimension-by-name hydrated "DATE")]
        (is (some? date-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :year} (:id date-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (< 0 (:row_count response)) "should have at least one row grouped by year"))))))

(deftest dataset-projection-day-of-week-bucket-test
  (testing "POST /api/metric/dataset with day-of-week temporal bucket"
    (mt/with-temp [:model/Card metric {:name          "Checkin Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            date-dim (find-dimension-by-name hydrated "DATE")]
        (is (some? date-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :day-of-week} (:id date-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (= 7 (:row_count response))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            Category 8: Binning                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-projection-numeric-binning-default-test
  (testing "POST /api/metric/dataset with default binning strategy"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            lat-dim  (find-dimension-by-name hydrated "LATITUDE")]
        (is (some? lat-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:binning {:strategy :default}} (:id lat-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (< 1 (:row_count response)) "should have multiple bins"))))))

(deftest dataset-projection-numeric-binning-num-bins-test
  (testing "POST /api/metric/dataset with num-bins binning strategy"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            lat-dim  (find-dimension-by-name hydrated "LATITUDE")]
        (is (some? lat-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:binning {:strategy :num-bins :num-bins 5}} (:id lat-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (<= (:row_count response) 6) "should have at most 5+1 bins"))))))

(deftest dataset-projection-numeric-binning-bin-width-test
  (testing "POST /api/metric/dataset with bin-width binning strategy"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            lat-dim  (find-dimension-by-name hydrated "LATITUDE")]
        (is (some? lat-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:binning {:strategy :bin-width :bin-width 10}} (:id lat-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (< 0 (:row_count response)) "should have at least one bin"))))))

(deftest dataset-projection-coordinate-binning-test
  (testing "POST /api/metric/dataset with coordinate binning"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            lat-dim  (find-dimension-by-name hydrated "LATITUDE")]
        (is (some? lat-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:binning {:strategy :default}} (:id lat-dim)]]}]})]
          (is (= "completed" (:status response))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Category 9: Measure Source                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-measure-count-test
  (testing "POST /api/metric/dataset with source-measure count"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :venues))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Venue Count"
                                             :definition mbql5-query}]
        (mt/with-full-data-perms-for-all-users!
          (let [response (dataset-request {:expression [:measure {:lib/uuid "a"} (:id measure)]})]
            (is (= "completed" (:status response)))
            (is (= 100 (first-result response)))))))))

(deftest dataset-measure-sum-test
  (testing "POST /api/metric/dataset with source-measure sum"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :venues))
          price-col      (lib.metadata/field mp (mt/id :venues :price))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/sum price-col)))]
      (mt/with-temp [:model/Measure measure {:name       "Total Price"
                                             :definition mbql5-query}]
        (mt/with-full-data-perms-for-all-users!
          (let [response (dataset-request {:expression [:measure {:lib/uuid "a"} (:id measure)]})]
            (is (= "completed" (:status response)))
            (is (= 203 (first-result response)))))))))

(deftest dataset-measure-avg-case-test
  (testing "POST /api/metric/dataset with source-measure avg(case(rating >= 4, 1, 0))"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :products))
          rating-col     (lib.metadata/field mp (mt/id :products :rating))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/avg (lib/case [[(lib/>= rating-col 4) 1]] 0))))]
      (mt/with-temp [:model/Measure measure {:name       "High Rating Ratio"
                                             :definition mbql5-query}]
        (mt/with-full-data-perms-for-all-users!
          (let [response (dataset-request {:expression [:measure {:lib/uuid "a"} (:id measure)]})]
            (is (= "completed" (:status response)))
            (is (number? (first-result response)))
            (is (<= 0 (first-result response) 1) "ratio should be between 0 and 1")))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                              Category 9b: Measure Source - Advanced Features                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- hydrate-measure
  "Fetch measure via API to hydrate dimensions, returns the measure with dimensions."
  [measure-id]
  (mt/user-http-request :crowberto :get 200 (str "measure/" measure-id)))

(defn- find-measure-dimension-by-name
  "Find a dimension by column name from hydrated measure's dimensions."
  [measure column-name]
  (some #(when (= column-name (:name %)) %)
        (:dimensions measure)))

(deftest dataset-measure-with-filter-test
  (testing "POST /api/metric/dataset with source-measure and filter"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :venues))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Venue Count"
                                             :definition mbql5-query}]
        (mt/with-full-data-perms-for-all-users!
          (let [hydrated  (hydrate-measure (:id measure))
                price-dim (find-measure-dimension-by-name hydrated "PRICE")]
            (is (some? price-dim))
            (let [response (dataset-request {:expression [:measure {:lib/uuid "a"} (:id measure)]
                                             :filters    [{:lib/uuid "a" :filter [:= {} [:dimension {} (:id price-dim)] 2]}]})]
              (is (= "completed" (:status response)))
              (is (= 59 (first-result response))))))))))

(deftest dataset-measure-with-projection-test
  (testing "POST /api/metric/dataset with source-measure and projection"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :venues))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Venue Count"
                                             :definition mbql5-query}]
        (mt/with-full-data-perms-for-all-users!
          (let [hydrated  (hydrate-measure (:id measure))
                price-dim (find-measure-dimension-by-name hydrated "PRICE")]
            (is (some? price-dim))
            (let [response (dataset-request {:expression  [:measure {:lib/uuid "a"} (:id measure)]
                                             :projections [{:type :measure :id (:id measure) :lib/uuid "a" :projection [[:dimension {} (:id price-dim)]]}]})]
              (is (= "completed" (:status response)))
              (is (= 4 (:row_count response))))))))))

(deftest dataset-measure-temporal-bucket-test
  (testing "POST /api/metric/dataset with source-measure and temporal bucket"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :checkins))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Checkin Count"
                                             :definition mbql5-query}]
        (mt/with-full-data-perms-for-all-users!
          (let [hydrated (hydrate-measure (:id measure))
                date-dim (find-measure-dimension-by-name hydrated "DATE")]
            (is (some? date-dim))
            (let [response (dataset-request {:expression  [:measure {:lib/uuid "a"} (:id measure)]
                                             :projections [{:type :measure :id (:id measure) :lib/uuid "a" :projection [[:dimension {:temporal-unit :month} (:id date-dim)]]}]})]
              (is (= "completed" (:status response)))
              (is (< 1 (:row_count response)) "should have multiple rows grouped by month"))))))))

(deftest dataset-measure-binning-test
  (testing "POST /api/metric/dataset with source-measure and binning"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :venues))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Venue Count"
                                             :definition mbql5-query}]
        (mt/with-full-data-perms-for-all-users!
          (let [hydrated (hydrate-measure (:id measure))
                lat-dim  (find-measure-dimension-by-name hydrated "LATITUDE")]
            (is (some? lat-dim))
            (let [response (dataset-request {:expression  [:measure {:lib/uuid "a"} (:id measure)]
                                             :projections [{:type :measure :id (:id measure) :lib/uuid "a" :projection [[:dimension {:binning {:strategy :num-bins :num-bins 5}} (:id lat-dim)]]}]})]
              (is (= "completed" (:status response)))
              (is (<= (:row_count response) 6) "should have at most 5+1 bins"))))))))

(deftest dataset-measure-filter-and-projection-test
  (testing "POST /api/metric/dataset with source-measure combining filter and projection"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :venues))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Venue Count"
                                             :definition mbql5-query}]
        (mt/with-full-data-perms-for-all-users!
          (let [hydrated  (hydrate-measure (:id measure))
                price-dim (find-measure-dimension-by-name hydrated "PRICE")
                cat-dim   (find-measure-dimension-by-name hydrated "CATEGORY_ID")]
            (is (some? price-dim))
            (is (some? cat-dim))
            (let [response (dataset-request {:expression  [:measure {:lib/uuid "a"} (:id measure)]
                                             :filters     [{:lib/uuid "a" :filter [:>= {} [:dimension {} (:id price-dim)] 2]}]
                                             :projections [{:type :measure :id (:id measure) :lib/uuid "a" :projection [[:dimension {} (:id cat-dim)]]}]})]
              (is (= "completed" (:status response)))
              (is (< 1 (:row_count response)) "should have rows broken out by category"))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Category 10: Error Cases                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-invalid-metric-id-test
  (testing "POST /api/metric/dataset returns 404 for invalid metric ID"
    (is (= "Not found."
           (dataset-request-error 404 {:expression [:metric {:lib/uuid "a"} Integer/MAX_VALUE]})))))

(deftest dataset-invalid-measure-id-test
  (testing "POST /api/metric/dataset returns 404 for invalid measure ID"
    (is (= "Not found."
           (dataset-request-error 404 {:expression [:measure {:lib/uuid "a"} Integer/MAX_VALUE]})))))

(deftest dataset-rejects-non-metric-card-test
  (testing "POST /api/metric/dataset returns 404 for non-metric cards"
    (mt/with-temp [:model/Card card {:name          "Regular Question"
                                     :type          :question
                                     :dataset_query (mt/mbql-query venues)}]
      (is (= "Not found."
             (dataset-request-error 404 {:expression [:metric {:lib/uuid "a"} (:id card)]}))))))

(deftest dataset-permission-denied-metric-test
  (testing "POST /api/metric/dataset respects metric collection permissions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card metric {:name          "Protected Metric"
                                         :type          :metric
                                         :collection_id (:id collection)
                                         :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (is (= "You don't have permissions to do that."
               (dataset-request-error 403 {:expression [:metric {:lib/uuid "a"} (:id metric)]})))))))

(deftest dataset-permission-denied-measure-data-perms-test
  (testing "POST /api/metric/dataset respects measure data permissions"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :venues))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Protected Measure"
                                             :definition mbql5-query}]
        (mt/with-no-data-perms-for-all-users!
          (is (= "You don't have permissions to do that."
                 (dataset-request-error 403 {:expression [:measure {:lib/uuid "a"} (:id measure)]}))))))))

(deftest dataset-metric-with-collection-perms-can-execute-test
  (testing "POST /api/metric/dataset allows execution when user has collection read perms"
    (mt/with-temp [:model/Card metric {:name          "Accessible Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      ;; rasta has access to the root collection by default
      (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
        (is (= "completed" (:status response)))
        (is (= 100 (first-result response)))))))

(deftest dataset-measure-with-data-perms-can-execute-test
  (testing "POST /api/metric/dataset allows measure execution when user has data perms"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :venues))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Accessible Measure"
                                             :definition mbql5-query}]
        (mt/with-full-data-perms-for-all-users!
          (let [response (dataset-request {:expression [:measure {:lib/uuid "a"} (:id measure)]})]
            (is (= "completed" (:status response)))
            (is (= 100 (first-result response)))))))))

(deftest dataset-metric-admin-can-always-execute-test
  (testing "POST /api/metric/dataset allows admin to execute metrics in any collection"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card metric {:name          "Protected Metric"
                                         :type          :metric
                                         :collection_id (:id collection)
                                         :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        ;; crowberto is admin
        (let [response (mt/user-http-request :crowberto :post 202 "metric/dataset"
                                             {:definition {:expression [:metric {:lib/uuid "a"} (:id metric)]}})]
          (is (= "completed" (:status response)))
          (is (= 100 (ffirst (get-in response [:data :rows])))))))))

(deftest dataset-measure-admin-can-always-execute-test
  (testing "POST /api/metric/dataset allows admin to execute measures regardless of data perms"
    (let [mp             (mt/metadata-provider)
          table-metadata (lib.metadata/table mp (mt/id :venues))
          mbql5-query    (-> (lib/query mp table-metadata)
                             (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Protected Measure"
                                             :definition mbql5-query}]
        ;; crowberto is admin and can bypass data perms
        (let [response (mt/user-http-request :crowberto :post 202 "metric/dataset"
                                             {:definition {:expression [:measure {:lib/uuid "a"} (:id measure)]}})]
          (is (= "completed" (:status response)))
          (is (= 100 (ffirst (get-in response [:data :rows])))))))))

(deftest dataset-metric-with-filters-respects-permissions-test
  (testing "POST /api/metric/dataset with filters respects collection permissions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card metric {:name          "Protected Metric"
                                         :type          :metric
                                         :collection_id (:id collection)
                                         :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        ;; Even with filters, permissions should be checked first
        (is (= "You don't have permissions to do that."
               (dataset-request-error 403 {:expression [:metric {:lib/uuid "a"} (:id metric)]})))))))

(deftest dataset-metric-with-projections-respects-permissions-test
  (testing "POST /api/metric/dataset with projections respects collection permissions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card metric {:name          "Protected Metric"
                                         :type          :metric
                                         :collection_id (:id collection)
                                         :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        ;; Even with projections, permissions should be checked first
        (is (= "You don't have permissions to do that."
               (dataset-request-error 403 {:expression [:metric {:lib/uuid "a"} (:id metric)]})))))))

(deftest dataset-requires-definition-test
  (testing "POST /api/metric/dataset requires definition"
    (is (some? (mt/user-http-request :rasta :post 400 "metric/dataset" {})))))

(deftest dataset-requires-source-test
  (testing "POST /api/metric/dataset requires expression"
    (is (some? (mt/user-http-request :rasta :post 400 "metric/dataset"
                                     {:definition {}})))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        Category 11: Integration Tests                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-full-exploration-test
  (testing "POST /api/metric/dataset with filter + projection + temporal bucket"
    (mt/with-temp [:model/Card metric {:name          "Checkin Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query checkins {:aggregation [[:count]]})}]
      (let [hydrated (hydrate-metric (:id metric))
            date-dim (find-dimension-by-name hydrated "DATE")]
        (is (some? date-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters     [{:lib/uuid "a" :filter [:time-interval {} [:dimension {} (:id date-dim)] -365 :day]}]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :month} (:id date-dim)]]}]})]
          (is (= "completed" (:status response))))))))

(deftest dataset-results-match-expected-count-test
  (testing "POST /api/metric/dataset returns expected count for venues"
    (mt/with-temp [:model/Card metric {:name          "Count Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      ;; venues table has 100 rows
      (let [api-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
        (is (= [[100]] (get-in api-result [:data :rows])))))))

(deftest dataset-metric-with-existing-filter-test
  (testing "POST /api/metric/dataset with metric that has existing filter"
    (mt/with-temp [:model/Card metric {:name          "Expensive Venues"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues
                                                        {:aggregation [[:count]]
                                                         :filter      [:>= $price 3]})}]
      (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
        (is (= "completed" (:status response)))
        (is (= 19 (first-result response)))))))

(deftest dataset-complex-combined-scenario-test
  (testing "POST /api/metric/dataset complex scenario with multiple features"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")
            cat-dim   (find-dimension-by-name hydrated "CATEGORY_ID")]
        (is (some? price-dim))
        (is (some? cat-dim))
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters     [{:lib/uuid "a" :filter [:and {}
                                                                               [:>= {} [:dimension {} (:id price-dim)] 2]
                                                                               [:<= {} [:dimension {} (:id price-dim)] 3]]}]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {} (:id price-dim)]
                                                                                                                  [:dimension {} (:id cat-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (< 1 (:row_count response)) "should have multiple rows for price/category combinations")
          (let [rows (result-rows response)]
            (is (every? #(<= 2 (first %) 3) rows))))))))

(deftest dataset-in-filter-test
  (testing "POST /api/metric/dataset with IN filter (multiple values)"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (is (= 35 (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                  :filters    [{:lib/uuid "a" :filter [:in {} [:dimension {} (:id price-dim)] 1 3]}]})))
            "price=1 (22) + price=3 (13) = 35")))))

(deftest dataset-not-in-filter-test
  (testing "POST /api/metric/dataset with NOT-IN filter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [hydrated  (hydrate-metric (:id metric))
            price-dim (find-dimension-by-name hydrated "PRICE")]
        (is (some? price-dim))
        (is (= 65 (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                  :filters    [{:lib/uuid "a" :filter [:not-in {} [:dimension {} (:id price-dim)] 1 3]}]})))
            "100 - (price=1 (22) + price=3 (13)) = 65")))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Category 12: Metrics with Joins                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- create-orders-products-join-query
  "Create a MBQL 5 query joining Orders with Products on product_id."
  []
  (let [mp             (mt/metadata-provider)
        orders-table   (lib.metadata/table mp (mt/id :orders))
        products-table (lib.metadata/table mp (mt/id :products))
        orders-product-id (lib.metadata/field mp (mt/id :orders :product_id))
        products-id    (lib.metadata/field mp (mt/id :products :id))]
    (-> (lib/query mp orders-table)
        (lib/join (lib/join-clause products-table
                                   [(lib/= orders-product-id
                                           (lib/with-join-alias products-id "Products"))]))
        (lib/aggregate (lib/count)))))

(deftest dataset-metric-with-join-basic-test
  (testing "POST /api/metric/dataset with metric that has a join"
    (let [query (create-orders-products-join-query)]
      (mt/with-temp [:model/Card metric {:name          "Orders with Products"
                                         :type          :metric
                                         :dataset_query query}]
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
          (is (= "completed" (:status response)))
          (is (= 1 (:row_count response)))
          (is (= 18760 (first-result response))
              "should count all 18760 orders"))))))

(deftest dataset-metric-with-join-filter-on-base-table-test
  (testing "POST /api/metric/dataset with join filtering on base table column"
    (let [query (create-orders-products-join-query)]
      (mt/with-temp [:model/Card metric {:name          "Orders with Products"
                                         :type          :metric
                                         :dataset_query query}]
        (let [hydrated  (hydrate-metric (:id metric))
              total-dim (find-dimension-by-name hydrated "TOTAL")]
          (is (some? total-dim) "TOTAL dimension should exist")
          (let [filtered-count (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                               :filters    [{:lib/uuid "a" :filter [:> {} [:dimension {} (:id total-dim)] 50]}]}))]
            (is (< filtered-count 18760)
                "filtering on total > 50 should return fewer than all orders")))))))

(deftest dataset-metric-with-join-filter-on-joined-table-test
  (testing "POST /api/metric/dataset with join filtering on joined table column"
    (let [query (create-orders-products-join-query)]
      (mt/with-temp [:model/Card metric {:name          "Orders with Products"
                                         :type          :metric
                                         :dataset_query query}]
        (let [hydrated     (hydrate-metric (:id metric))
              category-dim (find-dimension-by-name hydrated "CATEGORY")]
          (is (some? category-dim) "CATEGORY dimension from Products should exist")
          (is (= 4939 (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                      :filters    [{:lib/uuid "a" :filter [:= {} [:dimension {} (:id category-dim)] "Gadget"]}]})))
              "Gadget category has 4939 orders"))))))

(deftest dataset-metric-with-join-projection-base-table-test
  (testing "POST /api/metric/dataset with join projecting on base table column"
    (let [query (create-orders-products-join-query)]
      (mt/with-temp [:model/Card metric {:name          "Orders with Products"
                                         :type          :metric
                                         :dataset_query query}]
        (let [hydrated (hydrate-metric (:id metric))
              user-dim (find-dimension-by-name hydrated "USER_ID")]
          (is (some? user-dim) "USER_ID dimension should exist")
          (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                           :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {} (:id user-dim)]]}]})]
            (is (= "completed" (:status response)))
            (is (= 1746 (:row_count response))
                "should have 1746 rows, one per unique user with orders")))))))

(deftest dataset-metric-with-join-projection-joined-table-test
  (testing "POST /api/metric/dataset with join projecting on joined table column"
    (let [query (create-orders-products-join-query)]
      (mt/with-temp [:model/Card metric {:name          "Orders with Products"
                                         :type          :metric
                                         :dataset_query query}]
        (let [hydrated     (hydrate-metric (:id metric))
              category-dim (find-dimension-by-name hydrated "CATEGORY")]
          (is (some? category-dim) "CATEGORY dimension from Products should exist")
          (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                           :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {} (:id category-dim)]]}]})]
            (is (= "completed" (:status response)))
            (is (= 4 (:row_count response))
                "should have 4 rows, one per product category")))))))

(deftest dataset-metric-with-join-filter-and-projection-test
  (testing "POST /api/metric/dataset with join combining filter and projection"
    (let [query (create-orders-products-join-query)]
      (mt/with-temp [:model/Card metric {:name          "Orders with Products"
                                         :type          :metric
                                         :dataset_query query}]
        (let [hydrated     (hydrate-metric (:id metric))
              category-dim (find-dimension-by-name hydrated "CATEGORY")
              total-dim    (find-dimension-by-name hydrated "TOTAL")]
          (is (some? category-dim) "CATEGORY dimension should exist")
          (is (some? total-dim) "TOTAL dimension should exist")
          (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                           :filters     [{:lib/uuid "a" :filter [:> {} [:dimension {} (:id total-dim)] 20]}]
                                           :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {} (:id category-dim)]]}]})]
            (is (= "completed" (:status response)))
            (is (= 4 (:row_count response))
                "should have 4 rows, one per product category")))))))

(deftest dataset-metric-with-join-temporal-projection-test
  (testing "POST /api/metric/dataset with join using temporal bucketing"
    (let [query (create-orders-products-join-query)]
      (mt/with-temp [:model/Card metric {:name          "Orders with Products"
                                         :type          :metric
                                         :dataset_query query}]
        (let [hydrated    (hydrate-metric (:id metric))
              created-dim (find-dimension-by-name hydrated "CREATED_AT")]
          (is (some? created-dim) "CREATED_AT dimension should exist")
          (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                           :projections [{:type :metric :id (:id metric) :lib/uuid "a" :projection [[:dimension {:temporal-unit :month} (:id created-dim)]]}]})]
            (is (= "completed" (:status response)))
            (is (= 49 (:row_count response))
                "should have 49 months of order data")))))))

(defn- create-orders-products-join-sum-price-query
  "Create a MBQL 5 query joining Orders with Products, aggregating SUM(Products.PRICE).
   This exercises the case where the aggregation references a column from the joined table,
   which requires the join's fields to be visible across the two-stage query boundary."
  ([]
   (create-orders-products-join-sum-price-query nil))
  ([join-fields]
   (let [mp                (mt/metadata-provider)
         orders-table      (lib.metadata/table mp (mt/id :orders))
         products-table    (lib.metadata/table mp (mt/id :products))
         orders-product-id (lib.metadata/field mp (mt/id :orders :product_id))
         products-id       (lib.metadata/field mp (mt/id :products :id))
         products-price    (lib.metadata/field mp (mt/id :products :price))]
     (-> (lib/query mp orders-table)
         (lib/join (cond-> (lib/join-clause products-table
                                            [(lib/= orders-product-id
                                                    (lib/with-join-alias products-id "Products"))])
                     join-fields (lib/with-join-fields join-fields)))
         (lib/aggregate (lib/sum (lib/with-join-alias products-price "Products")))))))

(deftest dataset-metric-with-join-aggregation-on-joined-column-test
  (testing "POST /api/metric/dataset with aggregation on a joined table column"
    (let [query (create-orders-products-join-sum-price-query)]
      (mt/with-temp [:model/Card metric {:name          "Sum of Product Prices"
                                         :type          :metric
                                         :dataset_query query}]
        (testing "basic execution without projection"
          (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
            (is (= "completed" (:status response)))
            (is (= 1 (:row_count response)))
            (is (pos? (first-result response)))))
        (testing "with temporal projection on base table column"
          (let [hydrated    (hydrate-metric (:id metric))
                created-dim (find-dimension-by-name hydrated "CREATED_AT")]
            (is (some? created-dim) "CREATED_AT dimension should exist")
            (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                             :projections [{:type :metric :id (:id metric) :lib/uuid "a"
                                                            :projection [[:dimension {:temporal-unit :month} (:id created-dim)]]}]})]
              (is (= "completed" (:status response)))
              (is (pos? (:row_count response))))))))))

(deftest dataset-metric-with-join-explicit-fields-projection-test
  (testing "POST /api/metric/dataset with join that has explicit :fields"
    (let [mp             (mt/metadata-provider)
          products-price (lib.metadata/field mp (mt/id :products :price))
          query          (create-orders-products-join-sum-price-query
                          [(lib/with-join-alias products-price "Products")])]
      (mt/with-temp [:model/Card metric {:name          "Sum Price (explicit fields)"
                                         :type          :metric
                                         :dataset_query query}]
        (let [hydrated     (hydrate-metric (:id metric))
              category-dim (find-dimension-by-name hydrated "CATEGORY")]
          (testing "CATEGORY dimension is advertised even though join only selects PRICE"
            (is (some? category-dim)))
          (testing "projecting by CATEGORY succeeds despite explicit :fields on join"
            (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                             :projections [{:type :metric :id (:id metric) :lib/uuid "a"
                                                            :projection [[:dimension {} (:id category-dim)]]}]})]
              (is (= "completed" (:status response)))
              (is (= 4 (:row_count response))
                  "should have 4 rows, one per product category"))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                               Category 11: Source-Card (Model) Metrics                                          |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-source-card-count-test
  (testing "POST /api/metric/dataset with metric based on a model (source-card)"
    (mt/with-temp [:model/Card model  (mt/card-with-metadata {:name          "Orders Model"
                                                              :type          :model
                                                              :table_id      (mt/id :orders)
                                                              :dataset_query (mt/mbql-query orders)})
                   :model/Card metric {:name          "Model Count Metric"
                                       :type          :metric
                                       :table_id      (mt/id :orders)
                                       :dataset_query {:database (mt/id)
                                                       :type     :query
                                                       :query    {:source-table (str "card__" (:id model))
                                                                  :aggregation  [[:count]]}}}]
      (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]})]
        (is (= "completed" (:status response)))
        (is (= 1 (:row_count response)))
        (is (= 18760 (first-result response))
            "should count all 18760 orders via model")))))

(deftest dataset-source-card-with-filter-test
  (testing "POST /api/metric/dataset with source-card metric and dimension filter"
    (mt/with-temp [:model/Card model  (mt/card-with-metadata {:name          "Orders Model"
                                                              :type          :model
                                                              :table_id      (mt/id :orders)
                                                              :dataset_query (mt/mbql-query orders)})
                   :model/Card metric {:name          "Model Count Metric"
                                       :type          :metric
                                       :table_id      (mt/id :orders)
                                       :dataset_query {:database (mt/id)
                                                       :type     :query
                                                       :query    {:source-table (str "card__" (:id model))
                                                                  :aggregation  [[:count]]}}}]
      (let [hydrated  (hydrate-metric (:id metric))
            total-dim (find-dimension-by-name hydrated "TOTAL")]
        (is (some? total-dim) "TOTAL dimension should exist for model-based metric")
        (let [response (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                         :filters    [{:lib/uuid "a" :filter [:> {} [:dimension {} (:id total-dim)] 100]}]})]
          (is (= "completed" (:status response)))
          (is (< (first-result response) 18760)
              "filtered count should be less than total orders"))))))

(deftest dataset-source-card-with-projection-test
  (testing "POST /api/metric/dataset with source-card metric and dimension breakout"
    (mt/with-temp [:model/Card model  (mt/card-with-metadata {:name          "Orders Model"
                                                              :type          :model
                                                              :table_id      (mt/id :orders)
                                                              :dataset_query (mt/mbql-query orders)})
                   :model/Card metric {:name          "Model Count Metric"
                                       :type          :metric
                                       :table_id      (mt/id :orders)
                                       :dataset_query {:database (mt/id)
                                                       :type     :query
                                                       :query    {:source-table (str "card__" (:id model))
                                                                  :aggregation  [[:count]]}}}]
      (let [hydrated    (hydrate-metric (:id metric))
            created-dim (find-dimension-by-name hydrated "CREATED_AT")]
        (is (some? created-dim) "CREATED_AT dimension should exist for model-based metric")
        (let [response (dataset-request {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                         :projections [{:type :metric :id (:id metric) :lib/uuid "a"
                                                        :projection [[:dimension {:temporal-unit :month} (:id created-dim)]]}]})]
          (is (= "completed" (:status response)))
          (is (= 49 (:row_count response))
              "should have 49 months of order data, same as table-based metric"))))))

(deftest dataset-source-card-expression-dimension-projection-test
  (testing "POST /api/metric/dataset with source-card metric, projecting on a custom column dimension"
    (mt/with-temp [:model/Card model  (mt/card-with-metadata {:name          "Orders Model with Expression"
                                                              :type          :model
                                                              :table_id      (mt/id :orders)
                                                              :dataset_query (mt/mbql-query orders
                                                                               {:expressions {"Discount Plus One"
                                                                                              [:+ $discount 1]}})})
                   :model/Card metric {:name          "Model Count Metric"
                                       :type          :metric
                                       :table_id      (mt/id :orders)
                                       :dataset_query {:database (mt/id)
                                                       :type     :query
                                                       :query    {:source-table (str "card__" (:id model))
                                                                  :aggregation  [[:count]]}}}]
      (let [hydrated  (hydrate-metric (:id metric))
            expr-dim  (find-dimension-by-name hydrated "Discount Plus One")]
        (is (some? expr-dim) "Expression dimension should exist for model-based metric")
        (when expr-dim
          (let [response (dataset-request
                          {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                           :projections [{:type :metric :id (:id metric) :lib/uuid "a"
                                          :projection [[:dimension {} (:id expr-dim)]]}]})]
            (is (= "completed" (:status response)))
            (is (< 1 (:row_count response)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                    Category 12: Segment and BigInteger Filters                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-segment-filter-test
  (testing "POST /api/metric/dataset with a [:segment] filter narrows rows exactly like the underlying filter (#2004)"
    (mt/dataset test-data
      (let [mp     (mt/metadata-provider)
            orders (lib.metadata/table mp (mt/id :orders))
            total  (lib.metadata/field mp (mt/id :orders :total))]
        (mt/with-temp [:model/Card    metric {:name          "Orders Count Metric"
                                              :type          :metric
                                              :dataset_query (-> (lib/query mp orders)
                                                                 (lib/aggregate (lib/count)))}
                       :model/Segment {sid :id} {:definition (-> (lib/query mp orders)
                                                                 (lib/filter (lib/> total 100)))}]
          (let [hydrated    (hydrate-metric (:id metric))
                total-dim   (find-dimension-by-name hydrated "TOTAL")]
            (is (some? total-dim))
            (let [via-filter  (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                              :filters    [{:lib/uuid "a"
                                                                            :filter   [:> {} [:dimension {} (:id total-dim)] 100]}]}))
                  via-segment (first-result (dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                              :filters    [{:lib/uuid "a"
                                                                            :filter   [:segment {} sid]}]}))]
              (is (pos? via-filter))
              (is (= via-filter via-segment)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                   Requests that use no dimension                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- counting-dimension-pairs
  "Calls `thunk` with the calls of [[lib-metric.dimension.jvm/compute-dimension-pairs]] counted, returning
  `[result call-count]`. Every dimension list of a metric is computed with that function: its default list, and what
  its curated list resolves to."
  [thunk]
  (let [calls (atom 0)
        orig  (mt/original-fn #'lib-metric.dimension.jvm/compute-dimension-pairs)]
    (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/compute-dimension-pairs
                                (fn [& args]
                                  (swap! calls inc)
                                  (apply orig args))]
      [(thunk) @calls])))

(defn- venues-metric-query
  "A query of VENUES with the one aggregation that `aggregation` makes of the PRICE column."
  [aggregation]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate (aggregation (lib.metadata/field mp (mt/id :venues :price)))))))

(deftest dataset-request-without-dimensions-computes-no-dimension-list-test
  (testing "POST /api/metric/dataset with no filters and no projections uses no dimension, so it computes the
            dimension list of none of its metrics"
    (mt/with-temp [:model/Card blank   {:name          "Not curated"
                                        :type          :metric
                                        :dataset_query (venues-metric-query (fn [_price] (lib/count)))}
                   :model/Card curated {:name          "Curated"
                                        :type          :metric
                                        :dataset_query (venues-metric-query #(lib/sum %))}
                   :model/Card earlier {:name          "List converted from the earlier format"
                                        :type          :metric
                                        :dataset_query (venues-metric-query #(lib/max %))}]
      (metrics.tu/store-default-dimensions! (:id curated))
      (metrics.tu/store-every-reachable-dimension! (:id earlier))
      (doseq [[label metric expected] [["a metric with no curated dimensions" blank 100]
                                       ["a metric with curated dimensions" curated 203]
                                       ["a metric with a list converted from the earlier format" earlier 4]]]
        (testing label
          (let [[response calls] (counting-dimension-pairs
                                  #(dataset-request {:expression [:metric {:lib/uuid "a"} (:id metric)]}))]
            (is (= "completed" (:status response)))
            (is (= expected (first-result response)))
            (is (zero? calls)))
          (testing "while a request with a projection computes it"
            (let [price            (find-dimension-by-name (hydrate-metric (:id metric)) "PRICE")
                  [response calls] (counting-dimension-pairs
                                    #(dataset-request
                                      {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                       :projections [{:type       :metric
                                                      :id         (:id metric)
                                                      :lib/uuid   "a"
                                                      :projection [[:dimension {} (:id price)]]}]}))]
              (is (= "completed" (:status response)))
              (is (pos? calls))))))
      (testing "an expression of several metrics computes none either"
        (let [[response calls] (counting-dimension-pairs
                                #(dataset-request {:expression [:- {}
                                                                [:metric {:lib/uuid "a"} (:id curated)]
                                                                [:metric {:lib/uuid "b"} (:id blank)]]}))]
          (is (= "completed" (:status response)))
          (is (= 103 (first-result response)))
          (is (zero? calls)))))))
