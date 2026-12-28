(ns ^:mb/driver-tests metabase.driver.sql.set-operation-test
  "End-to-end compile + run tests for set-operation queries (`UNION`, `UNION ALL`)."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase.driver :as driver]
   [metabase.driver.sql.query-processor :as sql.qp]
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

;; A set-operation joins its branches' SQL with no parentheses. A branch whose SQL would not work there, for example
;; because it ends in a limit, is a subselect. Any other branch is joined as is, without its `ORDER BY`.
(defn- first-branch
  "The HoneySQL of `query` as the first branch of a `UNION ALL`."
  [query]
  (first (:union-all (compile-body (lib/union-all [query (venues)])))))

(defn- subselect-of?
  "Whether `branch-hsql` is a subselect of all that `query` compiles to on its own."
  [branch-hsql query]
  (= {:select [:*], :from (compile-body query)}
     (update branch-hsql :from ffirst)))

(deftest ^:parallel compile-branch-order-by-without-limit-test
  (testing "the order of a branch with no limit means nothing, so its ORDER BY is dropped"
    (is (= (compile-body (venues))
           (first-branch (lib/order-by (venues) (meta/field-metadata :venues :id)))))))

(deftest ^:parallel compile-limited-branch-test
  (doseq [[clause limited] {:limit (lib/limit (venues) 3)
                            :page  (lib/with-page (venues) {:page 2, :items 3})}]
    (testing (str "a branch with a " clause " is a subselect that keeps its ORDER BY")
      (let [limited (lib/order-by limited (meta/field-metadata :venues :id))]
        (is (every? (compile-body limited) [:order-by :limit]))
        (is (subselect-of? (first-branch limited) limited))))))

(deftest ^:parallel compile-multi-stage-branch-test
  (testing "only a limit in the last stage of a branch makes it a subselect"
    (let [limited-last  (-> (venues) lib/append-stage (lib/limit 3))
          limited-first (-> (venues) (lib/limit 3) lib/append-stage)]
      (is (subselect-of? (first-branch limited-last) limited-last))
      (is (= (compile-body limited-first)
             (first-branch limited-first))))))

(deftest ^:parallel compile-native-branch-test
  (let [native (fn [sql]
                 (lib/native-query meta/metadata-provider sql
                                   {:lib/type :metadata/results, :columns (lib/returned-columns (venues))}
                                   nil))]
    (testing "a native branch is a subselect if its SQL may not work as a branch"
      (doseq [sql ["SELECT * FROM venues ORDER BY id"
                   "select * from venues\nlimit 3"
                   "SELECT * FROM venues FETCH FIRST 3 ROWS ONLY"
                   "SELECT * FROM venues UNION SELECT * FROM venues"
                   "WITH v AS (SELECT * FROM venues) SELECT * FROM v"]
              :let [query (native sql)]]
        (testing sql
          (is (subselect-of? (first-branch query) query)))))
    (testing "any other is not, because its columns may have no names that work in a subselect"
      (let [query (native "SELECT v.*, c.* FROM venues v JOIN categories c ON v.category_id = c.id")]
        (is (= (compile-body query)
               (first-branch query)))))))

(deftest ^:parallel compile-persisted-branch-test
  (testing "a branch that reads a persisted model is a subselect of the raw SQL"
    (let [persisted (assoc-in (venues) [:stages 0 :persisted-info/native] "SELECT * FROM cache_1 ORDER BY 1")
          hsql      (compile-body (lib/union-all [persisted (venues)]))
          [sql]     (sql.qp/format-honeysql :h2 hsql)]
      (is (= [:*] (:select (first (:union-all hsql)))))
      (is (str/includes? sql "(SELECT * FROM cache_1 ORDER BY 1)")))))

