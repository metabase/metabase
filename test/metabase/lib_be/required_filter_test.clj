(ns metabase.lib-be.required-filter-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]))

(def ^:private set-at (t/offset-date-time 2026 12 1 0 0 0 0 (t/zone-offset 0)))

(def ^:private table {:id (meta/id :orders) :required-filter-set-at set-at})

(def ^:private before (t/offset-date-time 2026 11 1 0 0 0 0 (t/zone-offset 0)))

(def ^:private after (t/offset-date-time 2026 12 2 0 0 0 0 (t/zone-offset 0)))

(def ^:private orders-query (lib/query meta/metadata-provider (meta/table-metadata :orders)))

(deftest ^:parallel pre-existing-question?-test
  (testing "a question created before the rule whose query starts from the Table is pre-existing"
    (is (true? (lib-be/pre-existing-question? table before orders-query))))
  (testing "a legacy stored query, without a metadata provider, counts the same"
    (is (true? (lib-be/pre-existing-question? table before {:database (meta/id)
                                                            :type     :query
                                                            :query    {:source-table (meta/id :orders)}}))))
  (testing "the timestamps may be strings or carry different offsets"
    (is (true? (lib-be/pre-existing-question? (assoc table :required-filter-set-at "2026-12-01T00:00:00Z")
                                              "2026-12-01T00:30:00+01:00"
                                              orders-query)))
    (is (false? (lib-be/pre-existing-question? table
                                               (t/offset-date-time 2026 12 1 0 30 0 0 (t/zone-offset 0))
                                               orders-query))))
  (testing "a timestamp with no offset is read as UTC"
    (is (true? (lib-be/pre-existing-question? table (t/local-date-time 2026 11 30 23 30) orders-query)))
    (is (false? (lib-be/pre-existing-question? table (t/local-date-time 2026 12 1 0 30) orders-query))))
  (testing "a question created at or after the rule is not pre-existing"
    (is (false? (lib-be/pre-existing-question? table after orders-query)))
    (is (false? (lib-be/pre-existing-question? table set-at orders-query))))
  (testing "a Table with no rule makes no question pre-existing"
    (is (false? (lib-be/pre-existing-question? (dissoc table :required-filter-set-at) before orders-query))))
  (testing "a stored query that starts from another Table or only joins the Table is not pre-existing"
    (let [products (lib/query meta/metadata-provider (meta/table-metadata :products))]
      (is (false? (lib-be/pre-existing-question? table before products)))
      (is (false? (lib-be/pre-existing-question?
                   table before
                   (lib/join products (lib/join-clause (meta/table-metadata :orders)
                                                       [(lib/= (meta/field-metadata :products :id)
                                                               (meta/field-metadata :orders :product-id))])))))))
  (testing "a native or empty stored query is not pre-existing"
    (is (false? (lib-be/pre-existing-question? table before (lib/native-query meta/metadata-provider "SELECT 1"))))
    (is (false? (lib-be/pre-existing-question? table before {})))))
