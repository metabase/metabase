(ns ^:mb/driver-tests metabase-enterprise.transforms-inspector.context-drivers-test
  "The tests from [[metabase-enterprise.transforms-inspector.context-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-inspector.context :as context]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- joined-orders-products-query
  "Build a LEFT JOIN query between orders and products."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/join (-> (lib/join-clause
                       (lib.metadata/table mp (mt/id :products))
                       [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                               (-> (lib.metadata/field mp (mt/id :products :id))
                                   (lib/with-join-alias "Products")))])
                      (lib/with-join-alias "Products")
                      (lib/with-join-fields :all))))))

(deftest ^:parallel extract-sources-mbql-with-joins-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (testing "MBQL: extracts multiple source tables from joined query"
      (let [transform {:source {:type :query :query (joined-orders-products-query)}
                       :name   "test"}
            sources   (context/extract-sources transform)
            table-ids (set (map :table-id sources))]
        (is (>= (count sources) 2))
        (is (contains? table-ids (mt/id :orders)))
        (is (contains? table-ids (mt/id :products)))))))

(deftest ^:parallel build-context-with-joins-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (testing "build-context extracts join structure from MBQL query with LEFT JOIN"
      (let [transform {:id     1
                       :source {:type :query
                                :query (joined-orders-products-query)}
                       :target {:schema "nonexistent" :name "nonexistent_table" :type "table"}
                       :name   "test"}
            ctx (context/build-context transform)]
        (is (true? (:has-joins? ctx)))
        (is (= 1 (count (:join-structure (:mbql-context ctx)))))
        (let [join (first (:join-structure (:mbql-context ctx)))]
          (is (= :left-join (:strategy join)))
          (is (= "Products" (:alias join)))
          (is (= (mt/id :products) (:source-table join))))
        (testing "visited-fields includes join fields"
          (is (seq (get-in ctx [:visited-fields :all]))))
        (testing "multiple source tables detected"
          (is (>= (count (:sources ctx)) 2)))))))

(deftest ^:parallel build-context-column-matches-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (testing "build-context populates column-matches when target exists"
      ;; Use products table as a fake target to avoid running a transform
      (let [products-table (t2/select-one :model/Table :id (mt/id :products))
            transform {:id     1
                       :source {:type :query
                                :query (joined-orders-products-query)}
                       :target {:schema (:schema products-table)
                                :name   (:name products-table)
                                :type   "table"}
                       :name   "test"}
            ctx (context/build-context transform)]
        (is (some? (:target ctx)))
        (is (true? (:has-column-matches? ctx)))
        (is (seq (:column-matches ctx)))
        (testing "column matches have expected structure"
          (let [m (first (:column-matches ctx))]
            (is (map? (:output-field m)))
            (is (string? (:name (:output-field m))))
            (is (seq (:input-columns m)))))))))
