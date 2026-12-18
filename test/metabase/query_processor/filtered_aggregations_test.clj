(ns ^:mb/driver-tests metabase.query-processor.filtered-aggregations-test
  "Tests for `:filtered` aggregations in the query processor. The tests of the expansion itself are in
  [[metabase.lib.filtered-aggregations-test]]."
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor :as qp]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

;; preprocessing reads the app DB, also for a query on mock metadata
(use-fixtures :once (fixtures/initialize :db))

(defn- metric
  "A Metric with `query`, for a mock metadata provider."
  [id metric-name query]
  {:id id, :type :metric, :name metric-name, :database-id (:database query), :dataset-query query})

(deftest ^:parallel preprocess-filtered-reference-test
  (testing "A reference inside a :filtered clause is replaced before the condition is pushed into it"
    (let [total             (meta/field-metadata :orders :total)
          meta-orders-query #(lib/query meta/metadata-provider (meta/table-metadata :orders))
          ;; built anew each time, so that no two uses share UUIDs
          condition         #(lib/> (meta/field-metadata :orders :quantity) 5)
          mp                (lib.tu/mock-metadata-provider
                             meta/metadata-provider
                             {:cards    [(metric 1 "Cheap orders" (-> (meta-orders-query)
                                                                      (lib/filter (lib/< total 100))
                                                                      (lib/aggregate (lib/count))))]
                              :measures [{:id         1
                                          :name       "Revenue"
                                          :table-id   (meta/id :orders)
                                          :definition (lib/aggregate (meta-orders-query) (lib/sum total))}]})
          query             (-> (lib/query mp (meta/table-metadata :orders))
                                (lib/aggregate (lib/filtered (lib.metadata/metric mp 1) (condition)))
                                (lib/aggregate (lib/filtered (lib.metadata/measure mp 1) (condition)))
                                (lib/aggregate (lib/sum total)))
          query             (lib/aggregate query (lib/filtered (lib/aggregation-ref query 2) (condition)))
          total-pattern     [:field {} (meta/id :orders :total)]
          ;; preprocessing wraps the literals of a comparison
          condition-pattern [:> {} [:field {} (meta/id :orders :quantity)] [:value {} 5]]
          sum-pattern       [:case {} [[condition-pattern total-pattern]]]]
      (is (=? {:stages [{:aggregation
                         [;; the filter of the metric is the inner condition
                          [:count {:display-name "Cheap orders where Quantity is greater than 5"}
                           [:case {} [[condition-pattern
                                       [:case {} [[[:< {} total-pattern [:value {} 100]] 1]]]]]]]
                          [:sum {:display-name "Revenue where Quantity is greater than 5"} sum-pattern]
                          [:sum {} total-pattern]
                          [:sum {:display-name "Sum of Total where Quantity is greater than 5"} sum-pattern]]}]}
              (qp.preprocess/preprocess query))))))

(defn- orders-query [mp]
  (lib/query mp (lib.metadata/table mp (mt/id :orders))))

(defn- orders-field [mp field-name]
  (lib.metadata/field mp (mt/id :orders field-name)))

(defn- rows-by-year
  "The values of `aggregations`, one row per year of the test data's orders (2016 to 2020). NULL is `nil`."
  [mp aggregations format-fn]
  (let [query (reduce lib/aggregate
                      (lib/breakout (orders-query mp)
                                    (lib/with-temporal-bucket (orders-field mp :created_at) :year))
                      aggregations)]
    (map rest (mt/formatted-rows (into [identity] (map (constantly format-fn)) aggregations)
                                 (qp/process-query query)))))

(defn- counts-by-year
  "Like [[rows-by-year]], for counts. A count of no rows is 0 on every driver, so NULL stays `nil` here."
  [mp aggregations]
  (rows-by-year mp aggregations int))