(defn- venue-ids-query
  "A query for the IDs of the venues with an ID below `n`."
  [mp n]
  (let [venues (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        id     (nb/find-col-with-spec venues (lib/visible-columns venues) {:is-main-group true} "ID")]
    (-> venues
        (lib/with-fields [id])
        (lib/filter (lib/< id n)))))

(defn- sorted-union-ids
  "The IDs that `union-query`, a set-operation, returns, sorted."
  [union-query]
  (->> (lib/wrap-as-cte union-query "both")
       qp/process-query
       (mt/formatted-rows [int])
       (map first)
       sort))

(deftest ^:parallel mixed-nested-set-operations-run-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all :set-operations/union]
                                             :+parent   :sql})
    (let [mp  (mt/metadata-provider)
          ids #(venue-ids-query mp 3)]
      (testing "a UNION in a UNION ALL removes duplicates only among its own branches"
        (is (= [1 1 2 2]
               (sorted-union-ids (lib/union-all [(ids) (lib/union [(ids) (ids)])]))
               (sorted-union-ids (lib/union-all [(lib/union [(ids) (ids)]) (ids)])))))
      (testing "a UNION removes the duplicates of a UNION ALL in it"
        (is (= [1 2]
               (sorted-union-ids (lib/union [(ids) (lib/union-all [(ids) (ids)])]))
               (sorted-union-ids (lib/union [(lib/union-all [(ids) (ids)]) (ids)]))))))))

(deftest ^:parallel ordered-branch-run-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all], :+parent :sql})
    (let [mp (mt/metadata-provider)]
      (testing "each branch applies its own order and limit"
        (let [last-two (fn [n]
                         (let [q (venue-ids-query mp n)]
                           (-> q
                               (lib/order-by (first (lib/orderable-columns q)) :desc)
                               (lib/limit 2))))]
          (is (= [1 2 3 4]
                 (sorted-union-ids (lib/union-all [(last-two 3) (last-two 5)]))))
          (testing "or page"
            (is (= [1 2 3 4]
                   (sorted-union-ids (lib/union-all [(-> (venue-ids-query mp 9)
                                                         (lib/order-by (lib.metadata/field mp (mt/id :venues :id)))
                                                         (lib/with-page {:page 2, :items 2}))
                                                     (venue-ids-query mp 3)])))))
          (testing "also as the only branch of a nested set-operation"
            (is (= [1 1 2 4 5]
                   (sorted-union-ids (lib/union-all [(lib/union-all [(last-two 6)])
                                                     (last-two 3)
                                                     (venue-ids-query mp 2)])))))))
      (testing "branches with a breakout, which adds an implicit order"
        (let [per-price (fn []
                          (let [venues (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
                            (-> venues
                                (lib/breakout (nb/find-col-with-spec venues (lib/breakoutable-columns venues)
                                                                     {:is-main-group true} "Price"))
                                (lib/aggregate (lib/count)))))
              rows      #(mt/formatted-rows [int int] (qp/process-query %))]
          (is (= (sort (mapcat rows [(per-price) (per-price)]))
                 (sort (rows (lib/wrap-as-cte (lib/union-all [(per-price) (per-price)]) "both"))))))))))

(deftest ^:parallel native-branch-run-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all], :+parent :sql})
    (testing "a native branch keeps its own ORDER BY and LIMIT"
      (let [mp      (mt/metadata-provider)
            ids     (venue-ids-query mp 5)
            limited (-> ids
                        (lib/order-by (first (lib/orderable-columns ids)) :desc)
                        (lib/limit 2))
            native  (lib/native-query mp
                                      (:query (qp.compile/compile-with-inline-parameters limited))
                                      {:lib/type :metadata/results, :columns (lib/returned-columns limited)}
                                      nil)]
        (is (= [1 2 3 4]
               (sorted-union-ids (lib/union-all [native (venue-ids-query mp 3)]))))))))

