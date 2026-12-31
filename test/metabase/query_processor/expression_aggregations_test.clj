(ns ^:mb/driver-tests metabase.query-processor.expression-aggregations-test
  "Tests for expression aggregations and for named aggregations."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.expression-aggregations-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.expression-aggregations-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]))

(deftest ^:parallel sum-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "sum, *"
      (is (= [[1 1211]
              [2 5710]
              [3 1845]
              [4 1476]]
             (mt/formatted-rows
              [int int]
              (mt/run-mbql-query venues
                {:aggregation [[:sum [:* $id $price]]]
                 :breakout    [$price]})))))))

(deftest ^:parallel min-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "min, +"
      (is (= [[1 10]
              [2  4]
              [3  4]
              [4 20]]
             (mt/formatted-rows
              [int int]
              (mt/run-mbql-query venues
                {:aggregation [[:min [:+ $id $price]]]
                 :breakout    [$price]})))))))

(deftest ^:parallel max-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "max, /"
      (is (= [[1 94]
              [2 50]
              [3 26]
              [4 20]]
             (mt/formatted-rows
              [int int]
              (mt/run-mbql-query venues
                {:aggregation [[:max [:/ $id $price]]]
                 :breakout    [$price]})))))))

(deftest ^:parallel avg-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "avg, -"
      (is (= [[1  55]
              [2  96]
              [3 141]
              [4 246]]
             (mt/formatted-rows
              [int int]
              (mt/run-mbql-query venues
                {:aggregation [[:avg [:* $id $price]]]
                 :breakout    [$price]})))))))

(deftest ^:parallel non-int-avg-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "integers with a non-integer average is calculated correctly"
      (is (= [[2.03]]
             (->> {:aggregation [[:avg $price]]}
                  (mt/run-mbql-query venues)
                  (mt/formatted-rows [2.0])))))))

(deftest ^:parallel post-aggregation-math-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "post-aggregation math"
      (testing "w/ 2 args: count + sum"
        (is (= [[1  44]
                [2 177]
                [3  52]
                [4  30]]
               (mt/formatted-rows
                [int int]
                (mt/run-mbql-query venues
                  {:aggregation [[:+
                                  [:count $id]
                                  [:sum $price]]]
                   :breakout    [$price]}))))))))

(deftest ^:parallel post-aggregation-math-test-2
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "post-aggregation math"
      (testing "w/ 3 args: count + sum + count"
        (is (= [[1  66]
                [2 236]
                [3  65]
                [4  36]]
               (mt/formatted-rows
                [int int]
                (mt/run-mbql-query venues
                  {:aggregation [[:+ [:count $id] [:sum $price] [:count $price]]]
                   :breakout    [$price]}))))))))

(deftest ^:parallel post-aggregation-math-test-3
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "post-aggregation math"
      (testing "w/ a constant: count * 10"
        (is (= [[1 220]
                [2 590]
                [3 130]
                [4  60]]
               (mt/formatted-rows
                [int int]
                (mt/run-mbql-query venues
                  {:aggregation [[:* [:count $id] 10]]
                   :breakout    [$price]}))))))))

(deftest ^:parallel post-aggregation-math-test-4
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "post-aggregation math"
      (testing "w/ avg: count + avg"
        (is (= [[1  77]
                [2 107]
                [3  60]
                [4  67]]
               (mt/formatted-rows
                [int int]
                (mt/run-mbql-query venues
                  {:aggregation [[:+ [:count $id] [:avg $id]]]
                   :breakout    [$price]}))))))))

(deftest ^:parallel nested-post-aggregation-math-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "nested post-aggregation math: count + (count * sum)"
      (is (= [[1  506]
              [2 7021]
              [3  520]
              [4  150]]
             (mt/formatted-rows
              [int int]
              (mt/run-mbql-query venues
                {:aggregation [[:+
                                [:count $id]
                                [:* [:count $id] [:sum $price]]]]
                 :breakout    [$price]})))))))

