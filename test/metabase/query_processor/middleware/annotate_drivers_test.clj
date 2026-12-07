(ns ^:mb/driver-tests metabase.query-processor.middleware.annotate-drivers-test
  "The tests from [[metabase.query-processor.middleware.annotate-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.annotate-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.middleware.annotate-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest ^:parallel preserve-original-join-alias-e2e-test
  (testing "The join alias for the `:field_ref` in results metadata should match the one originally specified (#27464)"
    (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
      (let [join-alias "Products with a very long name - Product ID with a very long name"
            results    (mt/run-mbql-query orders
                         {:joins  [{:source-table $$products
                                    :condition    [:= $product_id [:field %products.id {:join-alias join-alias}]]
                                    :alias        join-alias
                                    :fields       [[:field %products.title {:join-alias join-alias}]]}]
                          :fields [$orders.id
                                   [:field %products.title {:join-alias join-alias}]]
                          :limit  4})]
        (doseq [[location metadata] {"data.cols"                     (mt/cols results)
                                     "data.results_metadata.columns" (get-in results [:data :results_metadata :columns])}]
          (testing location
            (is (=? (mt/$ids
                      [{:display_name "ID"
                        :field_ref    $orders.id}
                       {:display_name (str join-alias " → Title")
                        :field_ref    [:field %products.title {:join-alias join-alias}]}])
                    (map
                     #(select-keys % [:display_name :field_ref])
                     metadata)))))))))
