(ns ^:mb/driver-tests metabase.query-processor.pivot-test
  "Tests for pivot table actions for the query processor"
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.pivot-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.collections.models.collection :as collection]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.order-by :as lib.order-by]
   [metabase.lib.pivot :as lib.pivot]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.lib.util :as lib.util]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor :as qp.core]
   [metabase.query-processor.middleware.add-remaps :as qp.add-remaps]
   [metabase.query-processor.middleware.constraints :as qp.constraints]
   [metabase.query-processor.middleware.nest-for-pivot :as nest-for-pivot]
   [metabase.query-processor.middleware.normalize-query :as qp.middleware.normalize]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.pivot.common :as pivot.common]
   [metabase.query-processor.pivot.test-util :as qp.pivot.test-util]
   [metabase.query-processor.settings :as qp.settings]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(deftest ^:parallel powerset-test
  (is (= [[]]
         (#'pivot.common/powerset [])))
  (is (= [[0] []]
         (#'pivot.common/powerset [0])))
  (is (= [[0 1] [1] [0] []]
         (#'pivot.common/powerset [0 1])))
  (is (= [[0 1 2] [1 2] [0 2] [2] [0 1] [1] [0] []]
         (#'pivot.common/powerset [0 1 2]))))

(deftest ^:parallel breakout-combinations-test
  (testing "Should return the combos that Paul specified in (#14329)"
    (is (= [[0 1 2]
            [0 1]
            [0]
            []]
           (#'pivot.common/breakout-combinations 3 [0 1 2] [] true true)))))

(deftest ^:parallel breakout-combinations-test-2
  (testing "Should return the combos that Paul specified in (#14329)"
    (is (= (sort-by
            (partial pivot.common/group-bitmask 4)
            [;; primary data
             [0 1 2 3]
             ;; subtotal rows
             [0     3]
             [0 1   3]
             ;; row totals
             [0 1 2]
             ;; subtotal rows within "row totals"
             [0]
             [0 1]
             ;; "grand totals" row
             [3]
             ;; bottom right corner
             []])
           (#'pivot.common/breakout-combinations 4 [0 1 2] [3] true true)))))

(deftest ^:parallel breakout-combinations-test-3
  (testing "Should return the combos that Paul specified in (#14329)"
    (testing "If pivot-rows and pivot-cols aren't specified, then just return the powerset"
      (is (= [[0 1 2]
              [1 2]
              [0   2]
              [2]
              [0 1]
              [1]
              [0]
              []]
             (#'pivot.common/breakout-combinations 3 [] [] true true))))))

(deftest ^:parallel breakout-combinations-test-row-totals-disabled
  (testing "Should return the correct combos when row totals are disabled but column totals are enabled"
    (is (= [[0 1] [0]]
           (#'pivot.common/breakout-combinations 2 [1] [0] false true)))))

(deftest ^:parallel breakout-combinations-test-col-totals-disabled
  (testing "Should return the correct combos when column totals are disabled but row totals are enabled"
    (is (= [[0 1] [1]]
           (#'pivot.common/breakout-combinations 2 [1] [0] true false)))))

(deftest ^:parallel breakout-combinations-test-row-col-totals-disabled
  (testing "Should return only the main query when both row and column totals are disabled"
    (is (= [[0 1]]
           (#'pivot.common/breakout-combinations 2 [1] [0] false false)))))

(deftest ^:parallel breakout-combinations-test-4
  (testing "The breakouts are sorted ascending."
    (is (= [[0 1 2] [1 2] [2] [0 1] [1] []]
           (#'pivot.common/breakout-combinations 3 [1 0] [2] true true)))))

(deftest ^:parallel validate-pivot-rows-cols-test
  (testing "Should throw an Exception if you pass in invalid pivot-rows"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid pivot-rows: specified breakout at index 3, but we only have 3 breakouts"
         (#'pivot.common/breakout-combinations 3 [0 1 2 3] [] true true))))
  (testing "Should throw an Exception if you pass in invalid pivot-cols"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid pivot-cols: specified breakout at index 3, but we only have 3 breakouts"
         (#'pivot.common/breakout-combinations 3 [] [0 1 2 3] true true))))
  (testing "Should throw an Exception if pivot-rows or pivot-cols contain duplicates"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid pivot-rows: duplicate breakout indices"
         (#'pivot.common/breakout-combinations 3 [0 0 1] [] true true)))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid pivot-cols: duplicate breakout indices"
         (#'pivot.common/breakout-combinations 3 [] [1 1] true true))))
  (testing "Should throw an Exception if pivot-rows and pivot-cols overlap"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"pivot-rows and pivot-cols must not overlap"
         (#'pivot.common/breakout-combinations 3 [0 1] [1 2] true true)))))

(deftest ^:parallel breakout-combinations-powerset-cap-test
  (let [max-breakouts @#'pivot.common/max-powerset-breakouts]
    (testing "the powerset fallback is allowed up to the cap"
      (is (= (long (Math/pow 2 max-breakouts))
             (count (#'pivot.common/breakout-combinations max-breakouts [] [] true true)))))
    (testing "the powerset fallback is rejected past the cap, before any combinations are enumerated"
      (doseq [num-breakouts [(inc max-breakouts) 30 62]]
        (is (=? {:type          :invalid-query
                 :num-breakouts num-breakouts}
                (try
                  (#'pivot.common/breakout-combinations num-breakouts [] [] true true)
                  nil
                  (catch ExceptionInfo e
                    (ex-data e)))))))
    (testing "explicit pivot-rows/pivot-cols only produce a linear number of combinations, so they are not capped"
      (is (= 60
             (count (#'pivot.common/breakout-combinations 30 (range 29) [29] true true)))))))

(defn- many-breakouts-query
  "A query against `checkins` with `n` distinct breakouts (the date bucketed by different temporal units)."
  [n]
  (let [mp    (mt/metadata-provider)
        units [:day :week :month :quarter :year :day-of-week :day-of-month :day-of-year
               :week-of-year :month-of-year :quarter-of-year]
        date  (lib.metadata/field mp (mt/id :checkins :date))
        query (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                  (lib/aggregate (lib/count)))
        cols  (concat (map #(lib/with-temporal-bucket date %) units)
                      (map #(lib.metadata/field mp (mt/id :checkins %)) [:id :user_id :venue_id]))]
    (assert (<= n (count cols)))
    (reduce lib/breakout query (take n cols))))

(deftest powerset-breakout-cap-run-pivot-query-test
  (testing "a pivot query with no pivot rows/cols and too many breakouts fails as an invalid query instead of
           enumerating every breakout combination"
    (let [query (qp.core/userland-query (many-breakouts-query (inc @#'pivot.common/max-powerset-breakouts)))]
      (doseq [native? [false true]]
        (testing (str "use-native-pivot-tables = " native?)
          (mt/with-temporary-setting-values [use-native-pivot-tables native?]
            (qp.pivot.test-util/without-pivot-parity-check
             (is (=? {:status     :failed
                      :error      #"Too many breakouts.*"
                      :error_type :invalid-query}
                     (qp.pivot/run-pivot-query query))))))))))

;; TODO -- we should require these columns to be distinct as well (I think?)
;; TODO -- require all numbers to be positive
;; TODO -- can you specify something in both pivot-rows and pivot-cols?

(defn- test-query []
  (mt/dataset test-data
    (merge (mt/mbql-query orders
             {:aggregation  [[:count]]
              :breakout     [$product_id->products.category
                             $user_id->people.source
                             !year.created_at]
              :filter       [:and
                             [:= $user_id->people.source "Facebook" "Google"]
                             [:= $product_id->products.category "Doohickey" "Gizmo"]
                             [:time-interval $created_at (- 2019 (t/as (t/local-date) :year)) :year {}]]})
           {:pivot-rows [0 1 2]
            :pivot-cols []})))

(deftest ^:parallel allow-snake-case-test
  (testing "make sure the stuff works with either normal lisp-case keys or snake_case"
    (is (= (mt/rows (qp.pivot/run-pivot-query (test-query)))
           (mt/rows (qp.pivot/run-pivot-query (set/rename-keys (test-query)
                                                               {:pivot-rows :pivot_rows, :pivot-cols :pivot_cols})))))))

(deftest ^:parallel error-generating-pivot-queries-test
  (testing "An error thrown while generating the pivot sub-queries, i.e. before the QP proper (and its error-handling middleware) runs"
    ;; the native path silently drops out-of-range pivot indexes rather than throwing, so parity would disagree here
    (qp.pivot.test-util/without-pivot-parity-check
     (let [query (assoc (test-query) :pivot-rows [0 1 2 3])]
       (testing "is thrown as-is for a non-userland query"
         (is (thrown-with-msg?
              clojure.lang.ExceptionInfo
              #"Error generating pivot queries"
              (qp.pivot/run-pivot-query query))))
       (testing "is returned in the usual formatted error shape for a userland query, like any other QP error"
         (doseq [userland-query [(qp.core/userland-query query)
                                 (assoc query :info {:context :ad-hoc})]]
           (is (=? {:status     :failed
                    :error      #"Invalid pivot-rows: specified breakout at index 3, but we only have 3 breakouts"
                    :error_type :invalid-query
                    :json_query map?}
                   (qp.pivot/run-pivot-query userland-query)))))))))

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

(deftest ^:parallel pivot-options-test
  (testing "`pivot-options` correctly generates pivot-rows and pivot-cols from a card's viz settings"
    (let [query         (qp.pivot.test-util/pivot-query false)
          viz-settings  (:visualization_settings (qp.pivot.test-util/pivot-card))
          pivot-options {:pivot-rows [1 0], :pivot-cols [2] :pivot-measures nil :column-sort-order {}}]
      (let [actual-pivot-options (#'qp.pivot/pivot-options query viz-settings)]
        (is (= (assoc pivot-options :show-row-totals true :show-column-totals true)
               actual-pivot-options)))
      (are [num-breakouts expected] (= expected
                                       (#'pivot.common/breakout-combinations
                                        num-breakouts
                                        (:pivot-rows pivot-options)
                                        (:pivot-cols pivot-options)
                                        true
                                        true))
        3 [[0 1 2]   [1 2] [2] [0 1] [1] []]
        4 [[0 1 2 3] [1 2] [2] [0 1] [1] []]))))

(deftest ^:parallel ignore-bad-pivot-options-test
  (mt/dataset test-data
    (let [query         (mt/mbql-query products
                          {:breakout    [$category
                                         [:field
                                          (mt/id :products :created_at)
                                          {:base-type :type/DateTime, :temporal-unit :month}]]
                           :aggregation [[:count]]})
          viz-settings  {:pivot_table.column_split
                         {:rows    ["ID"]
                          :columns ["RATING"]}}
          pivot-options (#'qp.pivot/pivot-options query viz-settings)]
      (is (= {:pivot-rows [], :pivot-cols [] :pivot-measures nil :column-sort-order {},
              :show-row-totals true, :show-column-totals true}
             pivot-options))
      (is (= [[0 1] [1] [0] []]
             (#'pivot.common/breakout-combinations 2
                                                   (:pivot-rows pivot-options)
                                                   (:pivot-cols pivot-options)
                                                   (:show-row-totals pivot-options)
                                                   (:show-column-totals pivot-options)))))))

;;; ---- apply-pivot-viz-settings ----

(defn- two-breakout-query []
  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
      (lib/aggregate (lib/count))
      (lib/breakout (meta/field-metadata :orders :created-at))
      (lib/breakout (meta/field-metadata :orders :user-id))))

(defn- breakout-uuid [query i]
  (-> query lib/breakouts (nth i) lib.options/uuid))

(defn- pivot-of
  "Read the `:pivot` clause from the last stage of `query`."
  [query]
  (:pivot (lib.util/query-stage query -1)))

(deftest ^:parallel apply-pivot-viz-settings-column-name-test
  (testing "column-name viz-settings resolve to breakout :lib/uuid values"
    (let [q     (two-breakout-query)
          cols  (filter :lib/breakout? (lib/returned-columns q))
          viz   {:pivot_table.column_split {:rows    [(:name (first cols))]
                                            :columns [(:name (second cols))]}}]
      (is (= {:rows               [(breakout-uuid q 0)]
              :columns            [(breakout-uuid q 1)]
              :show-row-totals    true
              :show-column-totals true}
             (pivot-of (qp.pivot/apply-pivot-viz-settings q viz)))))))

(deftest ^:parallel apply-pivot-viz-settings-field-ref-test
  (testing "legacy field-ref viz-settings resolve to breakout :lib/uuid values"
    (let [q   (two-breakout-query)
          viz {:pivot_table.column_split {:rows    [[:field (meta/id :orders :created-at) nil]]
                                          :columns [[:field (meta/id :orders :user-id) nil]]}}]
      (is (= {:rows               [(breakout-uuid q 0)]
              :columns            [(breakout-uuid q 1)]
              :show-row-totals    true
              :show-column-totals true}
             (pivot-of (qp.pivot/apply-pivot-viz-settings q viz)))))))

(deftest ^:parallel apply-pivot-viz-settings-idempotent-test
  (testing "second invocation on the result yields the same query"
    (let [q     (two-breakout-query)
          cols  (filter :lib/breakout? (lib/returned-columns q))
          viz   {:pivot_table.column_split {:rows [(:name (first cols))] :columns []}}
          once  (qp.pivot/apply-pivot-viz-settings q viz)
          twice (qp.pivot/apply-pivot-viz-settings once viz)]
      (is (= once twice)))))

(deftest ^:parallel apply-pivot-viz-settings-noop-when-pivot-already-present-test
  (testing "if :pivot is already attached to the last stage, viz-settings are ignored"
    (let [q          (two-breakout-query)
          cols       (filter :lib/breakout? (lib/returned-columns q))
          existing   {:rows [(breakout-uuid q 0)] :columns [] :show-row-totals false :show-column-totals false}
          with-pivot (lib.util/update-query-stage q -1 assoc :pivot existing)
          viz        {:pivot_table.column_split {:rows    []
                                                 :columns [(:name (second cols))]}}
          out        (qp.pivot/apply-pivot-viz-settings with-pivot viz)]
      (is (= existing (:pivot (lib.util/query-stage out -1)))))))

(deftest ^:parallel apply-pivot-viz-settings-noop-when-viz-settings-missing-test
  (testing "no-op when viz-settings is nil or empty"
    (let [q (two-breakout-query)]
      (is (= q (qp.pivot/apply-pivot-viz-settings q nil)))
      (is (= q (qp.pivot/apply-pivot-viz-settings q {}))))))

(deftest ^:parallel apply-pivot-viz-settings-noop-when-no-refs-resolve-test
  (testing "if every ref fails to resolve, no :pivot is attached"
    (let [q   (two-breakout-query)
          viz {:pivot_table.column_split {:rows ["NOT_A_COLUMN"] :columns ["ALSO_NOT"]}}]
      (is (nil? (pivot-of (qp.pivot/apply-pivot-viz-settings q viz)))))))

(deftest ^:parallel apply-pivot-viz-settings-drops-unresolvable-refs-test
  (testing "unresolvable refs are silently dropped; resolvable ones survive"
    (let [q    (two-breakout-query)
          cols (filter :lib/breakout? (lib/returned-columns q))
          viz  {:pivot_table.column_split {:rows    [(:name (first cols)) "NOT_A_COLUMN"]
                                           :columns []}}]
      (is (= [(breakout-uuid q 0)]
             (-> q (qp.pivot/apply-pivot-viz-settings viz) pivot-of :rows))))))

(deftest ^:parallel apply-pivot-viz-settings-respects-totals-flags-test
  (testing "totals flags default to true when absent and preserve explicit false"
    (let [q       (two-breakout-query)
          name0   (:name (first (filter :lib/breakout? (lib/returned-columns q))))
          base-vs {:pivot_table.column_split {:rows [name0] :columns []}}]
      (testing "defaults"
        (is (=? {:show-row-totals true :show-column-totals true}
                (pivot-of (qp.pivot/apply-pivot-viz-settings q base-vs)))))
      (testing "explicit false (keyword keys)"
        (is (=? {:show-row-totals false :show-column-totals false}
                (pivot-of (qp.pivot/apply-pivot-viz-settings q
                                                             (assoc base-vs
                                                                    :pivot.show_row_totals    false
                                                                    :pivot.show_column_totals false))))))
      (testing "explicit false (string keys)"
        (is (=? {:show-row-totals false :show-column-totals false}
                (pivot-of (qp.pivot/apply-pivot-viz-settings q
                                                             (assoc base-vs
                                                                    "pivot.show_row_totals"    false
                                                                    "pivot.show_column_totals" false)))))))))

;;; ---- apply-legacy-pivot-keys ----

(defn- two-breakout-query-with-legacy-pivot-keys
  "Build the same two-breakout MBQL5 query as [[two-breakout-query]], then assoc legacy top-level pivot keys."
  [extra]
  (merge (two-breakout-query) extra))

(deftest ^:parallel apply-legacy-pivot-keys-kebab-case-test
  (testing "kebab-case legacy indices resolve to breakout :lib/uuid values"
    (let [q (two-breakout-query-with-legacy-pivot-keys {:pivot-rows [1] :pivot-cols [0]})]
      (is (=? {:rows               [(breakout-uuid q 1)]
               :columns            [(breakout-uuid q 0)]
               :show-row-totals    true
               :show-column-totals true}
              (pivot-of (qp.pivot/apply-legacy-pivot-keys q)))))))

(deftest ^:parallel apply-legacy-pivot-keys-snake-case-test
  (testing "snake_case legacy indices resolve to the same UUIDs"
    (let [q (two-breakout-query-with-legacy-pivot-keys {:pivot_rows [1] :pivot_cols [0]})]
      (is (=? {:rows    [(breakout-uuid q 1)]
               :columns [(breakout-uuid q 0)]}
              (pivot-of (qp.pivot/apply-legacy-pivot-keys q)))))))

(deftest ^:parallel apply-legacy-pivot-keys-totals-flags-test
  (testing "totals flags default to true and preserve explicit false (both shapes)"
    (let [q-defaults (two-breakout-query-with-legacy-pivot-keys {:pivot-rows [0]})
          q-kebab    (two-breakout-query-with-legacy-pivot-keys {:pivot-rows [0]
                                                                 :show-row-totals false :show-column-totals false})
          q-snake    (two-breakout-query-with-legacy-pivot-keys {:pivot-rows [0]
                                                                 :show_row_totals false :show_column_totals false})]
      (is (=? {:show-row-totals true  :show-column-totals true}  (pivot-of (qp.pivot/apply-legacy-pivot-keys q-defaults))))
      (is (=? {:show-row-totals false :show-column-totals false} (pivot-of (qp.pivot/apply-legacy-pivot-keys q-kebab))))
      (is (=? {:show-row-totals false :show-column-totals false} (pivot-of (qp.pivot/apply-legacy-pivot-keys q-snake)))))))

(deftest ^:parallel apply-legacy-pivot-keys-throws-on-out-of-range-indices-test
  (testing "an out-of-range :pivot-rows index throws :invalid-query"
    (let [q (two-breakout-query-with-legacy-pivot-keys {:pivot-rows [0 5] :pivot-cols [99]})]
      (is (thrown-with-msg? ExceptionInfo #"Invalid pivot-rows"
                            (qp.pivot/apply-legacy-pivot-keys q)))))
  (testing "an out-of-range :pivot-cols index throws :invalid-query"
    (let [q (two-breakout-query-with-legacy-pivot-keys {:pivot-cols [99]})]
      (is (thrown-with-msg? ExceptionInfo #"Invalid pivot-cols"
                            (qp.pivot/apply-legacy-pivot-keys q))))))

(deftest ^:parallel apply-legacy-pivot-keys-strips-all-legacy-keys-test
  (testing "all 10 legacy key variants are stripped, including :pivot-measures"
    (let [q   (two-breakout-query-with-legacy-pivot-keys {:pivot-rows [0] :pivot_rows [0]
                                                          :pivot-cols [1] :pivot_cols [1]
                                                          :pivot-measures [0] :pivot_measures [0]
                                                          :show-row-totals true :show_row_totals true
                                                          :show-column-totals true :show_column_totals true})
          out (qp.pivot/apply-legacy-pivot-keys q)]
      (doseq [k [:pivot-rows :pivot_rows :pivot-cols :pivot_cols
                 :pivot-measures :pivot_measures
                 :show-row-totals :show_row_totals
                 :show-column-totals :show_column_totals]]
        (testing (str "stripped: " k)
          (is (not (contains? out k))))))))

(deftest ^:parallel apply-legacy-pivot-keys-noop-when-pivot-already-present-test
  (testing "existing :pivot on the last stage is preserved; legacy keys still get stripped"
    (let [q        (two-breakout-query)
          existing {:rows [(breakout-uuid q 0)] :columns [] :show-row-totals false :show-column-totals false}
          input    (-> q
                       (lib.util/update-query-stage -1 assoc :pivot existing)
                       (assoc :pivot-rows [1] :pivot-cols [0]))
          output   (qp.pivot/apply-legacy-pivot-keys input)]
      (is (= existing (pivot-of output)))
      (is (not (contains? output :pivot-rows)))
      (is (not (contains? output :pivot-cols))))))

(deftest ^:parallel apply-legacy-pivot-keys-noop-when-no-legacy-keys-test
  (testing "no legacy keys → query passes through unchanged"
    (let [q (two-breakout-query)]
      (is (= q (qp.pivot/apply-legacy-pivot-keys q))))))

(defn- capture-first-query
  "Return `[p stub]` where `stub` is a `qp/process-query` replacement that delivers its first-received query to
  the promise `p` and returns a benign completed result."
  []
  (let [p    (promise)
        stub (fn [query _rff]
               (deliver p query)
               {:status :completed})]
    [p stub]))

(deftest ^:parallel candidate-must-not-invoke-callers-result-fn-test
  (testing (str "The experiment candidate must not invoke qp.pipeline/*result*. In production the caller binds "
                "*result* to a fn that finalizes and closes the streaming response; a second invocation from the "
                "candidate would try to close an already-closed Jackson generator.")
    (mt/dataset test-data
      (qp.store/with-metadata-provider (mt/id)
        (let [invocations (atom 0)
              counting-result-fn (fn [result]
                                   (swap! invocations inc)
                                   (qp.pipeline/default-result-handler result))]
          (binding [qp.pipeline/*result* counting-result-fn]
            (qp.pivot/run-pivot-query (qp.pivot.test-util/pivot-query)))
          (is (= 1 @invocations)))))))

(deftest ^:parallel sql-and-multi-pivot-paths-stash-same-pivot-options-test
  (testing "the two pivot paths stash the same [:middleware :pivot-options] on the query given to qp/process-query"
    (mt/dataset test-data
      (qp.store/with-metadata-provider (mt/id)
        (let [query                    (-> (qp.pivot.test-util/pivot-query)
                                           qp.middleware.normalize/normalize-preprocessing-middleware)
              [multi-p multi-stub]     (capture-first-query)
              [single-p single-stub]   (capture-first-query)]
          (mt/with-dynamic-fn-redefs [qp.core/process-query multi-stub]
            (#'qp.pivot/run-multi-query-pivot query nil))
          (mt/with-dynamic-fn-redefs [qp.core/process-query single-stub]
            (#'qp.pivot/run-single-query-pivot query nil))
          (is (some? (get-in @multi-p [:middleware :pivot-options])))
          (is (= (get-in @multi-p  [:middleware :pivot-options])
                 (get-in @single-p [:middleware :pivot-options]))))))))

(deftest ^:mb/driver-tests pivot-with-expression-referencing-breakout-e2e-test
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

(deftest ^:parallel pivot-with-fields-and-summary-in-same-stage-test
  (testing "Pivot completes when the summary stage also carries an explicit :fields clause (#81203)"
    (let [mp        (mt/metadata-provider)
          orders    (lib.metadata/table mp (mt/id :orders))
          created   (lib.metadata/field mp (mt/id :orders :created_at))
          product   (lib.metadata/field mp (mt/id :orders :product_id))
          total     (lib.metadata/field mp (mt/id :orders :total))
          ;; :fields carries a subset of stage-0 columns (what the notebook column picker leaves behind
          ;; when some columns are unselected); :aggregation + :breakout are added on the same stage.
          query     (-> (lib/query mp orders)
                        (lib/with-fields [created product total])
                        (lib/aggregate (lib/count))
                        (lib/breakout (lib/with-temporal-bucket created :month))
                        (lib/breakout product))
          bo-names  (mapv :name (filter :lib/breakout? (lib/returned-columns query)))
          count-nm  (:name (first (filter #(= (:lib/source %) :source/aggregations)
                                          (lib/returned-columns query))))
          viz       {:pivot_table.column_split {:rows    [(first bo-names)]
                                                :columns [(second bo-names)]
                                                :values  [count-nm]}}]
      (testing "sanity: the QP drops :fields on summary stages, so regular execution returns breakouts + agg"
        (is (=? {:status :completed
                 :data   {:cols [{:name (first bo-names)}
                                 {:name (second bo-names)}
                                 {:name count-nm}]}}
                (qp.core/process-query query))))
      (testing "pivot returns breakouts + pivot-grouping + aggregation"
        (is (=? {:status :completed
                 :data   {:cols [{:name (first bo-names)}
                                 {:name (second bo-names)}
                                 {:name "pivot-grouping"}
                                 {:name count-nm}]}}
                (qp.pivot/run-pivot-query (assoc query :info {:visualization-settings viz}))))))))

;;; ---- wrap-nested-field-breakouts ----

(def ^:private json-mock-metadata-provider
  "Mock metadata provider with a table whose first field is JSON-unfolded (i.e. has `:nfc-path`)."
  (lib.tu/mock-metadata-provider
   {:database (assoc meta/database :id 1)
    :tables   [(merge (meta/table-metadata :venues)
                      {:id 1 :db-id 1 :name "json_table" :schema nil})]
    :fields   [(merge (meta/field-metadata :venues :id)
                      {:id            1
                       :table-id      1
                       :name          "category"
                       :nfc-path      ["payload" "category"]
                       :base-type     :type/Text
                       :effective-type :type/Text
                       :database-type "text"})
               (merge (meta/field-metadata :venues :name)
                      {:id 2 :table-id 1 :name "region"})]}))

(def ^:private json-pivot-query
  "Single-stage MBQL5 pivot query against [[json-mock-metadata-provider]] with breakouts on the JSON field
  and the regular field and a `count` aggregation. Pivot rows := first breakout, columns := second."
  (let [json-col (lib.metadata/field json-mock-metadata-provider 1)
        reg-col  (lib.metadata/field json-mock-metadata-provider 2)
        base     (-> (lib/query json-mock-metadata-provider
                                (lib.metadata/table json-mock-metadata-provider 1))
                     (lib/breakout json-col)
                     (lib/breakout reg-col)
                     (lib/aggregate (lib/count)))
        bks      (lib/breakouts base)]
    (lib.util/update-query-stage base -1 assoc :pivot
                                 {:rows               [(lib.options/uuid (first bks))]
                                  :columns            [(lib.options/uuid (second bks))]
                                  :show-row-totals    true
                                  :show-column-totals true})))

(deftest ^:parallel wrap-nested-field-breakouts-noop-test
  (testing "queries with no nested-field breakouts are returned unchanged"
    (let [q (two-breakout-query)]
      (is (= q (nest-for-pivot/wrap-nested-field-breakouts q))))))

(deftest ^:parallel wrap-nested-field-breakouts-shape-test
  (let [wrapped (nest-for-pivot/wrap-nested-field-breakouts json-pivot-query)
        [og-json-bo og-region-bo] (lib/breakouts json-pivot-query)]
    (testing "the result has exactly two stages"
      (is (= 2 (lib/stage-count wrapped))))
    (testing "inner stage has the nested-field breakout moved to :expressions and is otherwise empty"
      (is (= [(-> og-json-bo
                  (lib.options/update-options assoc
                                              :lib/uuid (-> (lib/expressions wrapped 0) first lib.options/uuid)
                                              :lib/expression-name "__mb_pivot_nfc"))]
             (lib/expressions wrapped 0)))
      (is (empty? (lib/breakouts wrapped 0)))
      (is (empty? (lib/aggregations wrapped 0)))
      (is (empty? (lib/order-bys wrapped 0)))
      (is (nil? (:pivot (lib.util/query-stage wrapped 0)))))
    (testing "outer stage has the rewritten breakouts, original aggregations, and original :pivot"
      (is (= [[:field {:lib/uuid       (lib.options/uuid og-json-bo)
                       :base-type      :type/Text
                       :effective-type :type/Text}
               "__mb_pivot_nfc"]
              [:field {:lib/uuid       (lib.options/uuid og-region-bo)
                       :base-type      :type/Text
                       :effective-type :type/Text}
               "region"]]
             (lib/breakouts wrapped)))
      (is (= (lib/aggregations json-pivot-query)
             (lib/aggregations wrapped)))
      (is (= (:pivot (lib.util/query-stage json-pivot-query -1))
             (:pivot (lib.util/query-stage wrapped -1)))))))

(deftest ^:parallel wrap-nested-field-breakouts-with-expression-test
  (testing "wrap correctly handles a query that has a user-defined :expression referenced by an aggregation"
    (let [mp        lib.tu/metadata-provider-with-nfc-path
          pid-col   (lib.metadata/field mp (meta/id :orders :product-id))
          total-col (lib.metadata/field mp (meta/id :orders :total))
          q (as-> (lib/query mp (lib.metadata/table mp (meta/id :orders))) q
              (lib/expression q "doubled" (lib/* total-col 2))
              (lib/breakout q pid-col)
              (lib/aggregate q (lib/sum (lib/expression-ref q "doubled"))))
          bks (lib/breakouts q)
          pivot-q (lib.pivot/with-pivot q
                    {:rows               [(lib.options/uuid (first bks))]
                     :columns            []
                     :show-row-totals    true
                     :show-column-totals true})
          wrapped (nest-for-pivot/wrap-nested-field-breakouts pivot-q)
          agg (first (lib/aggregations wrapped))
          inner-arg (last agg)]
      (testing "the aggregation's argument should be a name-based :field ref to the inner stage's expression"
        (is (lib.util/field-clause? inner-arg))
        (is (= "doubled" (last inner-arg)))))))

(deftest ^:parallel nest-for-pivot-handles-remap-to-nested-field-test
  (testing "wrapping a pivot query where the remap *target* is itself a nested-field column preserves the
  remap pair on the outer stage. The query has no explicit nested-field breakout — the nested-field column
  only appears via add-remaps."
    (let [;; Override people.name to be a nested-field column AND remap orders.user-id to it.
          mp        (-> lib.tu/metadata-provider-with-nfc-path
                        (lib.tu/mock-metadata-provider
                         {:fields [(merge (meta/field-metadata :people :name)
                                          {:nfc-path       ["payload" "name"]
                                           :base-type      :type/Text
                                           :effective-type :type/Text
                                           :database-type  "text"})]})
                        (lib.tu/remap-metadata-provider (meta/id :orders :user-id)
                                                        (meta/id :people :name)))
          uid-col   (lib.metadata/field mp (meta/id :orders :user-id))
          q (-> (lib/query mp (lib.metadata/table mp (meta/id :orders)))
                (lib/breakout uid-col)
                (lib/aggregate (lib/count)))
          bks (lib/breakouts q)
          pivot-q (lib.pivot/with-pivot q
                    {:rows               [(lib.options/uuid (first bks))]
                     :columns            []
                     :show-row-totals    true
                     :show-column-totals true})
          with-remaps (qp.add-remaps/add-remapped-columns pivot-q)
          wrapped (nest-for-pivot/nest-for-pivot with-remaps)
          outer-breakouts (lib/breakouts wrapped)]
      (testing "two-stage shape with :pivot preserved"
        (is (= 2 (lib/stage-count wrapped)))
        (is (lib.pivot/has-pivot? wrapped)))
      (testing "the remap pair survives the wrap (the SQL compiler's remap-aware GROUPING-SETS logic still applies)"
        (is (some #(get (lib.options/options %)
                        :metabase.query-processor.middleware.add-remaps/new-field-dimension-id)
                  outer-breakouts))
        (is (some #(get (lib.options/options %)
                        :metabase.query-processor.middleware.add-remaps/original-field-dimension-id)
                  outer-breakouts))))))

(deftest ^:parallel nest-for-pivot-handles-remap-with-nested-field-breakout-test
  (testing "wrapping a pivot query that has both a nested-field breakout and a FK-remap-paired breakout
  preserves the remap pair on the outer stage (so the SQL compiler's remap-aware GROUPING-SETS logic still applies)"
    (let [mp        (-> lib.tu/metadata-provider-with-nfc-path
                        (lib.tu/remap-metadata-provider (meta/id :orders :user-id)
                                                        (meta/id :people :name)))
          pid-col   (lib.metadata/field mp (meta/id :orders :product-id)) ; JSON-unfolded
          uid-col   (lib.metadata/field mp (meta/id :orders :user-id))     ; remap-paired
          q (-> (lib/query mp (lib.metadata/table mp (meta/id :orders)))
                (lib/breakout pid-col)
                (lib/breakout uid-col)
                (lib/aggregate (lib/count)))
          bks (lib/breakouts q)
          pivot-q (lib.pivot/with-pivot q
                    {:rows               [(lib.options/uuid (first bks))]
                     :columns            [(lib.options/uuid (second bks))]
                     :show-row-totals    true
                     :show-column-totals true})
          with-remaps (qp.add-remaps/add-remapped-columns pivot-q)
          wrapped (nest-for-pivot/nest-for-pivot with-remaps)
          outer-breakouts (lib/breakouts wrapped)]
      (testing "two-stage shape with :pivot preserved on the outer stage"
        (is (= 2 (lib/stage-count wrapped)))
        (is (lib.pivot/has-pivot? wrapped)))
      (testing "the outer stage has a remap-paired breakout (one with the new-field-dimension-id key)"
        (is (some #(get (lib.options/options %)
                        :metabase.query-processor.middleware.add-remaps/new-field-dimension-id)
                  outer-breakouts))))))

(deftest ^:parallel wrap-nested-field-breakouts-aggregation-order-by-test
  (testing "an :aggregation order-by survives the wrap, since aggregation UUIDs are preserved on the outer stage"
    (let [mp        lib.tu/metadata-provider-with-nfc-path
          pid-col   (lib.metadata/field mp (meta/id :orders :product-id))
          q (as-> (lib/query mp (lib.metadata/table mp (meta/id :orders))) q
              (lib/breakout q pid-col)
              (lib/aggregate q (lib/count))
              (lib/order-by q (lib/aggregation-ref q 0) :desc))
          bks (lib/breakouts q)
          og-agg-uuid (lib.options/uuid (first (lib/aggregations q)))
          og-order-by (first (lib.order-by/order-bys q))
          pivot-q (lib.pivot/with-pivot q
                    {:rows               [(lib.options/uuid (first bks))]
                     :columns            []
                     :show-row-totals    true
                     :show-column-totals true})
          wrapped (nest-for-pivot/wrap-nested-field-breakouts pivot-q)
          [new-direction _new-opts new-agg-ref] (first (lib.order-by/order-bys wrapped))
          new-agg-uuid (lib.options/uuid (first (lib/aggregations wrapped)))
          [og-direction _og-opts og-agg-ref]    og-order-by]
      (testing "outer aggregation preserves the original aggregation's :lib/uuid"
        (is (= og-agg-uuid new-agg-uuid)))
      (testing "outer order-by has the original direction and points at the original aggregation"
        (is (= og-direction new-direction))
        (is (= og-agg-ref new-agg-ref))))))

(deftest ^:parallel wrap-nested-field-breakouts-breakout-order-by-test
  (testing "an order-by on a nested-field breakout sorts on the same outer column as the breakout (#60041)"
    (let [mp      lib.tu/metadata-provider-with-nfc-path
          q       (as-> (lib/query mp (lib.metadata/table mp (meta/id :orders))) q
                    (lib/breakout q (lib.metadata/field mp (meta/id :orders :product-id)))
                    (lib/aggregate q (lib/count))
                    (lib/order-by q (m/find-first :lib/breakout? (lib/orderable-columns q)) :desc))
          pivot-q (lib.pivot/with-pivot q
                    {:rows               [(lib.options/uuid (first (lib/breakouts q)))]
                     :columns            []
                     :show-row-totals    true
                     :show-column-totals true})
          wrapped (nest-for-pivot/wrap-nested-field-breakouts pivot-q)
          [[direction _opts expr]] (lib.order-by/order-bys wrapped)]
      (is (= :desc direction))
      (is (= (last (first (lib/breakouts wrapped)))
             (last expr))))))

(deftest ^:parallel remove-order-bys-outside-group-by-test
  (testing "order-bys on a breakout with its bucketing and on an aggregation stay, in order; the others go (#60041)"
    (let [mp         meta/metadata-provider
          created-at (lib.metadata/field mp (meta/id :orders :created-at))
          total      (lib.metadata/field mp (meta/id :orders :total))
          q          (as-> (lib/query mp (lib.metadata/table mp (meta/id :orders))) q
                       (lib/breakout q (lib/with-temporal-bucket created-at :year))
                       (lib/breakout q (lib/with-binning total {:strategy :num-bins, :num-bins 10}))
                       (lib/aggregate q (lib/count))
                       (lib/order-by q (lib/with-temporal-bucket created-at :month) :asc)
                       (lib/order-by q created-at :asc)
                       (lib/order-by q (lib/with-binning total {:strategy :num-bins, :num-bins 50}) :asc)
                       (lib/order-by q (lib/aggregation-ref q 0) :asc)
                       (reduce #(lib/order-by %1 %2 :desc) q (filter :lib/breakout? (lib/orderable-columns q))))
          kept       (lib.order-by/order-bys (nest-for-pivot/remove-order-bys-outside-group-by q))]
      (is (= [[:asc :aggregation nil nil]
              [:desc :field :year nil]
              [:desc :field nil 10]]
             (mapv (fn [[direction _opts [tag :as expr]]]
                     [direction tag (:unit (lib/temporal-bucket expr)) (:num-bins (lib/binning expr))])
                   kept))))))

(deftest ^:parallel wrap-nested-field-breakouts-with-join-test
  (testing "wrap correctly handles a query that joins another table and aggregates over a joined column"
    (let [mp        lib.tu/metadata-provider-with-nfc-path
          pid-col   (lib.metadata/field mp (meta/id :orders :product-id))
          state-col (lib.metadata/field mp (meta/id :people :state))
          total-col (lib.metadata/field mp (meta/id :orders :total))
          q (-> (lib/query mp (lib.metadata/table mp (meta/id :orders)))
                (lib/join (lib/join-clause
                           (lib.metadata/table mp (meta/id :people))
                           [(lib/= (lib.metadata/field mp (meta/id :orders :user-id))
                                   (lib.metadata/field mp (meta/id :people :id)))]))
                (lib/breakout pid-col)
                (lib/breakout state-col)
                (lib/aggregate (lib/sum total-col)))
          bks (lib/breakouts q)
          pivot-q (lib.pivot/with-pivot q
                    {:rows               [(lib.options/uuid (first bks))]
                     :columns            [(lib.options/uuid (second bks))]
                     :show-row-totals    true
                     :show-column-totals true})
          wrapped (nest-for-pivot/wrap-nested-field-breakouts pivot-q)]
      (testing "outer breakouts are name-based refs with no :join-alias"
        (doseq [bo (lib/breakouts wrapped)]
          (is (lib.util/field-clause? bo))
          (is (string? (last bo)))
          (is (not (contains? (lib.options/options bo) :join-alias)))))
      (testing "the aggregation's inner field ref is a name-based ref with no :join-alias"
        (let [agg (first (lib/aggregations wrapped))
              field-ref (last agg)]
          (is (lib.util/field-clause? field-ref))
          (is (string? (last field-ref)))
          (is (not (contains? (lib.options/options field-ref) :join-alias))))))))

(deftest ^:parallel nested-question-pivot-options-test
  (testing "#35025"
    (mt/dataset test-data
      (doseq [[message query] {"Query (incorrectly) uses :field ID refs in second stage"
                               (mt/mbql-query products
                                 {:source-query {:source-table $$products}
                                  :aggregation  [[:count]]
                                  :breakout     [$category !month.created_at]})

                               "Query uses nominal :field literal refs in second stage"
                               (mt/mbql-query products
                                 {:source-query {:source-table $$products}
                                  :aggregation  [[:count]]
                                  :breakout     [*category !month.*CREATED_AT/DateTime]})}]
        (testing message
          (testing "Sanity check: query should work in non-pivot mode"
            (is (=? {:status :completed}
                    (qp/process-query query))))
          (let [viz-settings  {:pivot_table.column_split
                               {:rows    ["CATEGORY"]
                                :columns ["CREATED_AT"]}}
                pivot-options (#'qp.pivot/pivot-options query viz-settings)]
            (is (= {:pivot-rows [0], :pivot-cols [1] :pivot-measures nil :column-sort-order {},
                    :show-row-totals true, :show-column-totals true}
                   pivot-options))
            (is (= [[0 1] [1] [0] []]
                   (#'pivot.common/breakout-combinations 2
                                                         (:pivot-rows pivot-options)
                                                         (:pivot-cols pivot-options)
                                                         (:show-row-totals pivot-options)
                                                         (:show-column-totals pivot-options))))
            (is (=? {:status    :completed
                     :row_count 156
                     :data {:cols [{:lib/desired-column-alias "CATEGORY"}
                                   {:lib/desired-column-alias "CREATED_AT"}
                                   {:lib/desired-column-alias "pivot-grouping"}
                                   {:lib/desired-column-alias "count"}]}}
                    (qp.pivot/run-pivot-query (assoc query :info {:visualization-settings viz-settings}))))))))))

(deftest ^:parallel nested-question-pivot-aggregation-names-test
  (testing "#43993"
    (mt/dataset
      test-data
      (testing "Column aliasing needs to work even with joins and across stages"
        (let [query        (mt/mbql-query
                             orders {:source-query {:source-table $$orders
                                                    :joins        [{:source-table $$people
                                                                    :alias        "People - User"
                                                                    :condition
                                                                    [:= $orders.user_id
                                                                     [:field %people.id {:join-alias "People - User"}]]}]
                                                    :aggregation  [[:sum $subtotal]]
                                                    :breakout     [!month.created_at
                                                                   [:field %people.id {:join-alias "People - User"}]]}
                                     :aggregation  [[:sum [:field "sum" {:base-type :type/Number}]]]
                                     :breakout     [[:field "ID" {:base-type :type/Number}]]})
              viz-settings {:pivot_table.column_split
                            {:columns ["ID"]}}]
          (testing "for a regular query"
            (is (=? {:status :completed}
                    (qp/process-query query))))
          (testing "and a pivot query"
            (is (=? {:status    :completed
                     :row_count 1747}
                    (-> query
                        (assoc :info {:visualization-settings viz-settings})
                        qp.pivot/run-pivot-query)))))))))

(deftest model-with-aggregations-nested-pivot-aggregation-names-test
  (testing "#43993"
    (let [model (mt/mbql-query orders
                  {:source-table $$orders
                   :joins        [{:source-table $$people
                                   :alias        "People - User"
                                   :condition
                                   [:= $orders.user_id
                                    [:field %people.id {:join-alias "People - User"}]]}]
                   :aggregation  [[:sum $subtotal]]
                   :breakout     [!month.created_at
                                  [:field %people.id {:join-alias "People - User"}]]})
          mp    (lib.tu/mock-metadata-provider
                 (mt/metadata-provider)
                 {:cards [{:id 1, :dataset-query model, :type :model}]})]
      (testing "Column aliasing needs to work even with aggregations over a model"
        (let [query        (lib/query
                            mp
                            (mt/mbql-query
                              orders {:source-table "card__1"
                                      :aggregation  [[:sum [:field "sum" {:base-type :type/Number}]]]
                                      :breakout     [[:field "ID" {:base-type :type/Number}]]}))
              viz-settings {:pivot_table.column_split
                            {:columns ["ID"]}}]
          (testing "for a regular query"
            (is (=? {:status :completed}
                    (qp/process-query query))))
          (testing "and a pivot query"
            (is (=? {:status    :completed
                     :row_count 1747}
                    (-> query
                        (assoc :info {:visualization-settings viz-settings})
                        qp.pivot/run-pivot-query)))))))))

(deftest ^:parallel nested-models-with-expressions-pivot-breakout-names-test
  (testing "#43993 again - breakouts on an expression from the inner model should pass"
    (qp.store/with-metadata-provider (lib.tu/mock-metadata-provider
                                      (mt/metadata-provider)
                                      {:cards [{:id            1
                                                :type          :model
                                                :name          "Model A"
                                                :dataset-query (mt/mbql-query products
                                                                 {:source-table $$products
                                                                  :expressions  {"Rating Bucket" [:floor $products.rating]}})}
                                               {:id            2
                                                :type          :model
                                                :dataset-query (mt/mbql-query orders
                                                                 {:source-table $$orders
                                                                  :joins        [{:source-table "card__1"
                                                                                  :alias        "model A - Product"
                                                                                  :fields       :all
                                                                                  :condition    [:=
                                                                                                 $orders.product_id
                                                                                                 [:field %products.id
                                                                                                  {:join-alias "model A - Product"}]]}]})}]})
      (testing "Column aliasing works when joining an expression in an inner model"
        (let [query        (mt/mbql-query
                             orders {:source-table "card__2"
                                     :aggregation  [[:sum [:field "SUBTOTAL" {:base-type :type/Number}]]]
                                     :breakout     [[:field "Rating Bucket" {:base-type  :type/Number
                                                                             :join-alias "model A - Product"}]]})
              viz-settings {:pivot_table.column_split
                            {:columns ["Rating Bucket"]}}]
          (testing "for a regular query"
            (is (=? {:status :completed}
                    (qp/process-query query))))
          (testing "and a pivot query"
            (is (=? {:status    :completed
                     :row_count 6}
                    (-> query
                        (assoc :info {:visualization-settings viz-settings})
                        qp.pivot/run-pivot-query)))))))))

(deftest ^:parallel dont-return-too-many-rows-test
  (testing "Make sure pivot queries don't return too many rows (#14329)"
    (let [results (qp.pivot/run-pivot-query (test-query))
          rows    (mt/rows results)]
      (is (= ["Product → Category"
              "User → Source"
              "Created At: Year"
              "pivot-grouping"
              "Count"]
             (map :display_name (mt/cols results))))
      (is (apply distinct? rows))
      (is (= [["Doohickey" "Facebook" "2019-01-01T00:00:00Z" 0  263]
              ["Doohickey" "Facebook" "2020-01-01T00:00:00Z" 0  89]
              ["Doohickey" "Google"   "2019-01-01T00:00:00Z" 0  276]
              ["Doohickey" "Google"   "2020-01-01T00:00:00Z" 0  100]
              ["Gizmo"     "Facebook" "2019-01-01T00:00:00Z" 0  361]
              ["Gizmo"     "Facebook" "2020-01-01T00:00:00Z" 0  113]
              ["Gizmo"     "Google"   "2019-01-01T00:00:00Z" 0  325]
              ["Gizmo"     "Google"   "2020-01-01T00:00:00Z" 0  101]
              ["Doohickey" "Facebook" nil                    4  352]
              ["Doohickey" "Google"   nil                    4  376]
              ["Gizmo"     "Facebook" nil                    4  474]
              ["Gizmo"     "Google"   nil                    4  426]
              ["Doohickey" nil        nil                    6  728]
              ["Gizmo"     nil        nil                    6  900]
              [nil         nil        nil                    7  1628]]
             rows)))))

(defn- distinct-values [table col]
  (->> (mt/rows
        (mt/dataset test-data
          (qp/process-query
           (mt/mbql-query nil
             {:source-table (mt/id table)
              :breakout     [[:field (mt/id table col) nil]]}))))
       (map first)
       set))

(deftest ^:parallel return-correct-columns-test
  (let [results (qp.pivot/run-pivot-query (qp.pivot.test-util/pivot-query))
        rows    (mt/rows results)]
    (testing "Columns should come back in the expected order"
      (is (= ["User → State"
              "User → Source"
              "Product → Category"
              "pivot-grouping"
              "Count"
              "Sum of Quantity"]
             (map :display_name (mt/cols results)))))
    (testing "Rows should have the correct shape"
      (let [Row [:cat
                 ;; state
                 [:maybe (into [:enum] (distinct-values :people :state))]
                 ;; source
                 [:maybe (into [:enum] (distinct-values :people :source))]
                 ;; category
                 [:maybe (into [:enum] (distinct-values :products :category))]
                 ;; pivot group bitmask
                 [:enum 0 1 3 4 5 7]
                 ;; count
                 :int
                 ;; sum
                 :int]]
        (is (pos? (count rows)))
        ;; check each row, but fail fast if the shapes are wrong.
        (is (=? {:status :success}
                (reduce
                 (let [validator (mr/validator Row)]
                   (fn [_ row]
                     (testing (pr-str row)
                       (if (validator row)
                         {:status :success}
                         (reduced {:status :fail, :bad-row row})))))
                 nil
                 rows))
            "all rows match the Row schema above")))))

(deftest ^:parallel allow-other-rfs-test
  (letfn [(rff [_]
            (fn
              ([] 0)
              ([acc] acc)
              ([acc _] (inc acc))))]
    (is (= (count (mt/rows (qp.pivot/run-pivot-query (qp.pivot.test-util/pivot-query))))
           (qp.pivot/run-pivot-query (qp.pivot.test-util/pivot-query) rff)))))

(deftest ^:parallel parameters-query-test
  (mt/dataset test-data
    (is (=? {:status    :completed
             :row_count 137}
            (qp.pivot/run-pivot-query (qp.pivot.test-util/parameters-query))))))

(defn- clean-pivot-results [results]
  (let [no-uuid #(dissoc % :lib/source_uuid)]
    (-> results
        (dissoc :running_time :started_at :json_query)
        (m/dissoc-in [:data :results_metadata :checksum])
        (m/dissoc-in [:data :native_form])
        (update-in [:data :cols] #(mapv no-uuid %)))))

(deftest ^:parallel pivots-should-not-return-expressions-test
  (mt/dataset test-data
    (let [query (assoc (mt/mbql-query orders
                         {:aggregation [[:count]]
                          :breakout    [$user_id->people.source $product_id->products.category]})
                       :pivot-rows [0]
                       :pivot-cols [1])]
      (testing (str "Pivots should not return expression columns in the results if they are not explicitly included in "
                    "`:fields` (#14604)")
        (is (= (-> (qp.pivot/run-pivot-query query)
                   clean-pivot-results)
               (-> (qp.pivot/run-pivot-query (assoc-in query [:query :expressions] {"Don't include me pls" [:+ 1 1]}))
                   clean-pivot-results)))))))

(deftest ^:parallel pivots-should-not-return-expressions-test-2
  (mt/dataset test-data
    (let [query (->> (assoc (mt/mbql-query orders
                              {:aggregation [[:count]]
                               :breakout    [$user_id->people.source $product_id->products.category]})
                            :pivot-rows [0]
                            :pivot-cols [1])
                     (lib/query (mt/metadata-provider)))]
      (testing "If the expression is *explicitly* included in `:fields`, we still shouldn't see it"
        ;; In general, if an aggregation has :fields set, those are "if we ever remove this aggregation, we should use
        ;; these fields again", not "these fields should be added to the aggregation query".  As a result, if fields
        ;; are set here, we shouldn't see them.
        (let [results (qp.pivot/run-pivot-query (lib/expression query "test-expr" (lib/ltrim "wheeee")))]
          (is (= ["User → Source"
                  "Product → Category"
                  "pivot-grouping"
                  "Count"]
                 (map :display_name (mt/cols results))))
          (testing "expression value should get returned"
            (is (= ["Affiliate" "Doohickey" 0 783]
                   (mt/first-row results)))))))))

(deftest ^:parallel pivots-should-not-return-expressions-test-3
  (mt/dataset test-data
    (testing "We should still be able to use expressions inside the aggregations"
      (is (=? {:status :completed}
              (qp.pivot/run-pivot-query
               (mt/mbql-query orders
                 {:expressions {"Product Rating + 1" [:+ $product_id->products.rating 1]}
                  :aggregation [[:count]]
                  :breakout    [$user_id->people.source [:expression "Product Rating + 1"]]})))))))

(deftest ^:parallel pivot-with-case-with-literal-else-in-aggregation-test
  (testing "pivot runs when an aggregation wraps a :case with a literal else value (#84452)"
    (mt/dataset test-data
      (let [mp       (mt/metadata-provider)
            orders   (lib.metadata/table mp (mt/id :orders))
            total    (lib.metadata/field mp (mt/id :orders :total))
            quantity (lib.metadata/field mp (mt/id :orders :quantity))
            created  (lib.metadata/field mp (mt/id :orders :created_at))
            query    (-> (lib/query mp orders)
                         (lib/aggregate (lib/sum (lib/case [[(lib/> quantity 3) total]] 0)))
                         (lib/breakout (lib/with-temporal-bucket created :year))
                         (lib/breakout quantity))]
        (is (=? {:status :completed}
                (qp.pivot/run-pivot-query query)))))))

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

(deftest pivot-query-should-work-without-data-permissions-test
  (testing "Pivot queries should work if the current user only has permissions to view the Card -- no data perms (#14989)"
    (mt/dataset test-data
      (mt/with-temp-copy-of-db
        (let [query (mt/mbql-query orders
                      {:aggregation [[:count]]
                       :breakout    [$product_id->products.category $user_id->people.source]})]
          (mt/with-no-data-perms-for-all-users!
            (data-perms/set-table-permission! (perms-group/all-users) (data/id :orders) :perms/create-queries :no)
            (data-perms/set-database-permission! (perms-group/all-users) (data/id) :perms/view-data :unrestricted)
            (testing "User without perms shouldn't be able to run the query normally"
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"You do not have permissions to run this query"
                   (mt/with-test-user :rasta
                     (qp/process-query query)))))
            (testing "Should be able to run the query via a Card that All Users has perms for"
              ;; now save it as a Card in a Collection in Root Collection; All Users should be able to run because the
              ;; Collection inherits Root Collection perms when created
              ;;
              ;; allowing `with-temp` here since we need it to make a Collection
              (mt/with-model-cleanup [:model/Collection]
                (let [[collection] (collection/create-collections! [{:name "Test Collection"}])]
                  #_{:clj-kondo/ignore [:discouraged-var]}
                  (mt/with-temp [:model/Card       card {:collection_id (u/the-id collection), :dataset_query query}]
                    (is (=? {:status "completed"}
                            (mt/user-http-request :rasta :post 202 (format "card/%d/query" (u/the-id card)))))
                    (testing "... with the pivot-table endpoints"
                      (let [result (mt/user-http-request :rasta :post 202 (format "card/pivot/%d/query" (u/the-id card)))]
                        (is (=? {:status "completed"}
                                result))
                        (is (= [["Doohickey" "Affiliate" 0 783]
                                ["Doohickey" "Facebook" 0 816]
                                ["Doohickey" "Google" 0 844]
                                ["Doohickey" "Organic" 0 738]
                                ["Doohickey" "Twitter" 0 795]
                                ["Gadget" "Affiliate" 0 899]
                                ["Gadget" "Facebook" 0 1041]
                                ["Gadget" "Google" 0 971]
                                ["Gadget" "Organic" 0 1038]
                                ["Gadget" "Twitter" 0 990]
                                ["Gizmo" "Affiliate" 0 876]
                                ["Gizmo" "Facebook" 0 994]
                                ["Gizmo" "Google" 0 956]
                                ["Gizmo" "Organic" 0 972]
                                ["Gizmo" "Twitter" 0 986]
                                ["Widget" "Affiliate" 0 962]
                                ["Widget" "Facebook" 0 1055]
                                ["Widget" "Google" 0 1027]
                                ["Widget" "Organic" 0 1016]
                                ["Widget" "Twitter" 0 1001]
                                [nil "Affiliate" 1 3520]
                                [nil "Facebook" 1 3906]
                                [nil "Google" 1 3798]
                                [nil "Organic" 1 3764]
                                [nil "Twitter" 1 3772]
                                ["Doohickey" nil 2 3976]
                                ["Gadget" nil 2 4939]
                                ["Gizmo" nil 2 4784]
                                ["Widget" nil 2 5061]
                                [nil nil 3 18760]]
                               (mt/rows (qp.pivot/run-pivot-query query))
                               (mt/rows result)))))))))))))))

(deftest ^:parallel pivot-with-order-by-test
  (testing "Pivot queries should work if there is an `:order-by` clause (#17198)"
    (mt/dataset test-data
      (let [query (mt/mbql-query products
                    {:breakout    [$category]
                     :aggregation [[:count]]
                     :order-by    [[:asc $category]]})]
        (is (= [["Doohickey" 0 42]
                ["Gadget" 0 53]
                ["Gizmo" 0 51]
                ["Widget" 0 54]
                [nil 1 200]]
               (mt/rows
                (qp.pivot/run-pivot-query query))))))))

(deftest pivot-with-breakout-order-by-test
  (testing "Pivot queries keep the direction of an `:order-by` on a breakout (#60041)"
    (doseq [[flow single? drivers] [["multi-query" false (qp.pivot.test-util/applicable-drivers)]
                                    ["single-query" true (set/intersection
                                                          (qp.pivot.test-util/applicable-drivers)
                                                          (mt/normal-drivers-with-feature :native-pivot-tables))]]]
      (testing flow
        (mt/test-drivers drivers
          (qp.pivot.test-util/do-with-pivot-flow-pinned!
           single?
           (fn []
             (doseq [[direction sort-fn] [[:desc #(sort u/reverse-compare %)]
                                          [:asc  sort]]]
               (testing direction
                 (let [mp       (mt/metadata-provider)
                       year     (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :products :created_at)) :year)
                       query    (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                    (lib/aggregate (lib/count))
                                    (lib/breakout year)
                                    (lib/breakout (lib.metadata/field mp (mt/id :products :category)))
                                    (lib/order-by year direction))
                       rows     (mt/rows (qp.pivot/run-pivot-query query))
                       ;; row: year, category, pivot-grouping, count. Group 0 has both breakouts; group 2 only the year.
                       years-in (fn [group]
                                  (->> rows
                                       (filter #(== group (nth % 2)))
                                       (map first)
                                       distinct))]
                   (testing "premise: more than one year"
                     (is (< 1 (count (years-in 0)))))
                   (doseq [group [0 2]]
                     (testing (str "pivot-grouping " group)
                       (is (= (sort-fn (years-in group))
                              (years-in group)))))))))))))))

(def ^:private order-by-aggregation-expected-results
  ;; breakout 0: rating
  ;; breakout 1: year(created-at)
  ;;
  ;; rating, year(created-at), pivot-grouping, count
  [;; query 1 [0 1]: breakout on rating, year(created-at), pivot-grouping
   [1 "2020-01-01T00:00:00Z" 0 5]
   [2 "2020-01-01T00:00:00Z" 0 13]
   [3 "2020-01-01T00:00:00Z" 0 14]
   [1 "2019-01-01T00:00:00Z" 0 15]
   [3 "2019-01-01T00:00:00Z" 0 29]
   [2 "2019-01-01T00:00:00Z" 0 35]
   [5 "2020-01-01T00:00:00Z" 0 45]
   [4 "2020-01-01T00:00:00Z" 0 78]
   [5 "2019-01-01T00:00:00Z" 0 137]
   [4 "2019-01-01T00:00:00Z" 0 236]
   ;; query 2 [1]: breakout on year(created-at), pivot-grouping
   [nil "2020-01-01T00:00:00Z" 1 155]
   [nil "2019-01-01T00:00:00Z" 1 452]
   ;; query 3 [0]: breakout on rating, pivot grouping
   [1 nil 2 20]
   [3 nil 2 43]
   [2 nil 2 48]
   [5 nil 2 182]
   [4 nil 2 314]
   ;; query 4 []: breakout on pivot grouping
   [nil nil 3 607]])

(deftest ^:parallel pivot-with-order-by-aggregation-test
  (testing "Pivot queries should allow ordering by aggregation (#22872)"
    (mt/dataset test-data
      (let  [query (mt/mbql-query reviews
                     {:breakout    [$rating [:field (mt/id :reviews :created_at) {:temporal-unit :year}]]
                      :aggregation [[:count]]
                      :order-by    [[:asc [:aggregation 0 nil]]]
                      :filter      [:between $created_at "2019-01-01" "2021-01-01"]})]
        (mt/with-native-query-testing-context query
          (let [results (qp.pivot/run-pivot-query query)]
            (is (= ["Rating" "Created At: Year" "pivot-grouping" "Count"]
                   (map :display_name (mt/cols results))))
            (is (= order-by-aggregation-expected-results
                   (mt/rows results)))))))))

(deftest ^:parallel mbql-5-query-test
  (testing "Should be able to run a pivot query for an MBQL 5 query (#39024)"
    ;; this is literally the same query as [[pivot-with-order-by-aggregation-test]], just in Lib, so it should return
    ;; the same exact results.
    (let [metadata-provider  (mt/metadata-provider)
          reviews            (lib.metadata/table metadata-provider (mt/id :reviews))
          reviews-rating     (lib.metadata/field metadata-provider (mt/id :reviews :rating))
          reviews-created-at (lib.metadata/field metadata-provider (mt/id :reviews :created_at))
          query              (as-> (lib/query metadata-provider reviews) query
                               (lib/breakout query reviews-rating)
                               (lib/breakout query (lib/with-temporal-bucket reviews-created-at :year))
                               (lib/aggregate query (lib/count))
                               (lib/order-by query (lib/aggregation-ref query 0))
                               (lib/filter query (lib/between reviews-created-at "2019-01-01" "2021-01-01")))]
      (mt/with-native-query-testing-context query
        (is (= order-by-aggregation-expected-results
               (mt/rows
                (qp.pivot/run-pivot-query query))))))))

(deftest ^:parallel single-combo-ua-preserves-user-order-by-test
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
          (str "Expected counts DESC; got: " counts)))))

(deftest ^:parallel fe-friendly-legacy-field-refs-test
  (testing "field_refs in the result metadata should match the 'traditional' legacy shape the FE expects, or it will break"
    ;; (This is calculated by [[metabase.lib.metadata.result-metadata/super-broken-legacy-field-ref]])
    ;;
    ;; `e2e/test/scenarios/visualizations/tabular/pivot_tables.cy.spec.ts` will break if the `field_ref`s don't come
    ;; back in this EXACT shape =(, see [[metabase.query-processor.middleware.annotate/fe-friendly-legacy-ref]]
    ;;
    ;; `:limit 1` applies per subquery under multi-query but only once under the single-query paths, so row
    ;; counts legitimately diverge. This assertion only cares about column metadata, so restrict the parity
    ;; check accordingly.
    (qp.pivot.test-util/with-metadata-only-parity
      (let [query (merge
                   (mt/mbql-query orders
                     {:aggregation  [[:count]]
                      :breakout     [!year.created_at
                                     $product_id->products.category
                                     $user_id->people.source]
                      :limit        1})
                   {:pivot_rows [0 1 2]
                    :pivot_cols []})]
        (is (= (mt/$ids orders
                 [[:field %created_at {:temporal-unit :year}]
                  [:field %products.category {:source-field %product_id}]
                  [:field %people.source {:source-field %user_id}]
                  nil ; pivot-grouping does not have a field ref
                  [:aggregation 0]])
               (mapv :field_ref (mt/cols (qp.pivot/run-pivot-query query)))))))))

(deftest ^:parallel fe-friendly-legacy-field-refs-test-2
  (testing "field_refs in the result metadata should preserve :base-type if it was specified for some reason, otherwise FE will break"
    ;; `e2e/test/scenarios/visualizations/tabular/pivot_tables.cy.spec.ts` will break if the `field_ref`s don't come
    ;; back in this EXACT shape =(, see [[metabase.query-processor.middleware.annotate/fe-friendly-legacy-ref]]
    (let [query (merge (mt/mbql-query orders
                         {:aggregation  [[:count]]
                          :breakout     [[:field
                                          (mt/id :products :category)
                                          {:source-field (mt/id :orders :product_id)
                                           :base-type    :type/Text}]
                                         [:field
                                          (mt/id :people :source)
                                          {:source-field (data/id :orders :user_id)
                                           :base-type    :type/Text}]]})
                       {:pivot_rows [0 1]
                        :pivot_cols []})]
      (is (= (mt/$ids orders
               [[:field %products.category {:source-field %product_id}]
                [:field %people.source {:source-field %user_id}]
                nil ; pivot-grouping doesn't have a field ref.
                [:aggregation 0]])
             (mapv :field_ref (mt/cols (qp.pivot/run-pivot-query query))))))))

(deftest ^:parallel pivoting-same-name-breakouts-test
  (testing "Column names are deduplicated, therefore same `:name` cols are not missing from the results (#52769)"
    (let [mp meta/metadata-provider
          query (as-> (lib/query mp (meta/table-metadata :orders)) $
                  (lib/aggregate $ (lib/count))
                  (lib/breakout $ (meta/field-metadata :orders :id))
                  (lib/breakout $ (some (fn [{:keys [name lib/source] :as col}]
                                          (when (and (= name "ID") (= source :source/implicitly-joinable))
                                            col))
                                        (lib/breakoutable-columns $))))
          viz-settings {:column_settings {}
                        :pivot_table.column_split {:rows ["ID" "ID_2"], :columns [], :values ["count"]}
                        :pivot_table.collapsed_rows {:value [], :rows ["ID" "ID_2"]}
                        :pivot.show_row_totals true
                        :pivot.show_column_totals true
                        :pivot_table.column_widths {:leftHeaderWidths [80 99]
                                                    :totalLeftHeaderWidths 179
                                                    :valueHeaderWidths {}}
                        :table.column_formatting []
                        :table.columns nil}]
      ;; Without deduplication, :pivot-rows' value would be just [0].
      (is (= {:pivot-rows [0 1], :pivot-cols nil, :pivot-measures [2],
              :show-row-totals true, :show-column-totals true}
             (#'qp.pivot/column-name-pivot-options query viz-settings))))))

(deftest ^:parallel horrible-pivot-test
  (testing "#63261"
    ;; this pivot is so horrible, it takes like 12 seconds to preprocess with all the Malli schema checks. We don't have
    ;; all day, just disable the checks for this one test.
    (mu/disable-enforcement
      (let [mp    (-> (mt/metadata-provider)
                      (as-> $mp (lib.tu/mock-metadata-provider
                                 $mp
                                 {:cards [{:id            1
                                           :name          "Q1: Orders + People"
                                           :dataset-query (-> (lib/query $mp (lib.metadata/table $mp (mt/id :orders)))
                                                              (lib/join (lib.metadata/table $mp (mt/id :people)))
                                                              (lib/order-by (lib.metadata/field $mp (mt/id :orders :id)))
                                                              (lib/limit 3))}]}))
                      (as-> $mp (lib.tu/mock-metadata-provider
                                 $mp
                                 (let [query (-> (lib/query $mp (lib.metadata/table $mp (mt/id :products)))
                                                 (lib/join (lib.metadata/card $mp 1))
                                                 (lib/limit 3))]
                                   {:cards [{:id            2
                                             :name          "Nested: Products + Q1: Orders + People"
                                             :dataset-query query}]}))))
            query (-> (lib/query mp (lib.metadata/card mp 2))
                      (lib/aggregate (lib/count))
                      (as-> $query (lib/breakout $query (lib.tu.notebook/find-col-with-spec
                                                         $query
                                                         (lib/breakoutable-columns $query)
                                                         {:display-name "Nested: Products + Q1: Orders + People"}
                                                         ;; not sure this is the right column?
                                                         {:display-name "Q1: Orders + People → Name"})))
                      (lib/limit 3))]
        (is (= [[nil 0 3]
                [nil 1 3]]
               (mt/rows
                (qp.pivot/run-pivot-query query))))))))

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
