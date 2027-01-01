(ns metabase-enterprise.transforms-inspector.lens.join-analysis-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-inspector.context :as context]
   [metabase-enterprise.transforms-inspector.lens.core :as lens.core]
   [metabase-enterprise.transforms-inspector.lens.join-analysis :as join-analysis]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]
   [metabase.transforms-base.util :as transforms-base.u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment join-analysis/keep-me)

;;; -------------------------------------------------- MBQL tests --------------------------------------------------

(defn- preprocess-query-with-join
  "Build and preprocess a query with a single left join between orders and products."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/join (-> (lib/join-clause
                       (lib.metadata/table mp (mt/id :products))
                       [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                               (-> (lib.metadata/field mp (mt/id :products :id))
                                   (lib/with-join-alias "Products")))])
                      (lib/with-join-alias "Products")
                      (lib/with-join-fields :all)))
        transforms-base.u/massage-sql-query
        qp.preprocess/preprocess)))

(defn- preprocess-query-with-multi-condition-join
  "Build and preprocess a query with a multi-condition left join."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/join (-> (lib/join-clause
                       (lib.metadata/table mp (mt/id :products))
                       [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                               (-> (lib.metadata/field mp (mt/id :products :id))
                                   (lib/with-join-alias "Products")))
                        (lib/> (lib.metadata/field mp (mt/id :orders :quantity))
                               (-> (lib.metadata/field mp (mt/id :products :rating))
                                   (lib/with-join-alias "Products")))])
                      (lib/with-join-alias "Products")
                      (lib/with-join-fields :all)))
        transforms-base.u/massage-sql-query
        qp.preprocess/preprocess)))

(deftest ^:parallel ^:mb/driver-tests make-join-step-query-mbql-single-condition-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (testing "single-condition left join produces two aggregations: COUNT(*) and COUNT(CASE ...)"
      (let [preprocessed (preprocess-query-with-join)
            join         (first (lib/joins preprocessed 0))
            result       (#'join-analysis/make-join-step-query-mbql preprocessed 1 join)
            aggs         (lib/aggregations result 0)]
        (is (= 2 (count aggs))
            "should have COUNT(*) and COUNT(CASE WHEN condition THEN 1 END)")))))

(deftest ^:parallel ^:mb/driver-tests make-join-step-query-mbql-multi-condition-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (testing "multi-condition left join still produces two aggregations"
      (let [preprocessed (preprocess-query-with-multi-condition-join)
            join         (first (lib/joins preprocessed 0))
            result       (#'join-analysis/make-join-step-query-mbql preprocessed 1 join)
            aggs         (lib/aggregations result 0)]
        (is (= 2 (count aggs))
            "multi-condition join should still produce COUNT(*) + COUNT(CASE WHEN ... AND ... THEN 1 END)")))))

;;; -------------------------------------------------- Native tests --------------------------------------------------

(defn- native-ctx
  "The context of a native transform that runs `sql` against the test data."
  [sql]
  (let [products (t2/select-one :model/Table :id (mt/id :products))]
    (context/build-context {:id     1
                            :name   "test"
                            :source {:type :query, :query (lib/native-query (mt/metadata-provider) sql)}
                            :target {:type "table", :schema (:schema products), :name (:name products)}})))

(defn- join-analysis-lens [ctx]
  (when (lens.core/lens-applicable? :join-analysis ctx)
    (lens.core/get-lens ctx "join-analysis")))

(deftest ^:parallel native-joins-that-cannot-be-counted-explain-why-test
  (mt/test-driver :h2
    (doseq [[reason joins sql]
            [[:non-table-source
              [{:alias "C", :strategy :left-join}]
              (str "WITH c AS (SELECT ID FROM PRODUCTS) "
                   "SELECT o.ID FROM ORDERS o LEFT JOIN c ON c.ID = o.PRODUCT_ID")]
             [:joins-in-subqueries
              []
              (str "WITH c AS (SELECT o.ID FROM ORDERS o JOIN PRODUCTS p ON p.ID = o.PRODUCT_ID) "
                   "SELECT * FROM c")]
             [:set-operation
              []
              (str "SELECT o.ID FROM ORDERS o JOIN PRODUCTS p ON p.ID = o.PRODUCT_ID "
                   "UNION ALL SELECT ID FROM PEOPLE")]
             [:comma-join
              [{:alias "P", :strategy :cross-join}]
              "SELECT o.ID FROM ORDERS o, PRODUCTS p WHERE p.ID = o.PRODUCT_ID"]]]
      (testing reason
        (is (=? {:complexity  {:level :fast}
                 :cards       []
                 :unavailable {:reason reason, :message string?, :joins joins}}
                (join-analysis-lens (native-ctx sql))))))))

(deftest ^:parallel native-joins-that-can-be-counted-have-cards-test
  (mt/test-driver :h2
    (let [lens (join-analysis-lens
                (native-ctx "SELECT o.ID FROM ORDERS o LEFT JOIN PRODUCTS p ON p.ID = o.PRODUCT_ID"))]
      (is (=? {:complexity {:level :very-slow}, :cards [{:id "base-count"} {:id "join-step-1"} {:id "table-1-count"}]}
              lens))
      (is (not (contains? lens :unavailable))))))

(deftest ^:parallel native-query-without-joins-has-no-join-analysis-test
  (mt/test-driver :h2
    (is (nil? (join-analysis-lens (native-ctx "SELECT ID FROM ORDERS WHERE ID IN (SELECT ID FROM PRODUCTS)"))))
    (is (nil? (join-analysis-lens (native-ctx "SELECT ID FROM ORDERS UNION ALL SELECT ID FROM PRODUCTS"))))))

(deftest ^:parallel unresolved-table-refusal-test
  (mt/test-driver :h2
    (testing "joins that sql-tools can count are refused when Metabase does not know one of the tables"
      (is (=? {:unavailable {:reason :unresolved-table, :joins [{:alias "X", :strategy :inner-join}]}}
              (join-analysis-lens
               (native-ctx "SELECT o.ID FROM ORDERS o JOIN NOT_SYNCED x ON x.ID = o.PRODUCT_ID")))))))
