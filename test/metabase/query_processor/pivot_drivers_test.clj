(ns ^:mb/driver-tests metabase.query-processor.pivot-drivers-test
  "The tests from [[metabase.query-processor.pivot-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.pivot-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.pivot :as lib.pivot]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.lib.util :as lib.util]
   [metabase.query-processor :as qp.core]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.middleware.normalize-query :as qp.middleware.normalize]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.pivot.test-util :as qp.pivot.test-util]
   [metabase.query-processor.settings :as qp.settings]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.util.match :as match]))

(set! *warn-on-reflection* true)

(defn- orders-pivot-query
  "Build a pivot query against `orders` with the breakouts in `fields` and an MBQL `:pivot` clause
  pointing at the given row/column indexes into the breakout vector. Uses `lib.pivot/with-pivot` (not
  legacy top-level keys) because the stale-UUID bug this test guards against is specific to the stage
  `:pivot` clause — legacy keys never propagate to sub-queries' stages."
  [fields rows-idx cols-idx]
  (let [mp    (mt/metadata-provider)
        base  (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) q
                (reduce (fn [q f] (lib/breakout q (lib.metadata/field mp (mt/id :orders f)))) q fields)
                (lib/aggregate q (lib/count)))
        uuids (mapv lib.options/uuid (lib/breakouts base))]
    (lib.pivot/with-pivot base
      {:rows               (mapv uuids rows-idx)
       :columns            (mapv uuids cols-idx)
       :show-row-totals    true
       :show-column-totals true})))

