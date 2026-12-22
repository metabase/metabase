(ns ^:mb/driver-tests metabase.driver.sql.set-operation-test
  "End-to-end compile + run tests for set-operation queries (`UNION`, `UNION ALL`)."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.notebook-helpers :as nb]
   [metabase.query-processor :as qp]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.store :as qp.store]
   [metabase.test :as mt]))

(defn- compile-body
  "Compile a set-operation body directly via the internal helper.

  Exercises the HoneySQL shape without needing a driver that supports :stage-ctes."
  ([q] (compile-body :h2 q))
  ([driver q]
   (qp.store/with-metadata-provider meta/metadata-provider
     ((requiring-resolve 'metabase.driver.sql.query-processor/compile-query-like) driver q))))

(driver/register! ::sql-no-distinct-union :parent :sql :abstract? true)

(defmethod driver/database-supports? [::sql-no-distinct-union :set-operations/union]
  [_driver _feature _db]
  false)

(defn- venues [] (lib.tu/venues-query))

(deftest ^:parallel compile-union-all-test
  (testing "UNION ALL compiles to a HoneySQL :union-all with one entry per branch"
    (let [hsql (compile-body (lib/union-all [(venues) (venues)]))]
      (is (contains? hsql :union-all))
      (is (= 2 (count (:union-all hsql)))))))

(deftest ^:parallel compile-union-test
  (testing "UNION compiles to a HoneySQL :union"
    (let [hsql (compile-body (lib/union [(venues) (venues)]))]
      (is (contains? hsql :union))
      (is (= 2 (count (:union hsql)))))))

(deftest ^:parallel compile-single-branch-test
  (testing "a single-branch set-operation short-circuits to the branch — no :union verb wrapper"
    (let [hsql (compile-body (lib/union-all [(venues)]))]
      (is (not (contains? hsql :union-all)))
      (is (not (contains? hsql :union)))
      (is (contains? hsql :select)))))

(deftest ^:parallel compile-respects-per-op-feature-flag-test
  (testing "the set-operation compile path rejects an op the driver does not support"
    (testing "union compile throws"
      (is (thrown-with-msg?
           Exception #"(?i)database.*does not support set operation :union"
           (compile-body ::sql-no-distinct-union (lib/union [(venues) (venues)])))))
    (testing "union-all compile still works"
      (let [hsql (compile-body ::sql-no-distinct-union (lib/union-all [(venues) (venues)]))]
        (is (contains? hsql :union-all))))))

(deftest ^:parallel compile-nested-set-operation-test
  (testing "nested set-operations compile — a branch that's itself a set-operation works"
    (let [inner (lib/union-all [(venues) (venues)])
          outer (lib/union-all [(venues) inner])
          hsql  (compile-body outer)]
      (is (contains? hsql :union-all))
      (is (= 2 (count (:union-all hsql))))
      (testing "the inner branch is itself a :union-all form"
        (is (some #(contains? % :union-all) (:union-all hsql)))))))

(deftest ^:parallel compile-set-operation-cte-body-test
  (testing "a CTE whose body is a set-operation compiles — outer pipeline reads the CTE"
    ;; Requires a driver that supports :stage-ctes for the user-CTE compile path.
    ;; Use `mt/test-drivers` so that `use-stage-ctes?` returns true.
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all], :+parent :sql})
      (let [mp     (mt/metadata-provider)
            venues (lib.metadata/table mp (mt/id :venues))
            base   (lib/query mp venues)
            q      (-> (lib/union-all [base base]) (lib/wrap-as-cte "combined"))
            native (-> q qp/process-query :data :native_form :query)]
        (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_combined[\"`]?\s+AS" native))
        (is (re-find #"(?i)UNION\s+ALL" native))))))

(deftest ^:parallel compile-set-operation-to-sql-test
  (testing "the SQL for a set-operation-bodied CTE contains the right verb"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes
                                                           :set-operations/union-all
                                                           :set-operations/union]
                                               :+parent :sql})
      (let [mp      (mt/metadata-provider)
            venues  (lib.metadata/table mp (mt/id :venues))
            base    (lib/query mp venues)
            sql-for (fn [q] (:query (qp.compile/compile (lib/wrap-as-cte q "combined"))))]
        (is (re-find #"(?i)UNION\s+ALL"
                     (sql-for (lib/union-all [base base]))))
        (is (re-find #"(?i)UNION(?!\s+ALL)"
                     (sql-for (lib/union [base base]))))))))

(deftest ^:parallel union-all-run-test
  (testing "running a UNION ALL returns rows from both branches"
    ;; Day-one shape: wrap the set-operation as a CTE so the QP pipeline (nest-for-pivot etc.) sees a pipeline query.
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all], :+parent :sql})
      (let [mp     (mt/metadata-provider)
            venues (lib.metadata/table mp (mt/id :venues))
            base   (lib/query mp venues)
            q      (-> (lib/union-all [base base]) (lib/wrap-as-cte "both"))
            base-n (count (mt/rows (qp/process-query base)))
            q-n    (count (mt/rows (qp/process-query q)))]
        (is (= (* 2 base-n) q-n))))))

(deftest ^:parallel union-dedup-run-test
  (testing "running a UNION of the same branch twice returns distinct rows only"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union], :+parent :sql})
      (let [mp     (mt/metadata-provider)
            venues (lib.metadata/table mp (mt/id :venues))
            base   (lib/query mp venues)
            q      (-> (lib/union [base base]) (lib/wrap-as-cte "both"))
            base-n (count (mt/rows (qp/process-query base)))
            q-n    (count (mt/rows (qp/process-query q)))]
        (is (= base-n q-n))))))

(deftest ^:parallel product-analytics-events-union-shape-test
  (testing "product-analytics use-case: two heterogeneous event sources unioned as a CTE,
            outer pipeline breakouts + aggregates over the unified events"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all], :+parent :sql})
      (let [mp               (mt/metadata-provider)
            orders           (lib.metadata/table mp (mt/id :orders))
            checkins         (lib.metadata/table mp (mt/id :checkins))
            ;; Branch 1 — events from `orders`: (user_id, id). Branches must share positional :effective-type.
            orders-base      (lib/query mp orders)
            orders-user-id   (nb/find-col-with-spec orders-base (lib/visible-columns orders-base)
                                                    (:display-name orders) "User ID")
            orders-id        (nb/find-col-with-spec orders-base (lib/visible-columns orders-base)
                                                    (:display-name orders) "ID")
            orders-events    (lib/with-fields orders-base [orders-user-id orders-id])
            ;; Branch 2 — events from `checkins`: same (user_id, id) projection.
            checkins-base    (lib/query mp checkins)
            checkins-user-id (nb/find-col-with-spec checkins-base (lib/visible-columns checkins-base)
                                                    (:display-name checkins) "User ID")
            checkins-id      (nb/find-col-with-spec checkins-base (lib/visible-columns checkins-base)
                                                    (:display-name checkins) "ID")
            checkins-events  (lib/with-fields checkins-base [checkins-user-id checkins-id])
            ;; UNION ALL → wrap as the "events" CTE; outer stage breaks out per user, aggregates count.
            events           (-> (lib/union-all [orders-events checkins-events])
                                 (lib/wrap-as-cte "events"))
            user-id-col      (nb/find-col-with-spec events (lib/breakoutable-columns events)
                                                    "events" "User ID")
            per-user         (-> events
                                 (lib/breakout user-id-col)
                                 (lib/aggregate (lib/count)))]
        (mt/with-native-query-testing-context per-user
          (let [native (-> per-user qp/process-query :data :native_form :query)]
            (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_events[\"`]?\s+AS" native))
            (is (re-find #"(?i)UNION\s+ALL" native)))
          ;; Breakout by user_id → one row per distinct user_id across both sources; sum of counts
          ;; must equal (orders rows + checkins rows).
          (let [orders-n   (count (mt/rows (qp/process-query (lib/query mp orders))))
                checkins-n (count (mt/rows (qp/process-query (lib/query mp checkins))))
                rows       (mt/formatted-rows [int int] (qp/process-query per-user))]
            (is (= (+ orders-n checkins-n)
                   (transduce (map second) + rows)))))))))
