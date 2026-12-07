(ns ^:mb/driver-tests metabase.indexed-entities.models.model-index-drivers-test
  "The tests from [[metabase.indexed-entities.models.model-index-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.indexed-entities.models.model-index-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.indexed-entities.models.model-index-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [malli.error :as me]
   [metabase.driver.util :as driver.u]
   [metabase.indexed-entities.models.model-index :as model-index]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]))

(deftest ^:parallel fetch-values-test
  (mt/test-drivers (disj (mt/normal-drivers) :mongo)
    (mt/dataset test-data
      (doseq [[scenario query [field-refs]]
              (remove nil?
                      [[:mbql (mt/mbql-query products {:fields [$id $title]})]
                       [:mbql-custom-column (mt/mbql-query products
                                              {:expressions
                                               {"inc-id"
                                                [:+ $id 1]
                                                "full-name"
                                                [:concat $title "custom"]}})
                        [[[:expression "inc-id"] [:expression "full-name"]]]]
                       [:native (mt/native-query
                                 (qp.compile/compile
                                  (mt/mbql-query products {:fields [$id $title]})))]
                       (when (driver.u/supports? (:engine (mt/db)) :left-join (mt/db))
                         [:join (mt/mbql-query people
                                  {:joins [{:fields       :all,
                                            :source-table $$orders,
                                            :condition    [:=
                                                           $people.id
                                                           &Orders.orders.user_id],
                                            :alias        "Orders"}
                                           {:fields       :all,
                                            :source-table $$products,
                                            :condition    [:=
                                                           &Orders.orders.product_id
                                                           &Products.products.id],
                                            :alias        "Products"}]})
                          [(mt/$ids [&Products.products.id &Products.products.title])]])])]
        (mt/with-temp [:model/Card model (mt/card-with-source-metadata-for-query
                                          query)]
          (testing (str "scenario: " scenario)
            (let [[pk-ref value-ref] (or field-refs
                                         (->> model :result_metadata (map :field_ref)))
                  [error values]  (#'model-index/fetch-values {:id        1
                                                               :model_id  (u/the-id model)
                                                               :pk_ref    pk-ref
                                                               :value_ref value-ref})]
              (is (nil? error))
              (is (> (count values) 0))
              ;; oracle returns BigDecimal ids so need `number?` rather than `int?`
              (is (mr/validate [:sequential [:tuple number? string?]] values)
                  (-> (mr/explain [:sequential [:tuple number? string?]] values)
                      (me/humanize))))))))))