(deftest ^:mb/driver-tests pivot-returns-every-rollup-bitmask-test
  (testing "every pivot flow emits rows for every grouping-combo bitmask"
    (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
      (mt/dataset test-data
        (let [native? (driver.u/supports? driver/*driver* :native-pivot-tables (mt/db))
              sql?    (isa? driver/hierarchy driver/*driver* :sql)
              ;; `use-native-pivot-tables` picks the primary runner between `run-pivot-query-multi`
              ;; (false) and `run-sql-pivot-query` (true). `:qp.pivot/forced-shape` picks which
              ;; sub-shape `run-sql-pivot-query` compiles.
              flows   (cond-> [{:flow :multi-query, :setting false, :shape nil}]
                        sql?    (conj {:flow :union-all,          :setting true,  :shape :union-all})
                        native? (conj {:flow :native-pivot-query, :setting true,  :shape :native-pivot-query}))
              shapes  [{:label       "1 row x 1 col over 2 breakouts"
                        :fields      [:product_id :user_id]
                        :rows-idx    [0]
                        :cols-idx    [1]
                        :bitmask-set #{0 1 2 3}}
                       {:label       "2 rows x 1 col over 3 breakouts"
                        :fields      [:product_id :user_id :quantity]
                        :rows-idx    [0 1]
                        :cols-idx    [2]
                        :bitmask-set #{0 2 3 4 6 7}}
                       {:label       "1 row x 2 cols over 3 breakouts"
                        :fields      [:product_id :user_id :quantity]
                        :rows-idx    [2]
                        :cols-idx    [0 1]
                        :bitmask-set #{0 3 4 7}}]]
          (doseq [{:keys [label fields rows-idx cols-idx bitmask-set]} shapes
                  {:keys [flow setting shape]}                         flows]
            (testing (str label " / flow = " flow)
              (let [forced (cond-> (orders-pivot-query fields rows-idx cols-idx)
                             shape (lib.util/update-query-stage -1 assoc :qp.pivot/forced-shape shape))]
                (mt/with-temporary-setting-values [use-native-pivot-tables setting]
                  (qp.pivot.test-util/without-pivot-parity-check
                   (let [rows     (mt/rows (qp.pivot/run-pivot-query forced))
                         bitmasks (into (sorted-set) (map #(long (nth % (count fields)))) rows)]
                     (is (= bitmask-set bitmasks)))))))))))))

(deftest ^:parallel generate-queries-test
  (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
    (let [metadata-provider (mt/metadata-provider)
          query             (lib/query
                             metadata-provider
                             {:database   (mt/id)
                              :query      {:source-table (mt/$ids $$orders)
                                           :aggregation  [[:count] [:sum (mt/$ids $orders.quantity)]]
                                           :breakout     [(mt/$ids $orders.user_id->people.state)
                                                          (mt/$ids $orders.user_id->people.source)
                                                          (mt/$ids $orders.product_id->products.category)]}
                              :type       :query
                              :parameters []
                              :pivot-rows [1 0]
                              :pivot-cols [2]})]
      (testing "can generate queries for each new breakout"
        (let [expected (mt/$ids
                         [{:query {:breakout    [$orders.user_id->people.state
                                                 $orders.user_id->people.source
                                                 $orders.product_id->products.category]}}
                          {:query {:breakout    [$orders.user_id->people.source
                                                 $orders.product_id->products.category]}}
                          {:query {:breakout    [$orders.product_id->products.category]}}
                          {:query {:breakout    [$orders.user_id->people.state
                                                 $orders.user_id->people.source]}}
                          {:query {:breakout    [$orders.user_id->people.source]}}
                          {:query {}}])
              expected (for [query expected]
                         (-> query
                             (assoc :database (mt/id)
                                    :type       :query
                                    :parameters []
                                    :pivot-rows [1 0]
                                    :pivot-cols [2])
                             (assoc-in [:query :aggregation] [[:count] [:sum (mt/$ids $orders.quantity)]])
                             (assoc-in [:query :source-table] (mt/$ids $$orders))))
              expected (for [query expected]
                         (match/replace-all (lib/query metadata-provider query)
                           {:lib/uuid _} (assoc &match :lib/uuid string?)))
              actual   (#'qp.pivot/generate-queries query {:pivot-rows [1 0] :pivot-cols [2]})]
          (is (= 6 (count actual)))
          (doseq [i (range 6)]
            (testing (format "Query #%d" i)
              (is (=? (nth expected i)
                      (nth actual i))))))))))

(deftest ^:parallel ^:mb/driver-tests pivot-with-expression-referencing-breakout-e2e-test
  (testing "pivot with a breakout that references an expression"
    (mt/test-drivers (conj (mt/normal-drivers-with-feature :native-pivot-tables) :h2)
      (mt/dataset test-data
        (let [mp       (mt/metadata-provider)
              products (lib.metadata/table mp (mt/id :products))
              price    (lib.metadata/field mp (mt/id :products :price))
              category (lib.metadata/field mp (mt/id :products :category))
              q        (-> (lib/query mp products)
                           (lib/expression "doubled" (lib/* price 2))
                           (as-> q (lib/breakout q category)
                             (lib/breakout q (lib/expression-ref q "doubled")))
                           (lib/aggregate (lib/count)))
              q        (assoc q :pivot_rows [0] :pivot_cols [1])
              result   (qp.pivot/run-pivot-query q)
              rows     (get-in result [:data :rows])
              pgs      (mapv #(nth % 2) rows)]
          (is (pos? (:row_count result)))
          (is (= (sort pgs) pgs)
              "rows should appear in non-decreasing pivot-grouping order"))))))

(deftest ^:parallel measure-in-pivot-table-test
  (testing "a :measure clause used inside a pivot query executes like the equivalent inline aggregation"
    (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
      (let [mp         (mt/metadata-provider)
            total      (lib.metadata/field mp (mt/id :orders :total))
            quantity   (lib.metadata/field mp (mt/id :orders :quantity))
            definition (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/aggregate (lib/sum total)))
            mp         (lib.tu/mock-metadata-provider
                        mp
                        {:measures [{:id         1
                                     :name       "Sum of Total"
                                     :table-id   (mt/id :orders)
                                     :definition definition}]})
            pivot      (fn [agg]
                         (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                             (lib/aggregate agg)
                             (lib/breakout quantity)))
            measure-pivot (pivot (lib.metadata/measure mp 1))
            inline-pivot  (pivot (lib/sum total))]
        ;; the spliced measure must produce the same pivot output (leaf + grand-total rows) as
        ;; the equivalent inline sum aggregation
        (is (= (mt/rows (qp.pivot/run-pivot-query inline-pivot))
               (mt/rows (qp.pivot/run-pivot-query measure-pivot))))))))

(deftest ^:parallel single-combo-ua-preserves-user-order-by-test
  ;; every SQL driver can compile the union-all shape
  (mt/test-drivers (filter #(isa? driver/hierarchy % :sql) (qp.pivot.test-util/applicable-drivers))
    (testing "UA compilation must honor user :order-by when there's only one grouping-set combo"
      (let [mp       (mt/metadata-provider)
            orders   (lib.metadata/table mp (mt/id :orders))
            prod-id  (lib.metadata/field mp (mt/id :orders :product_id))
            query    (-> (lib/query mp orders)
                         (lib/breakout prod-id)
                         (lib/aggregate (lib/count))
                         (as-> q (lib/order-by q (lib/aggregation-ref q 0) :desc))
                         (merge {:pivot-rows         [0]
                                 :pivot-cols         []
                                 :show-row-totals    false
                                 :show-column-totals false}))
            forced   (lib.util/update-query-stage query -1 assoc :qp.pivot/forced-shape :union-all)
            counts   (mapv last (mt/rows (qp.pivot/run-pivot-query forced)))]
        (is (apply >= counts)
            (str "Expected counts DESC; got: " counts))))))

(deftest ^:parallel cumulative-sum-pivot-test
  (testing "Cumulative sum over non-temporal breakouts gives the same values in the pivot QP as in a plain query (#52483)"
    (mt/test-drivers (mt/normal-drivers-with-feature :window-functions/cumulative)
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                      (lib/aggregate (lib/cum-sum (lib.metadata/field mp (mt/id :products :price))))
                      (lib/breakout (lib.metadata/field mp (mt/id :products :category)))
                      (lib/breakout (lib.metadata/field mp (mt/id :products :vendor))))
            plain (->> (qp/process-query query)
                       (mt/formatted-rows [str str 2.0]))
            pivot (->> (qp.pivot/run-pivot-query query)
                       (mt/formatted-rows [str str int 2.0])
                       (filter (comp zero? #(nth % 2)))
                       (map (juxt first second last)))]
        (is (= plain pivot))))))

(deftest ^:parallel offset-pivot-test
  (testing "Window functions like OFFSET (... OVER ...) should work correctly with the pivot QP (#70088)"
    (mt/test-drivers (mt/normal-drivers-with-feature :window-functions/cumulative :window-functions/offset)
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/aggregate (lib/count))
                      (lib/aggregate (-> (lib/offset (lib/count) -1)
                                         (lib/update-options assoc :display-name "Previous Count")))
                      (lib/breakout (-> (lib.metadata/field mp (mt/id :orders :created_at))
                                        (lib/with-temporal-bucket :year))))]
        ;;       Created At                  | Pivot Group | Count | Previous Count
        (is (=? [[#"2016-01-01(?:T00:00:00Z)?" 0               744    nil]
                 [#"2017-01-01(?:T00:00:00Z)?" 0              3610    744]
                 [#"2018-01-01(?:T00:00:00Z)?" 0              5834   3610]
                 [#"2019-01-01(?:T00:00:00Z)?" 0              6578   5834]
                 [#"2020-01-01(?:T00:00:00Z)?" 0              1994   6578]
                 [nil                          1             18760    nil]]
                (mt/formatted-rows
                 [str int int int]
                 (qp.pivot/run-pivot-query query))))))))

(deftest ^:parallel offset-pivot-test-2
  (testing "Window functions like OFFSET (... OVER ...) should work correctly with the pivot QP ... with two breakouts (#70888)"
    (mt/test-drivers (mt/normal-drivers-with-feature :window-functions/cumulative :window-functions/offset)
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/join (lib.metadata/table mp (mt/id :products)))
                      (lib/aggregate (lib/count))
                      (lib/aggregate (-> (lib/offset (lib/count) -1)
                                         (lib/update-options assoc :display-name "Previous Count")))
                      (lib/breakout (-> (lib.metadata/field mp (mt/id :orders :created_at))
                                        (lib/with-temporal-bucket :year)))
                      (as-> $query (lib/breakout $query (lib.tu.notebook/find-col-with-spec
                                                         $query
                                                         (lib/breakoutable-columns $query)
                                                         {:display-name #".*Products$"}
                                                         {:display-name "Category"}))))]
        ;;       Created At                  | Category  | Pivot Group | Count | Previous Count
        (is (=? [[#"2016-01-01(?:T00:00:00Z)?" "Doohickey" 0             177     nil]
                 [#"2017-01-01(?:T00:00:00Z)?" "Doohickey" 0             805     177]
                 [#"2018-01-01(?:T00:00:00Z)?" "Doohickey" 0             1206    805]
                 [#"2019-01-01(?:T00:00:00Z)?" "Doohickey" 0             1352    1206]
                 [#"2020-01-01(?:T00:00:00Z)?" "Doohickey" 0             436     1352]
                 [#"2016-01-01(?:T00:00:00Z)?" "Gadget"    0             199     nil]
                 [#"2017-01-01(?:T00:00:00Z)?" "Gadget"    0             938     199]
                 [#"2018-01-01(?:T00:00:00Z)?" "Gadget"    0             1505    938]
                 [#"2019-01-01(?:T00:00:00Z)?" "Gadget"    0             1783    1505]
                 [#"2020-01-01(?:T00:00:00Z)?" "Gadget"    0             514     1783]
                 [#"2016-01-01(?:T00:00:00Z)?" "Gizmo"     0             158     nil]
                 [#"2017-01-01(?:T00:00:00Z)?" "Gizmo"     0             864     158]
                 [#"2018-01-01(?:T00:00:00Z)?" "Gizmo"     0             1592    864]
                 [#"2019-01-01(?:T00:00:00Z)?" "Gizmo"     0             1664    1592]
                 [#"2020-01-01(?:T00:00:00Z)?" "Gizmo"     0             506     1664]
                 [#"2016-01-01(?:T00:00:00Z)?" "Widget"    0             210     nil]
                 [#"2017-01-01(?:T00:00:00Z)?" "Widget"    0             1003    210]
                 [#"2018-01-01(?:T00:00:00Z)?" "Widget"    0             1531    1003]
                 [#"2019-01-01(?:T00:00:00Z)?" "Widget"    0             1779    1531]
                 [#"2020-01-01(?:T00:00:00Z)?" "Widget"    0             538     1779]
                 [nil                          "Doohickey" 1             3976    nil]
                 [nil                          "Gadget"    1             4939    3976]
                 [nil                          "Gizmo"     1             4784    4939]
                 [nil                          "Widget"    1             5061    4784]
                 [#"2016-01-01(?:T00:00:00Z)?" nil         2             744     nil]
                 [#"2017-01-01(?:T00:00:00Z)?" nil         2             3610    744]
                 [#"2018-01-01(?:T00:00:00Z)?" nil         2             5834    3610]
                 [#"2019-01-01(?:T00:00:00Z)?" nil         2             6578    5834]
                 [#"2020-01-01(?:T00:00:00Z)?" nil         2             1994    6578]
                 [nil                          nil         3             18760   nil]]
                (mt/formatted-rows
                 [str str int int int]
                 (qp.pivot/run-pivot-query query))))))))

(deftest pivot-query-uses-custom-limit-test
  (testing "Pivot queries use a custom higher limit instead of the caller's constraints, so data stays consistent"
    ;; The multi-query path overrides the caller's `:constraints :max-results` with `pivot-query-max-rows`; the native
    ;; single-query path doesn't, so results legitimately diverge — this test is multi-query-only.
    (qp.pivot.test-util/with-multi-query-pivot!
      (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
        ;; The pivot-query has 2 aggregations (count, sum-of-quantity), so the pivot limit is 200k/2 = 100k.
        ;; Even though we pass max-results=50, the pivot limit overrides it, so all rows come through.
        (let [query   (qp.pivot.test-util/pivot-query)
              query   (assoc query :constraints {:max-results 50})
              results (qp.pivot/run-pivot-query query)
              rows    (mt/formatted-rows [str str str int int int] results)
              ;; pivot-grouping is column index 3 (state, source, category, pivot-grouping, count, sum)
              ;; Group 0 = all breakouts (detail rows)
              ;; Group 7 = grand total (no breakouts)
              detail-rows       (filter #(zero? (nth % 3)) rows)
              grand-total-row   (first (filter #(= 7 (nth % 3)) rows))
              detail-count-sum  (reduce + (map #(nth % 4) detail-rows))
              grand-total-count (nth grand-total-row 4)]
          (testing "All detail rows are returned (not truncated to caller's max-results)"
            (is (> (count detail-rows) 50)
                "Detail rows should exceed the caller's max-results=50 because the pivot limit overrides it"))
          (testing "The grand total row exists"
            (is (some? grand-total-row)))
          (testing "Detail rows sum to the grand total — data is consistent"
            (is (= detail-count-sum grand-total-count)
                (str "Detail count sum (" detail-count-sum ") should equal grand total ("
                     grand-total-count ") because pivot uses its own higher limit"))))))))

(deftest pivot-query-short-circuits-when-master-hits-limit-test
  (testing "When the master pivot query hits the row limit, remaining sub-queries are skipped and truncation is signaled"
    ;; The native pivot path is a single GROUPING SETS query, so the per-sub-query row cap doesn't apply — this test
    ;; intentionally exercises multi-query-only behavior.
    (qp.pivot.test-util/with-multi-query-pivot!
      (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
        ;; Use the standard pivot-query but override the pivot limit to be very small.
        ;; The master query (state × source × category) produces ~200+ rows.
        ;; With pivot-max-result-rows 20, the limit is 20/2=10 per sub-query.
        (mt/with-temporary-setting-values [qp.settings/pivot-max-result-rows 20]
          (let [query   (qp.pivot.test-util/pivot-query)
                results (qp.pivot/run-pivot-query query)
                rows    (mt/rows results)]
            (testing "Only master query rows are returned (no subtotals/totals since sub-queries were skipped)"
              ;; All rows should be pivot-grouping=0 (the master query's group)
              (is (every? #(zero? (nth % 3)) rows)
                  "All rows should be from the master query (pivot-grouping=0)"))
            (testing "The result includes pivot_rows_truncated flag"
              (is (= 10 (get-in results [:data :pivot_rows_truncated]))
                  "Should signal truncation with the row count"))))))))

(deftest pivot-query-with-high-unaggregated-row-limit-test
  (testing "Pivot queries don't fail when MB_UNAGGREGATED_QUERY_ROW_LIMIT exceeds the pivot row limit (#72157)"
    ;; This exercises the multi-query path's per-sub-query constraint plumbing; the native path doesn't use it.
    (qp.pivot.test-util/with-multi-query-pivot!
      (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
        ;; pivot-query has 2 aggregations, so pivot-limit = 20/2 = 10.
        ;; Setting unaggregated-query-row-limit to 15 means max-results-bare-rows (15) > max-results (10),
        ;; which violates the constraint schema without the fix.
        ;; Pre-set :constraints like the API layer does (see qp.api/run-query-async+pivot).
        (mt/with-temporary-setting-values [qp.settings/pivot-max-result-rows 20
                                           qp.settings/unaggregated-query-row-limit 15]
          (let [query   (-> (qp.pivot.test-util/pivot-query)
                            (assoc :constraints (qp.constraints/default-query-constraints)))
                results (qp.pivot/run-pivot-query query)]
            (is (<= 2 (count (get-in query [:query :aggregation])))
                "Sanity check: pivot-query should have at least 2 aggregations")
            (is (not= :failed (:status results))
                "Pivot query should not fail with a constraint violation")))))))

(defn- native-pivot-two-breakout-query
  "An orders breakout product × user × count pivot query, used by the native-pivot limit/ordering tests to
  exercise all four grouping sets `#{0 1 2 3}`."
  []
  (let [mp         (mt/metadata-provider)
        orders     (lib.metadata/table mp (mt/id :orders))
        product-id (lib.metadata/field mp (mt/id :orders :product_id))
        user-id    (lib.metadata/field mp (mt/id :orders :user_id))]
    (-> (lib/query mp orders)
        (lib/breakout product-id)
        (lib/breakout user-id)
        (lib/aggregate (lib/count)))))

(deftest native-pivot-exceeds-default-aggregated-cap-test
  (testing "Native pivot path returns more than `default-aggregated-query-row-limit` rows when the detail set is bigger — the whole point of the pivot-specific cap"
    (qp.pivot.test-util/with-single-query-pivot!
      (mt/test-drivers (mt/normal-drivers-with-feature :native-pivot-tables)
        ;; `orders` has 18,760 rows, 18,076 unique `(product_id, user_id)` tuples. Add rollups + grand total
        ;; and we're well past the plain aggregated cap of 10,000.
        (let [default-aggregated-max (:max-results (qp.constraints/default-query-constraints))
              query                  (-> (native-pivot-two-breakout-query)
                                         (merge {:pivot_rows [0] :pivot_cols [1]}))
              results                (qp.pivot/run-pivot-query query)]
          (testing "row count exceeds the default aggregated cap"
            (is (< default-aggregated-max (count (mt/rows results)))))
          (testing "no truncation flag (we're well under `pivot-max-result-rows`)"
            (is (not (contains? (:data results) :pivot_rows_truncated)))))))))

(deftest native-pivot-caps-max-results-at-pivot-cap-test
  (testing "Native pivot path caps `:constraints :max-results` at `pivot-max-result-rows` but honors a smaller caller-supplied value"
    (qp.pivot.test-util/with-single-query-pivot!
      (mt/test-drivers (mt/normal-drivers-with-feature :native-pivot-tables)
        (mt/with-temporary-setting-values [qp.settings/pivot-max-result-rows 100]
          (let [run (fn [caller-max]
                      (qp.pivot/run-pivot-query
                       (-> (native-pivot-two-breakout-query)
                           (cond-> caller-max (assoc :constraints {:max-results caller-max}))
                           (assoc :pivot_rows [0] :pivot_cols [1]))))]
            (testing "caller's smaller `:max-results` is honored"
              (let [results (run 10)]
                (is (= 10 (count (mt/rows results))))
                (is (= 10 (get-in results [:data :pivot_rows_truncated])))))
            (testing "caller's larger `:max-results` is clamped to `pivot-max-result-rows`"
              (let [results (run 500)]
                (is (= 100 (count (mt/rows results))))
                (is (= 100 (get-in results [:data :pivot_rows_truncated])))))
            (testing "no caller `:max-results` falls back to `pivot-max-result-rows`"
              (let [results (run nil)]
                (is (= 100 (count (mt/rows results))))
                (is (= 100 (get-in results [:data :pivot_rows_truncated])))))))))))

(deftest native-pivot-caps-max-results-bare-rows-test
  (testing "Native pivot path caps `:max-results-bare-rows` at `pivot-max-result-rows` so it stays ≤ `:max-results`"
    (qp.pivot.test-util/with-single-query-pivot!
      (mt/test-drivers (mt/normal-drivers-with-feature :native-pivot-tables)
        (mt/with-temporary-setting-values [qp.settings/pivot-max-result-rows 10]
          ;; `:max-results-bare-rows` (2000) > `pivot-max-result-rows` (10). Without the cap, the
          ;; constraints middleware rejects the query with
          ;; `max-results-bare-rows must be less than or equal to max-results`.
          (let [query   (-> (native-pivot-two-breakout-query)
                            (merge {:constraints {:max-results-bare-rows 2000}
                                    :pivot_rows  [0]
                                    :pivot_cols  [1]}))
                results (qp.pivot/run-pivot-query query)]
            (testing "query completes without a constraint-schema violation"
              (is (= :completed (:status results))))
            (testing "row count is capped at `pivot-max-result-rows` and the truncation flag fires"
              (is (= 10 (count (mt/rows results))))
              (is (= 10 (get-in results [:data :pivot_rows_truncated]))))))))))

(deftest native-pivot-emits-rollups-before-details-test
  (testing "Native pivot path returns rows in pivot-grouping DESC order so totals survive `:max-results` truncation"
    (qp.pivot.test-util/with-single-query-pivot!
      (mt/test-drivers (mt/normal-drivers-with-feature :native-pivot-tables)
        (doseq [shape [:native-pivot-query :union-all]]
          (testing (str "forced-shape " shape)
            (let [query   (-> (native-pivot-two-breakout-query)
                              (merge {:pivot_rows [0] :pivot_cols [1]})
                              qp.middleware.normalize/normalize-preprocessing-middleware
                              (lib.util/update-query-stage -1 assoc :qp.pivot/forced-shape shape))
                  results (qp.pivot/run-pivot-query query)]
              (testing "all four grouping sets present and emitted in rollups-first (DESC) order"
                ;; `long` on each `pivot-grouping` so drivers that return it as BigDecimal (e.g. Oracle) compare equal.
                (is (= [3 2 1 0] (into [] (comp (map #(long (nth % 2))) (distinct))
                                       (mt/rows results))))))))))))

(deftest ^:parallel filters-query-test
  (testing "Pivot queries with a filter on a breakout column complete successfully"
    (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
      (is (=? {:status :completed}
              (qp.pivot/run-pivot-query (qp.pivot.test-util/filters-query)))))))

(deftest ^:parallel show-totals-flags-test
  (testing "show-row-totals / show-column-totals flags select which grouping sets are returned end-to-end"
    (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
      (let [base      (qp.pivot.test-util/pivot-query false)
            run       (fn [r? c?]
                        (qp.pivot/run-pivot-query
                         (merge base {:pivot-rows         [1 0]
                                      :pivot-cols         [2]
                                      :show-row-totals    r?
                                      :show-column-totals c?})))
            groupings (fn [result] (into #{} (map #(nth % 3)) (mt/rows result)))]
        ;; For 3 breakouts with `:pivot-rows [1 0] :pivot-cols [2]`, breakout-combinations produces six grouping
        ;; sets selectively driven by the two totals flags. The pivot-grouping bitmask values for each:
        (testing "both totals on → all six grouping sets present"
          (is (= #{0 1 3 4 5 7} (groupings (run true true)))))
        (testing "show-column-totals false → subtotal-row and grand-total sets absent"
          (is (= #{0 4} (groupings (run true false)))))
        (testing "show-row-totals false → row-totals column and its subtotals absent"
          (is (= #{0 1 3} (groupings (run false true)))))
        (testing "both totals off → only the detail grouping set"
          (is (= #{0} (groupings (run false false)))))))))

(deftest ^:parallel pivoting-same-name-breakouts-end-to-end-test
  (testing "Pivot queries with same-named breakout columns produce results with both columns intact (#52769)"
    (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
      (let [mp     (mt/metadata-provider)
            orders (lib.metadata/table mp (mt/id :orders))
            base   (-> (lib/query mp orders)
                       (lib/aggregate (lib/count))
                       (lib/breakout (lib.metadata/field mp (mt/id :orders :id)))
                       (lib/filter (lib/< (lib.metadata/field mp (mt/id :orders :id)) 5)))
            ;; second breakout is people.id reached via the orders.user_id FK — its display-name is also "ID".
            people-id-fk (lib.tu.notebook/find-col-with-spec
                          base
                          (lib/breakoutable-columns base)
                          {:display-name "User"}
                          {:display-name "ID"})
            query  (-> base
                       (lib/breakout people-id-fk)
                       (merge {:pivot-rows [0] :pivot-cols [1]}))
            result (qp.pivot/run-pivot-query query)
            names  (map :name (mt/cols result))]
        (is (=? {:status :completed} result))
        (testing "result has two distinct ID-like column names (dedup applied)"
          (is (= 2 (count (filter #(re-find #"(?i)^id(_\d+)?$" %) names)))
              (str "names: " (pr-str names))))))))

(deftest ^:parallel pivot-with-many-aggregation-types-test
  (testing "Pivot queries with one aggregation per type (count, sum, min, max, distinct) compile and execute through both paths"
    (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
      (let [mp       (mt/metadata-provider)
            orders   (lib.metadata/table mp (mt/id :orders))
            quantity (lib.metadata/field mp (mt/id :orders :quantity))
            query    (-> (lib/query mp orders)
                         (lib/aggregate (lib/count))
                         (lib/aggregate (lib/sum quantity))
                         (lib/aggregate (lib/min quantity))
                         (lib/aggregate (lib/max quantity))
                         (lib/aggregate (lib/distinct quantity))
                         (lib.tu.notebook/add-breakout {:display-name "User"} {:display-name "Source"})
                         (lib.tu.notebook/add-breakout {:display-name "Product"} {:display-name "Category"})
                         (merge {:pivot-rows [0] :pivot-cols [1]}))]
        (is (=? {:status :completed}
                (qp.pivot/run-pivot-query query)))))))

(deftest ^:parallel pivot-with-earlier-stage-summarization-test
  (testing "Pivot queries work when an earlier stage has its own aggregation + breakouts"
    (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
      (let [mp         (mt/metadata-provider)
            orders     (lib.metadata/table mp (mt/id :orders))
            ;; Stage 1: aggregate count, breakout on people.source × products.category.
            with-stage (-> (lib/query mp orders)
                           (lib/aggregate (lib/count))
                           (lib.tu.notebook/add-breakout {:display-name "User"} {:display-name "Source"})
                           (lib.tu.notebook/add-breakout {:display-name "Product"} {:display-name "Category"})
                           lib/append-stage)
            count-col  (lib.tu.notebook/find-col-with-spec
                        with-stage
                        (lib/aggregable-columns with-stage nil)
                        {:is-main-group true}
                        {:display-name "Count"})
            ;; Stage 2: re-aggregate the previous stage's count, pivot on source × category.
            query      (-> with-stage
                           (lib/aggregate (lib/sum count-col))
                           (lib.tu.notebook/add-breakout {:is-main-group true} {:display-name "User → Source"})
                           (lib.tu.notebook/add-breakout {:is-main-group true} {:display-name "Product → Category"})
                           (merge {:pivot-rows [0] :pivot-cols [1]}))]
        (is (=? {:status :completed}
                (qp.pivot/run-pivot-query query)))))))

(deftest ^:parallel pivot-with-remapped-breakout-end-to-end-test
  (testing "Pivot queries with FK-remapped breakout columns return remapped values in detail rows (#46919)"
    (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
      (let [mp     (-> (mt/metadata-provider)
                       (lib.tu/remap-metadata-provider (mt/id :orders :product_id)
                                                       (mt/id :products :title)))
            orders (lib.metadata/table mp (mt/id :orders))
            ;; Use `count` (integer) rather than `sum(total)` so parity comparison isn't perturbed by float
            ;; summation order differences between the multi-query and native paths.
            query  (-> (lib/query mp orders)
                       (lib/aggregate (lib/count))
                       (lib/breakout (lib.metadata/field mp (mt/id :orders :product_id)))
                       (merge {:pivot-rows [0] :pivot-cols []}))
            result (qp.pivot/run-pivot-query query)
            rows   (mt/rows result)]
        (is (=? {:status :completed} result))
        (testing "detail rows expose remapped title strings (not raw product_id integers)"
          ;; row layout: [title, product_id, pivot-grouping, count]
          (let [first-detail (first (filter #(zero? (nth % 2)) rows))]
            (is (string? (first first-detail))
                (str "first detail row: " (pr-str first-detail)))))))))

(deftest pivot-query-without-last-stage-breakouts-has-no-pivot-grouping-column-test
  (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
    (testing "pivot query whose last stage only filters aggregated previous stage does not return pivot-grouping (#79651)"
      (let [mp        (mt/metadata-provider)
            query     (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                          (lib/aggregate (lib/count))
                          (lib/breakout (lib.metadata/field mp (mt/id :orders :user_id)))
                          (lib/breakout (lib.metadata/field mp (mt/id :orders :product_id)))
                          lib/append-stage)
            count-col (m/find-first #(= (:name %) "count") (lib/filterable-columns query))
            query     (lib/filter query (lib/> count-col 0))]
        (doseq [native? [false true]]
          (testing (str "use-native-pivot-tables = " native?)
            (mt/with-temporary-setting-values [use-native-pivot-tables native?]
              (let [result (qp.pivot/run-pivot-query (qp.core/userland-query (assoc query :pivot-rows [] :pivot-cols [])))]
                (is (= :completed (:status result)))
                (is (not (some #{"pivot-grouping"} (map :name (mt/cols result)))))))))))))

(deftest pivot-query-with-only-aggregations-keeps-pivot-grouping-column-test
  (mt/test-drivers (qp.pivot.test-util/applicable-drivers)
    (testing "multi-query pivot of aggregation-only query keeps pivot-grouping as its first column"
      (qp.pivot.test-util/with-multi-query-pivot!
        (let [mp     (mt/metadata-provider)
              query  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                         (lib/aggregate (lib/count))
                         (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :total)))))
              result (qp.pivot/run-pivot-query (qp.core/userland-query (assoc query :pivot-rows [] :pivot-cols [])))]
          (is (= :completed (:status result)))
          (is (= ["pivot-grouping" "count" "sum"] (map :name (mt/cols result))))
          (is (= [0] (map first (mt/rows result)))))))))