(deftest ^:parallel native-branch-with-duplicate-column-names-run-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all], :+parent :sql})
    (testing "a native branch can return columns that have the same name"
      (let [mp     (mt/metadata-provider)
            venues (lib.metadata/table mp (mt/id :venues))
            counts (-> (lib/query mp venues)
                       (lib/aggregate (lib/count))
                       (lib/aggregate (lib/count)))
            [sql]  (qp.store/with-metadata-provider mp
                     (sql.qp/format-honeysql driver/*driver*
                                             {:select [[[:count :*] :x] [[:count :*] :x]]
                                              :from   [[(sql.qp/->honeysql driver/*driver* venues)]]}))
            native (lib/native-query mp sql {:lib/type :metadata/results, :columns (lib/returned-columns counts)} nil)]
        (is (= [[100 100] [100 100]]
               (mt/formatted-rows [int int]
                                  (qp/process-query (lib/wrap-as-cte (lib/union-all [counts native]) "both")))))))))

(defn- count-matches [re s]
  (count (re-seq re s)))

(defn- join-on-ids
  "`query` inner-joined with `joined` on the first column of each. Returns only the columns of `query`."
  [query joined]
  (lib/join query (-> (lib/join-clause joined
                                       [(lib/= (first (lib/returned-columns query))
                                               (first (lib/returned-columns joined)))]
                                       :inner-join)
                      (lib/with-join-alias "j")
                      (lib/with-join-fields :none))))

(deftest ^:parallel branches-read-ctes-run-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all :set-operations/union
                                                         :left-join]
                                             :+parent   :sql})
    (let [mp       (mt/metadata-provider)
          a        (lib/wrap-as-cte (venue-ids-query mp 4) "a")
          other-a  (lib/wrap-as-cte (venue-ids-query mp 3) "a")
          upper-a  (lib/wrap-as-cte (venue-ids-query mp 3) "A")
          b        (lib/wrap-as-cte a "b")
          c        (lib/wrap-as-cte b "c")
          ids-with #(join-on-ids (venue-ids-query mp 6) %)]
      (doseq [[label union expected-ids cte-count]
              [["a shared CTE"                  (lib/union-all [a a])                       [1 1 2 2 3 3] 2]
               ["different CTEs with one name"  (lib/union-all [a other-a])                 [1 1 2 2 3]   3]
               ["names that differ in case"     (lib/union-all [a upper-a])                 [1 1 2 2 3]   3]
               ["a CTE that reads another"      (lib/union-all [b a])                       [1 1 2 2 3 3] 3]
               ["a chain of CTEs"               (lib/union-all [c c])                       [1 1 2 2 3 3] 4]
               ["a CTE in a join"               (lib/union-all [(ids-with a) (ids-with a)]) [1 1 2 2 3 3] 2]
               ["a chain of CTEs in a join"     (lib/union-all [(ids-with c) other-a])      [1 1 2 2 3]   5]
               ["a nested set-operation"        (lib/union-all [(lib/union [a other-a]) a]) [1 1 2 2 3 3] 3]
               ["a CTE made of a set-operation" (lib/union-all [(lib/wrap-as-cte (lib/union [a other-a]) "a") a])
                [1 1 2 2 3 3] 4]]]
        (testing label
          (is (= expected-ids (sorted-union-ids union)))
          (testing "each CTE is in the SQL once"
            (is (= cte-count
                   (count-matches #"(?i)__mb_cte_\w+[\"`\]]?\s+AS\s*\("
                                  (:query (qp.compile/compile (lib/wrap-as-cte union "both"))))))))))))

(deftest ^:parallel chained-ctes-in-join-run-test
  (testing "a join can read a chain of CTEs that it declares"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :left-join], :+parent :sql})
      (let [mp     (mt/metadata-provider)
            chain  (reduce lib/wrap-as-cte (venue-ids-query mp 4) ["a" "b" "c"])
            joined (join-on-ids (venue-ids-query mp 6) chain)]
        (is (= [1 2 3]
               (sort (map first (mt/formatted-rows [int] (qp/process-query joined))))))))))

(deftest ^:parallel join-declares-cte-with-outer-name-run-test
  (testing "a join can declare a CTE with the name of an outer CTE that another outer CTE reads"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :left-join], :+parent :sql})
      (let [mp     (mt/metadata-provider)
            chain  (reduce lib/wrap-as-cte (venue-ids-query mp 5) ["a" "b"])
            other  (lib/wrap-as-cte (venue-ids-query mp 3) "a")]
        (doseq [[outer joined] [[chain other] [other chain]]]
          (is (= [1 2]
                 (sort (map first (mt/formatted-rows [int] (qp/process-query (join-on-ids outer joined))))))))))))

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
