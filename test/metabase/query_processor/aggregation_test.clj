(ns metabase.query-processor.aggregation-test
  "Tests for MBQL aggregations."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.aggregation-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.aggregation-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [mb.hawk.assert-exprs.approximately-equal :as =?]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.preprocess :as qp.preprocess]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]))

(deftest ^:parallel field-settings-for-aggregate-fields-test
  (testing "Does `:settings` show up for aggregate Fields?"
    (qp.store/with-metadata-provider (lib.tu/merged-mock-metadata-provider
                                      (mt/metadata-provider)
                                      {:fields [{:id       (mt/id :venues :price)
                                                 :settings {:decimals 2}}]})
      (let [results (mt/run-mbql-query venues
                      {:aggregation [[:sum $price]]})]
        (is (=? (assoc (qp.test-util/aggregate-col :sum :venues :price)
                       :settings {:decimals 2})
                (or (-> results mt/cols first)
                    results)))))))

(deftest ^:parallel click-behavior-settings-dont-flow-into-count-aggregations-test
  (testing (str "Click/link behavior configured on a Field should not flow into count-like aggregations whose "
                "result is a count, not a value drawn from the field (#83416).")
    (qp.store/with-metadata-provider (lib.tu/merged-mock-metadata-provider
                                      (mt/metadata-provider)
                                      {:fields [{:id       (mt/id :venues :price)
                                                 :settings {:view_as   "link"
                                                            :link_text "{{name}}"
                                                            :link_url  "https://example.com/{{id}}"}}]})
      (let [price [:field (mt/id :venues :price) nil]]
        (doseq [aggregation [[:count price]
                             [:cum-count price]
                             [:distinct price]
                             [:count-where [:> price 1]]]]
          (testing (str (first aggregation))
            (let [col (-> (mt/run-mbql-query venues {:aggregation [aggregation]}) mt/cols first)]
              (is (nil? (get-in col [:settings :view_as]))))))))))

(deftest ^:parallel semantic-type-for-aggregate-fields-test
  (testing "Does `:semantic-type` show up for aggregate Fields? (#38022)"
    (qp.store/with-metadata-provider (lib.tu/merged-mock-metadata-provider
                                      (mt/metadata-provider)
                                      {:fields [{:id            (mt/id :venues :price)
                                                 :semantic-type :type/Currency}]})
      (let [price [:field (mt/id :venues :price) nil]]
        (doseq [[aggregation expected-semantic-type]
                [[[:sum price] :type/Currency]
                 [[:count price] :type/Quantity]
                 [[:cum-count price] :type/Quantity]
                 [[:avg price] :type/Currency]
                 [[:distinct price] :type/Quantity]
                 [[:max price] :type/Currency]
                 [[:median price] :type/Currency]
                 [[:min price] :type/Currency]
                 [[:share [:< price 10]] :type/Percentage]
                 [[:stddev price] :type/Currency]
                 [[:cum-sum price] :type/Currency]
                 [[:var price] nil]
                 [[:count-where [:> price 10]] :type/Quantity]
                 [[:sum-where price [:> price 10]] :type/Currency]
                 [[:percentile price 0.9] nil]]]
          (let [results (mt/run-mbql-query venues {:aggregation aggregation})]
            (testing (format "The %s Aggregation's semantic-type should be: %s" (first aggregation) expected-semantic-type)
              (is (= expected-semantic-type
                     (:semantic_type
                      (or (-> results mt/cols first)
                          results)))))))))))

