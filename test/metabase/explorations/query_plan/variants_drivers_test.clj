(ns ^:mb/driver-tests metabase.explorations.query-plan.variants-drivers-test
  "The tests from [[metabase.explorations.query-plan.variants-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase.explorations.query-plan.variants :as variants]
   [metabase.explorations.query-plan.variants-test :as variants-test]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]))

(defn- run-top-n-other [{:keys [card-id k]}]
  (let [ctx {:mp      (mt/metadata-provider)
             :card    (variants-test/products-count-card card-id)
             :target  (variants-test/category-target)
             :dim     variants-test/category-dim
             :segment nil
             :params  {:k k}}
        q   (variants/dataset-query "top-n-other" ctx)]
    ;; The query orders by metric desc; `pin-other-last` (run by the runner on
    ;; the QP result) moves `(Other)` to the end. Mirror that here so the test
    ;; exercises the same effective ordering the chart sees.
    ;; Coerce the count column to `long`: some drivers (e.g. Oracle) return
    ;; aggregate counts as BigDecimal, which would break exact `=` comparison
    ;; against the expected Long literals even though the ordering is identical.
    (->> (variants/pin-other-last "top-n-other" (qp/process-query q))
         :data :rows
         (mapv (fn [[label cnt]] [label (long cnt)])))))

(deftest ^:parallel top-n-other-row-order-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "top-n-other sorts non-Other rows by metric desc and pins (Other) last,
              even when (Other) has the largest metric value."
      ;; Sample PRODUCTS counts: Widget 54, Gadget 53, Gizmo 51, Doohickey 42.
      ;; With k=2 the top buckets are Widget/Gadget; (Other) rollup = Gizmo+Doohickey = 93.
      (is (= [["Widget" 54] ["Gadget" 53] ["(Other)" 93]]
             (run-top-n-other {:card-id 9000001 :k 2}))))
    (testing "when k >= distinct dim values, no (Other) row appears — just the dim values
              sorted by metric desc."
      (is (= [["Widget" 54] ["Gadget" 53] ["Gizmo" 51] ["Doohickey" 42]]
             (run-top-n-other {:card-id 9000002 :k 4}))))))

(def ^:private product-id-fk-dim
  {:dimension_id   "d-product-id"
   :display_name   "Product ID"
   :effective_type :type/Integer
   :semantic_type  :type/FK})

(deftest ^:parallel top-n-other-numeric-fk-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "top-n-other on a numeric FK dim stringifies the bucket labels, so the CASE
              expression is single-typed — a mixed CASE (numeric THEN arms, string (Other)
              ELSE arm) is rejected by strict warehouses (UXW-4757)"
      (let [ctx  {:mp      (mt/metadata-provider)
                  :card    (variants-test/orders-count-card 9000005)
                  :target  [:field (mt/id :orders :product_id) nil]
                  :dim     product-id-fk-dim
                  :segment nil
                  :params  {:k 2}}
            rows (-> (variants/pin-other-last
                      "top-n-other"
                      (qp/process-query (variants/dataset-query "top-n-other" ctx)))
                     :data :rows)]
        (is (= 3 (count rows)) "top 2 ids + (Other)")
        (is (every? string? (map first rows))
            "every bucket label — discovered ids and (Other) — is a string")
        (is (= "(Other)" (first (last rows))))))))