(defn- int-rows-by-year
  "Like [[rows-by-year]], for other aggregations with integer values. A sum of no rows is NULL on most drivers and 0
  on a few, like MongoDB, so NULL is 0 here."
  [mp aggregations]
  (for [row (rows-by-year mp aggregations int)]
    (map #(or % 0) row)))

(defn- recent
  "A condition that only orders of 2019 and 2020 pass."
  [mp]
  (lib/>= (orders-field mp :created_at) "2019-01-01"))

(defn- big [mp]
  (lib/> (orders-field mp :total) 100))

(deftest ^:parallel filtered-aggregation-results-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (let [mp       (mt/metadata-provider)
          quantity (orders-field mp :quantity)]
      (testing "Each :filtered aggregation, next to the same aggregation written out by hand"
        (testing "a count is 0, not NULL, for the years in which no row passes"
          (is (= [[0    0    0    0]
                  [0    0    0    0]
                  [0    0    0    0]
                  [6578 6578 2587 2587]
                  [1994 1994 805  805]]
                 (counts-by-year
                  mp
                  [(lib/filtered (lib/count) (recent mp))
                   (lib/count-where (recent mp))
                   (lib/filtered (lib/filtered (lib/count) (big mp)) (recent mp))
                   (lib/count-where (lib/and (big mp) (recent mp)))]))))
        (testing "a sum, and an expression over two aggregations"
          (is (= [[0     0     3   3]
                  [0     0     20  20]
                  [0     0     100 100]
                  [25454 25454 83  83]
                  [3705  3705  33  33]]
                 (int-rows-by-year
                  mp
                  [(lib/filtered (lib/sum quantity) (recent mp))
                   (lib/sum (lib/case [[(recent mp) quantity]]))
                   (lib/filtered (lib/- (lib/max quantity) (lib/min quantity)) (big mp))
                   (lib/- (lib/max (lib/case [[(big mp) quantity]]))
                          (lib/min (lib/case [[(big mp) quantity]])))])))))
      (testing "A count of a column skips the NULLs of the column: most orders have no discount"
        (is (= [[547 5755 49]]
               (mt/formatted-rows
                [int int int]
                (qp/process-query
                 (-> (orders-query mp)
                     (lib/aggregate (lib/filtered (lib/count (orders-field mp :discount)) (big mp)))
                     (lib/aggregate (lib/filtered (lib/count) (big mp)))
                     ;; the rows that fail the condition are not one more distinct value (#89016)
                     (lib/aggregate (lib/filtered (lib/distinct quantity) (big mp))))))))))))

(deftest ^:parallel filtered-aggregation-with-no-where-form-test
  (testing "median has no -where form of its own"
    (mt/test-drivers (mt/normal-drivers-with-feature :percentile-aggregations)
      (let [mp       (mt/metadata-provider)
            quantity (orders-field mp :quantity)
            rows     (rows-by-year mp
                                   [(lib/filtered (lib/median quantity) (recent mp))
                                    (lib/median (lib/case [[(recent mp) quantity]]))]
                                   2.0)]
        (is (= [true true true false false]
               (map (comp nil? first) rows)))
        (is (every? (fn [[filtered by-hand]] (= filtered by-hand))
                    rows))))))

(deftest ^:parallel filtered-cumulative-aggregation-test
  (testing "The condition applies before the window: the running values only count the rows that pass"
    (mt/test-drivers (mt/normal-drivers-with-feature :window-functions/cumulative)
      (let [mp       (mt/metadata-provider)
            quantity (orders-field mp :quantity)]
        (testing "a running count is 0, not NULL, until the first row passes"
          (is (= [[0] [0] [0] [6578] [8572]]
                 (counts-by-year mp [(lib/filtered (lib/cum-count) (recent mp))]))))
        (is (= [[0     0]
                [0     0]
                [0     0]
                [25454 25454]
                [29159 29159]]
               (int-rows-by-year mp [(lib/filtered (lib/cum-sum quantity) (recent mp))
                                     (lib/cum-sum (lib/case [[(recent mp) quantity]]))])))))))

(deftest ^:parallel filtered-aggregation-condition-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (let [mp (mt/metadata-provider)]
      (testing "The condition can use a column of an implicitly joined table"
        (let [category (m/find-first #(= (:id %) (mt/id :products :category))
                                     (lib/filterable-columns (orders-query mp)))
              widget   #(lib/= category "Widget")]
          (is (= [[210 210] [1003 1003] [1531 1531] [1779 1779] [538 538]]
                 (counts-by-year mp [(lib/filtered (lib/count) (widget))
                                     (lib/count-where (widget))])))))
      (testing "The condition can be a segment"
        (let [mp (lib.tu/mock-metadata-provider
                  mp
                  {:segments [{:id         1
                               :name       "Big orders"
                               :table-id   (mt/id :orders)
                               :definition (lib/filter (orders-query mp) (big mp))}]})]
          (is (= [[5 5] [54 54] [2304 2304] [2587 2587] [805 805]]
                 (counts-by-year mp [(lib/filtered (lib/count) (lib.metadata/segment mp 1))
                                     (lib/count-where (big mp))]))))))))

(deftest ^:parallel filtered-reference-results-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (let [mp       (mt/metadata-provider)
          quantity (orders-field mp :quantity)
          mp       (lib.tu/mock-metadata-provider
                    mp
                    {:cards    [(metric 1 "Metric 1" (-> (orders-query mp)
                                                         (lib/filter (big mp))
                                                         (lib/aggregate (lib/count))))
                                (metric 2 "Metric 2" (lib/aggregate (orders-query mp)
                                                                    (lib/- (lib/max quantity) (lib/min quantity))))
                                ;; a metric that has a filter and a :filtered clause of its own
                                (metric 3 "Metric 3" (-> (orders-query mp)
                                                         (lib/filter (big mp))
                                                         (lib/aggregate (lib/filtered (lib/count) (recent mp)))))]
                     :measures [{:id         1
                                 :name       "Units"
                                 :table-id   (mt/id :orders)
                                 :definition (lib/aggregate (orders-query mp) (lib/sum quantity))}]})]
      (testing "A :filtered clause around a reference, next to the same aggregation written out by hand"
        (testing "a count metric with a filter of its own is 0, not NULL, where no row passes both (#88989)"
          (is (= [[0    0    0]
                  [0    0    0]
                  [0    0    0]
                  [2587 2587 2587]
                  [805  805  805]]
                 (counts-by-year
                  mp
                  [(lib/filtered (lib.metadata/metric mp 1) (recent mp))
                   (lib/count-where (lib/and (big mp) (recent mp)))
                   (lib.metadata/metric mp 3)]))))
        (testing "a metric that is an expression, and a measure"
          (is (= [[8 8 0     0]
                  [9 9 0     0]
                  [9 9 0     0]
                  [9 9 25454 25454]
                  [8 8 3705  3705]]
                 (int-rows-by-year
                  mp
                  [;; a metric that is an expression has no single aggregation to filter
                   (lib/filtered (lib.metadata/metric mp 2) (lib/< quantity 10))
                   (lib/- (lib/max (lib/case [[(lib/< quantity 10) quantity]]))
                          (lib/min (lib/case [[(lib/< quantity 10) quantity]])))
                   (lib/filtered (lib.metadata/measure mp 1) (recent mp))
                   (lib/sum (lib/case [[(recent mp) quantity]]))]))))))))

(deftest ^:parallel filtered-cumulative-metric-test
  (mt/test-drivers (mt/normal-drivers-with-feature :window-functions/cumulative)
    (let [mp (mt/metadata-provider)
          mp (lib.tu/mock-metadata-provider
              mp
              {:cards [(metric 1 "Running orders" (lib/aggregate (orders-query mp) (lib/cum-count)))]})]
      (is (= [[0] [0] [0] [6578] [8572]]
             (counts-by-year mp [(lib/filtered (lib.metadata/metric mp 1) (recent mp))]))))))

(deftest ^:parallel filtered-aggregation-column-test
  (testing "The result column of a :filtered aggregation has the names that Lib calculates for the query"
    (let [mp    (mt/metadata-provider)
          mp    (lib.tu/mock-metadata-provider
                 mp
                 {:cards [(metric 1 "Big orders" (-> (orders-query mp)
                                                     (lib/filter (big mp))
                                                     (lib/aggregate (lib/count))))]})
          total (orders-field mp :total)
          cheap #(lib/< total 50)
          query (-> (orders-query mp)
                    (lib/aggregate (lib/filtered (lib/count) (cheap)))
                    (lib/aggregate (lib/count))
                    (lib/aggregate (lib/filtered (lib.metadata/metric mp 1) (cheap)))
                    (lib/aggregate (lib/filtered (lib// (lib/sum total) (lib/count)) (cheap)))
                    (lib/aggregate (lib/with-expression-name (lib/filtered (lib/sum total) (cheap)) "Cheap total")))
          names [["count"       "Count where Total is less than 50"]
                 ["count_2"     "Count"]
                 ["count_3"     "Big orders where Total is less than 50"]
                 ["expression"  "(Sum of Total ÷ Count) where Total is less than 50"]
                 ["Cheap total" "Cheap total"]]]
      (is (= names
             (map (juxt :name :display-name) (lib/returned-columns query))))
      (is (= names
             (map (juxt :name :display_name) (mt/cols (qp/process-query query))))))))

(deftest ^:parallel filtered-aggregation-ref-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations :nested-queries)
    (let [mp     (mt/metadata-provider)
          query  (-> (orders-query mp)
                     (lib/breakout (lib/with-temporal-bucket (orders-field mp :created_at) :year))
                     (lib/aggregate (lib/filtered (lib/count) (big mp))))
          counts (fn [query]
                   (map second (mt/formatted-rows [identity int] (qp/process-query query))))]
      (testing "An :aggregation ref still finds the aggregation, for example to sort by it"
        (is (= [2587 2304 805 54 5]
               (counts (lib/order-by query (lib/aggregation-ref query 0) :desc)))))
      (testing "The next stage can use the column"
        (let [query  (lib/append-stage query)
              column (m/find-first #(= (:name %) "count") (lib/filterable-columns query))]
          ;; a stage that only filters sets no order for its rows
          (is (= [805 2304 2587]
                 (sort (counts (lib/filter query (lib/> column 100)))))))))))
