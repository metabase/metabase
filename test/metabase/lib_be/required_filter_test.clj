(ns metabase.lib-be.required-filter-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]))

(def ^:private table {:id (meta/id :orders) :required-filter-set-at "2026-12-01T00:00:00Z"})

(def ^:private before "2026-11-01T00:00:00Z")

(deftest ^:parallel pre-existing-question?-test
  (testing "the first stage of a legacy or MBQL 5 stored query reads from the Table"
    (is (true? (lib-be/pre-existing-question? table before {:database (meta/id)
                                                            :type     :query
                                                            :query    {:source-table (meta/id :orders)}})))
    (is (true? (lib-be/pre-existing-question? table before (lib/query meta/metadata-provider
                                                                      (meta/table-metadata :orders))))))
  (testing "a stored query that only joins the Table, or reads from no Table, is not pre-existing"
    (let [products (lib/query meta/metadata-provider (meta/table-metadata :products))]
      (is (false? (lib-be/pre-existing-question?
                   table before
                   (lib/join products (lib/join-clause (meta/table-metadata :orders)
                                                       [(lib/= (meta/field-metadata :products :id)
                                                               (meta/field-metadata :orders :product-id))]))))))
    (is (false? (lib-be/pre-existing-question? table before (lib/native-query meta/metadata-provider "SELECT 1"))))
    (is (false? (lib-be/pre-existing-question? table before {})))))
