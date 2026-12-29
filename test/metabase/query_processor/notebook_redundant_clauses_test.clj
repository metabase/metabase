(ns metabase.query-processor.notebook-redundant-clauses-test
  "Results with and without the clauses that [[metabase.lib.notebook/remove-redundant-clauses]] removes."
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]))

(defn- rows [query]
  (mt/rows (qp/process-query query)))

(deftest ^:parallel removed-clauses-keep-the-result-test
  (let [mp      (mt/metadata-provider)
        orders  (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        counted (lib/aggregate orders (lib/count))
        grouped (-> orders
                    (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total))))
                    (lib/breakout (lib.metadata/field mp (mt/id :orders :product_id)))
                    lib/append-stage)
        summed  (m/find-first #(= "sum" (:name %)) (lib/visible-columns grouped))]
    (doseq [[description query]
            [["A sort and a limit of 1 on one row"
              (-> counted (lib/order-by (lib/aggregation-ref counted 0)) (lib/limit 1))]
             ["A column selection in a later stage that summarizes"
              (-> grouped
                  (lib/aggregate (lib/avg summed))
                  (assoc-in [:stages 1 :fields] [(lib/ref summed)]))]]]
      (testing description
        (let [cleaned (lib/remove-redundant-clauses query)]
          (is (not= query cleaned))
          (is (= (rows query) (rows cleaned))))))
    (testing "A limit of 0 is kept, because it removes the one row"
      ;; `lib/limit` takes only a positive limit, but an agent's query can carry a limit of 0.
      (let [query (assoc-in counted [:stages 0 :limit] 0)]
        (is (= query (lib/remove-redundant-clauses query)))
        (is (= [] (rows query)))
        (is (= 1 (count (rows counted))))))))