(deftest ^:parallel aggregate-boolean-without-type-test
  (testing "Legacy breakout on boolean field should work correctly (#34286)"
    (mt/dataset places-cam-likes
      (is (= {false 1, true 2}
             (into {}
                   (mt/formatted-rows
                    [boolean int]
                    (mt/run-mbql-query places
                      {:breakout     [[:field %liked nil]]
                       :aggregation  [["count"]]})))))))
  (testing "Legacy breakout on boolean field with explicit type should work correctly (#34286)"
    (mt/dataset places-cam-likes
      (is (= {false 1, true 2}
             (into {}
                   (mt/formatted-rows
                    [boolean int]
                    (mt/run-mbql-query places
                      {:breakout     [[:field %liked {:base-type :type/Boolean}]]
                       :aggregation  [["count"]]}))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Measure Tests                                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest ^:parallel measure-results-test
  (testing "Execute query with measure through full QP, verify results match equivalent direct aggregation"
    (let [mp (mt/metadata-provider)
          measure-definition (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                 (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :products :price)))))
          mp (lib.tu/mock-metadata-provider
              mp
              {:measures [{:id         1
                           :name       "Total Price"
                           :table-id   (mt/id :products)
                           :definition measure-definition}]})
          measure-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                            (lib/aggregate (lib.metadata/measure mp 1)))]
      (is (= (mt/rows (qp/process-query measure-definition))
             (mt/rows (qp/process-query measure-query)))))))

(deftest ^:parallel nested-measure-results-test
  (testing "Execute query with nested measures, verify results"
    (let [mp (mt/metadata-provider)
          measure2-definition (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                  (lib/aggregate (lib/count)))
          mp (lib.tu/mock-metadata-provider
              mp
              {:measures [{:id         2
                           :name       "Product Count"
                           :table-id   (mt/id :products)
                           :definition measure2-definition}]})
          measure1-definition (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                  (lib/aggregate (lib/* (lib.metadata/measure mp 2) 10)))
          mp (lib.tu/mock-metadata-provider
              mp
              {:measures [{:id         1
                           :name       "Product Count x10"
                           :table-id   (mt/id :products)
                           :definition measure1-definition}]})
          measure-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                            (lib/aggregate (lib.metadata/measure mp 1)))
          direct-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                           (lib/aggregate (lib/* (lib/count) 10)))]
      (is (= (mt/rows (qp/process-query direct-query))
             (mt/rows (qp/process-query measure-query)))))))

(deftest ^:parallel measure-with-breakout-test
  (testing "Measure works correctly with breakout"
    (let [mp (mt/metadata-provider)
          measure-definition (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                 (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :products :price)))))
          mp (lib.tu/mock-metadata-provider
              mp
              {:measures [{:id         1
                           :name       "Total Price"
                           :table-id   (mt/id :products)
                           :definition measure-definition}]})
          measure-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                            (lib/aggregate (lib.metadata/measure mp 1))
                            (lib/breakout (lib.metadata/field mp (mt/id :products :category))))
          direct-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                           (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :products :price))))
                           (lib/breakout (lib.metadata/field mp (mt/id :products :category))))]
      (is (= (mt/rows (qp/process-query direct-query))
             (mt/rows (qp/process-query measure-query)))))))

(deftest ^:parallel measure-with-segment-test
  (testing "Measure with segment reference works through full QP pipeline"
    (let [mp (mt/metadata-provider)
          mp (lib.tu/mock-metadata-provider
              mp
              {:segments [{:id         1
                           :name       "Affordable Venues"
                           :table-id   (mt/id :venues)
                           :definition (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                           (lib/filter (lib/< (lib.metadata/field mp (mt/id :venues :price)) 4)))}]})
          measure-definition (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                 (lib/aggregate (lib/count-where (lib.metadata/segment mp 1))))
          mp (lib.tu/mock-metadata-provider
              mp
              {:measures [{:id         1
                           :name       "Affordable Venue Count"
                           :table-id   (mt/id :venues)
                           :definition measure-definition}]})
          measure-query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                            (lib/aggregate (lib.metadata/measure mp 1)))
          direct-query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                           (lib/aggregate (lib/count-where (lib/< (lib.metadata/field mp (mt/id :venues :price)) 4))))]
      (is (= (mt/rows (qp/process-query direct-query))
             (mt/rows (qp/process-query measure-query)))))))

(deftest ^:parallel measure-multi-stage-query-test
  (testing "Measure works correctly when referenced in a subsequent stage (field ref should use operator name, not display name)"
    (let [mp (mt/metadata-provider)
          measure-definition (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                 (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :products :price)))))
          mp (lib.tu/mock-metadata-provider
              mp
              {:measures [{:id         1
                           :name       "Total Price"
                           :table-id   (mt/id :products)
                           :definition measure-definition}]})
          measure-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                            (lib/breakout (lib.metadata/field mp (mt/id :products :category)))
                            (lib/aggregate (lib.metadata/measure mp 1))
                            lib/append-stage)
          measure-cols (lib/filterable-columns measure-query)
          measure-col (m/find-first #(= (:name %) "sum") measure-cols)
          measure-query (lib/filter measure-query (lib/> measure-col 100))
          direct-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                           (lib/breakout (lib.metadata/field mp (mt/id :products :category)))
                           (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :products :price))))
                           lib/append-stage)
          direct-cols (lib/filterable-columns direct-query)
          direct-col (m/find-first #(= (:name %) "sum") direct-cols)
          direct-query (lib/filter direct-query (lib/> direct-col 100))]
      (is (= (mt/rows (qp/process-query direct-query))
             (mt/rows (qp/process-query measure-query)))))))

(deftest ^:parallel measure-maintains-aggregation-refs-test
  (testing "the aggregation that replaces a :measure ref should keep the :measure's :lib/uuid, so :aggregation refs pointing to it are still valid"
    (let [mp          (mt/metadata-provider)
          definition  (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                          (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :venues :price)))))
          mp          (lib.tu/mock-metadata-provider
                       mp
                       {:measures [{:id         1
                                    :name       "Total Revenue"
                                    :table-id   (mt/id :venues)
                                    :definition definition}]})
          measure     (lib.metadata/measure mp 1)
          query       (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                          (lib/aggregate measure)
                          (as-> <> (lib/order-by <> (lib/aggregation-ref <> 0))))]
      (is (=? {:stages [{:aggregation [[:sum {:lib/uuid (=?/same :uuid)} [:field {} (mt/id :venues :price)]]]
                         :order-by    [[:asc {} [:aggregation {} (=?/same :uuid)]]]}]}
              (qp.preprocess/preprocess query))))))