(deftest ^:parallel nested-post-multi-aggregation-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "nested post-aggregation math: count + (count * sum)"
      (is (= [[1   990 22 22 2.0]
              [2 10502 59 59 2.0]
              [3   689 13 13 2.0]
              [4   186  6  6 0.0]]
             (mt/formatted-rows
              [int int int int float]
              (mt/run-mbql-query venues
                {:aggregation [[:+
                                [:count $id]
                                [:* [:count $id] [:sum [:+ $price 1]]]]
                               [:count $id]
                               [:count]
                               [:* 2 [:share [:< $price 4]]]]
                 :breakout    [$price]})))))))

(deftest ^:parallel math-inside-aggregations-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "post aggregation math + math inside aggregations: max(venue_price) + min(venue_price - id)"
      (is (= [[1 -92]
              [2 -96]
              [3 -74]
              [4 -73]]
             (mt/formatted-rows
              [int int]
              (mt/run-mbql-query venues
                {:aggregation [[:+ [:max $price] [:min [:- $price $id]]]]
                 :breakout    [$price]})))))))

(deftest ^:parallel more-math-inside-aggregations-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "post aggregation math, including more than the basic 4 arithmetic ops: round(30 * (count / day(now)))"
      (is (= [[35175]] ;; 18760 orders total. 18760/16 = 1172.5 per day, which extrapolates to 35175.0 a month.
             (mt/formatted-rows
              [int]
              (mt/run-mbql-query orders
                {:aggregation [[:round [:* 30 [:/ [:count]
                                               ;; Want to divide by the day of the month, but that's unstable in tests.
                                               ;; So it's the 16th of the month forever.
                                               16 #_[:get-day [:now]]]]]]})))))))

(deftest ^:parallel integer-aggregation-division-test
  (testing "division of two sum aggregations (#30262)"
    (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
      (mt/dataset test-data
        (testing "expression parts not selected"
          (is (= [[27]]
                 (mt/formatted-rows
                  [int]
                  (mt/run-mbql-query orders
                    {:aggregation [[:/ [:sum $product_id] [:sum $quantity]]]})))))
        (testing "expression parts also selected"
          (is (= [[1885900 69540 27]]
                 (mt/formatted-rows
                  [int int int]
                  (mt/run-mbql-query orders
                    {:aggregation [[:sum $product_id]
                                   [:sum $quantity]
                                   [:/ [:sum $product_id] [:sum $quantity]]]})))))))))

(deftest ^:parallel aggregation-without-field-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "aggregation w/o field"
      (is (= [[1 23]
              [2 60]
              [3 14]
              [4  7]]
             (mt/formatted-rows
              [int int]
              (mt/run-mbql-query venues
                {:aggregation [[:+ 1 [:count]]]
                 :breakout    [$price]})))))))

(deftest ^:parallel sort-by-unnamed-aggregate-expression-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "Sorting by an un-named aggregate expression"
      (is (= [[1 2] [2 2] [12 2] [4 4] [7 4] [10 4] [11 4] [8 8]]
             (mt/formatted-rows
              [int int]
              (mt/run-mbql-query users
                {:aggregation [[:* [:count] 2]]
                 :breakout    [!month-of-year.last_login]
                 :order-by    [[:asc [:aggregation 0]]]})))))))

(deftest ^:parallel math-inside-the-aggregation-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "aggregation with math inside the aggregation :scream_cat:"
      (is (= [[1  44]
              [2 177]
              [3  52]
              [4  30]]
             (mt/formatted-rows
              [int int]
              (mt/run-mbql-query venues
                {:aggregation [[:sum [:+ $price 1]]]
                 :breakout    [$price]})))))))

(deftest ^:parallel named-expression-aggregation-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "check that we can name an expression aggregation w/ aggregation at top-level"
      (is (= {:rows    [[1  44]
                        [2 177]
                        [3  52]
                        [4  30]]
              :columns [(mt/format-name "price")
                        "sum_of_price"]}
             (mt/format-rows-by
              [int int]
              (mt/rows+column-names
               (mt/run-mbql-query venues
                 {:aggregation [[:aggregation-options [:sum [:+ $price 1]] {:name "sum_of_price"}]]
                  :breakout    [$price]}))))))
    (testing "check that we can name an expression aggregation w/ expression at top-level"
      (is (= {:rows    [[1 -19]
                        [2  77]
                        [3  -2]
                        [4 -17]]
              :columns [(mt/format-name "price")
                        "sum_41"]}
             (mt/format-rows-by
              [int int]
              (mt/rows+column-names
               (mt/run-mbql-query venues
                 {:aggregation [[:aggregation-options [:- [:sum $price] 41] {:name "sum_41"}]]
                  :breakout    [$price]}))))))))

(deftest ^:parallel named-aggregation-multiplying-an-aggregation-test
  (testing "a named custom aggregation that multiplies an aggregation (#12899, #13306)"
    (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
      (mt/dataset test-data
        (let [mp     (mt/metadata-provider)
              total  (lib.metadata/field mp (mt/id :orders :total))
              query  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                         (lib/aggregate (lib/with-expression-name (lib/* 2 (lib/max total)) "twice max total")))
              result (qp/process-query query)]
          (is (= ["twice max total"]
                 (map :display_name (mt/cols result))))
          (is (= [[318.7]]
                 (mt/formatted-rows [2.0] result))))))))

(defn- metrics-test-metadata-provider []
  (lib.tu/mock-metadata-provider
   (mt/metadata-provider)
   {:cards [{:id            1
             :dataset-query (mt/mbql-query venues
                              {:aggregation  [:sum $price]
                               :filter       [:> $price 1]
                               :source-table $$venues})
             :type          :metric}]}))

(deftest ^:parallel metrics-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "check that we can handle Metrics inside expression aggregation clauses"
      (is (= [[2 119]
              [3  40]
              [4  25]]
             (mt/formatted-rows
              [int int]
              (qp/process-query
               (lib/query
                (metrics-test-metadata-provider)
                (mt/mbql-query venues
                  {:aggregation  [:+ [:metric 1] 1]
                   :breakout     [$price]
                   :source-table "card__1"})))))))))

(deftest ^:parallel metrics-test-2
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "check that we can handle Metrics inside an `:aggregation-options` clause"
      (is (= {:rows    [[2 118]
                        [3  39]
                        [4  24]]
              :columns [(mt/format-name "price")
                        "auto_generated_name"]}
             (mt/format-rows-by
              [int int]
              (mt/rows+column-names
               (qp/process-query
                (lib/query
                 (metrics-test-metadata-provider)
                 (mt/mbql-query venues
                   {:aggregation  [[:aggregation-options [:metric 1] {:name "auto_generated_name"}]]
                    :breakout     [$price]
                    :source-table "card__1"}))))))))))

(deftest ^:parallel metrics-test-3
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "A named expression aggregation can multiply a nested metric sum"
      (let [mp     (metrics-test-metadata-provider)
            metric (lib.metadata/metric mp 1)
            price  (lib.metadata/field mp (mt/id :venues :price))
            query  (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                       (lib/aggregate (lib/with-expression-name (lib/* 2 (lib/ref metric)) "Double price sum"))
                       (lib/breakout price))
            result (qp/process-query query)]
        ;; The metric excludes price 1, so that breakout has no sum.
        (is (= [[1 nil] [2 236] [3 78] [4 48]]
               (mt/formatted-rows [int int] result)))
        (is (= "Double price sum" (:display_name (second (mt/cols result)))))))))

(deftest ^:parallel named-aggregations-metadata-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "check that named aggregations come back with the correct column metadata (#4002)"
      (is (=? (assoc (qp.test-util/aggregate-col :count)
                     :name         "auto_generated_name"
                     :display_name "Count of Things")
              (-> (mt/run-mbql-query venues
                    {:aggregation [[:aggregation-options ["COUNT"]
                                    {:name "auto_generated_name"
                                     :display-name "Count of Things"}]]})
                  mt/cols
                  first))))))

(deftest ^:parallel cumulative-count-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "check that we can use cumlative count in expression aggregations"
      (is (= [[1000]]
             (mt/format-rows-by
              [int]
              (mt/rows
               (mt/run-mbql-query venues
                 {:aggregation [["*" ["cum_count"] 10]]}))))))))

(deftest ^:parallel named-expressions-inside-expression-aggregations-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
    (testing "can we use named expressions inside expression aggregations?"
      (is (= [[406]]
             (mt/formatted-rows
              [int]
              (mt/run-mbql-query venues
                {:aggregation [[:sum [:expression "double-price"]]]
                 :expressions {"double-price" [:* $price 2]}})))))))

(deftest ^:parallel order-by-named-aggregation-test
  (testing "Ordering by a named aggregation whose alias has uppercase letters works (#18211)"
    (mt/test-drivers (mt/normal-drivers-with-feature :expression-aggregations)
      (mt/dataset test-data
        (is (= [["Doohickey" 156.6]
                ["Widget" 170.3]
                ["Gadget" 181.9]
                ["Gizmo" 185.5]]
               (mt/formatted-rows
                [str 1.0]
                (mt/run-mbql-query products
                  {:aggregation [[:aggregation-options [:sum $rating] {:name "MyCE"}]]
                   :breakout    [$category]
                   :order-by    [[:asc [:aggregation 0]]]}))))))))

(deftest ^:parallel aggregated-array-is-returned-correctly-test
  (testing "An aggregated array column should be returned in a readable format"
    (mt/test-drivers (mt/normal-drivers-with-feature :test/array-aggregation)
      (mt/dataset test-data
        (is (= [["Chez Jay" "Marlowe" "Musso & Frank Grill" "Pacific Dining Car" "Rush Street" "The Gorbals" "The Misfit Restaurant + Bar" "Yamashiro Hollywood"]
                ["Greenblatt's Delicatessen & Fine Wine Shop" "Handy Market"]]
               (->> (mt/native-query {:query (tx/agg-venues-by-category-id driver/*driver*)})
                    mt/process-query
                    mt/rows
                    (map second)
                    (map sort))))))))

(deftest ^:parallel aggregation-function-inside-expression-in-aggregation-test
  (testing "should allow using aggregation functions inside expressions in aggregation (metabase#52611)"
    (mt/test-drivers (mt/normal-driver-select {:+features [:expression-aggregations :binning]})
      (let [mp       (mt/metadata-provider)
            orders   (lib.metadata/table mp (mt/id :orders))
            total    (lib.metadata/field mp (mt/id :orders :total))
            subtotal (lib.metadata/field mp (mt/id :orders :subtotal))
            query    (-> (lib/query mp orders)
                         (lib/aggregate
                          (lib/case [[(lib/> (lib/sum total) 10) (lib/sum total)]]
                            (lib/sum subtotal)))
                         (lib/breakout (lib/with-binning total {:strategy :bin-width :bin-width 20})))]
        (is (= [[-60 26.96]
                [0 851.99]
                [20 71843.32]
                [40 204530.21]
                [60 283033.59]
                [80 233639.15]
                [100 270513.03]
                [120 317763.17]
                [140 128488.72]]
               (mt/formatted-rows [int 2.0] (qp/process-query query))))))))

(deftest aggregate-datetime-add-on-timestamp-test
  (mt/test-drivers (mt/normal-drivers-with-feature :expressions :date-arithmetics :set-timezone
                                                   :test/dynamic-dataset-loading)
    (mt/dataset attempted-murders-no-time
      (mt/with-report-timezone-id! "Pacific/Honolulu"
        (let [mp          (mt/metadata-provider)
              attempts    (lib.metadata/table mp (mt/id :attempts))
              datetime-tz (lib.metadata/field mp (mt/id :attempts :datetime_tz))
              query       (as-> (lib/query mp attempts) $
                            (lib/expression $ "shifted" (lib/datetime-add datetime-tz 12 :month))
                            (lib/aggregate $ (lib/count))
                            (lib/breakout $ (lib/with-temporal-bucket (lib/expression-ref $ "shifted") :month)))]
          (is (= [["2020-10-01T00:00:00-10:00" 1]
                  ["2020-11-01T00:00:00-10:00" 19]]
                 (mt/formatted-rows [str int] (qp/process-query query)))))))))
