(ns metabase.lib.filtered-aggregations-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.set :as set]
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.hierarchy :as lib.hierarchy]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema.aggregation :as lib.schema.aggregation]
   [metabase.lib.test-metadata :as meta]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(defn- condition
  "A condition on orders, built anew each time so that no two uses share UUIDs."
  []
  (lib/> (meta/field-metadata :orders :quantity) 5))

(def ^:private condition-pattern
  [:> {} [:field {} (meta/id :orders :quantity)] 5])

(def ^:private total-pattern
  [:field {} (meta/id :orders :total)])

(defn- case-pattern
  "What [[condition]] looks like once it is pushed into an aggregation of `expr`."
  [expr]
  [:case {} [[condition-pattern expr]]])

(defn- filter-aggregation-examples
  "For each aggregation clause that [[lib/filter-aggregation]] takes: one such aggregation, and what it is once
  [[condition]] is pushed into it."
  []
  (let [total         (meta/field-metadata :orders :total)
        cheap         #(lib/< total 100)
        both-pattern  [:and {} [:< {} total-pattern 100] condition-pattern]
        total-example (fn [tag aggregation-fn]
                        [(aggregation-fn total) [tag {} (case-pattern total-pattern)]])]
    {:avg            (total-example :avg lib/avg)
     :count          [(lib/count) [:count {} (case-pattern 1)]]
     :count-where    [(lib/count-where (cheap)) [:count-where {} both-pattern]]
     :cum-count      [(lib/cum-count) [:cum-count {} (case-pattern 1)]]
     :cum-sum        (total-example :cum-sum lib/cum-sum)
     :distinct       (total-example :distinct lib/distinct)
     :distinct-where [(lib/distinct-where total (cheap)) [:distinct-where {} total-pattern both-pattern]]
     :max            (total-example :max lib/max)
     :median         (total-example :median lib/median)
     :min            (total-example :min lib/min)
     :offset         [(lib/offset (lib/sum total) -1) [:offset {} [:sum {} (case-pattern total-pattern)] -1]]
     :percentile     [(lib/percentile total 0.9) [:percentile {} (case-pattern total-pattern) 0.9]]
     :share          [(lib/share (cheap)) [:/ {}
                                           [:count-where {} both-pattern]
                                           [:count-where {} condition-pattern]]]
     :stddev         (total-example :stddev lib/stddev)
     :sum            (total-example :sum lib/sum)
     :sum-where      [(lib/sum-where total (cheap)) [:sum-where {} total-pattern both-pattern]]
     :var            (total-example :var lib/var)}))

(def ^:private aggregations-replaced-first
  "Aggregation clauses that have to be replaced before a condition is pushed into anything."
  #{:aggregation :filtered :measure :metric})

(deftest ^:parallel filter-aggregation-test
  (doseq [[tag [aggregation expected]] (filter-aggregation-examples)]
    (testing tag
      (is (=? expected
              (lib/filter-aggregation aggregation (condition)))))))

(deftest ^:parallel filter-aggregation-covers-every-aggregation-clause-test
  (testing "An aggregation clause needs a rule in filter-aggregation and an example here, or it could lose its filter"
    (is (= (set/difference (descendants @lib.hierarchy/hierarchy ::lib.schema.aggregation/aggregation-clause-tag)
                           aggregations-replaced-first)
           (set (keys (filter-aggregation-examples)))))))

(deftest ^:parallel filter-aggregation-count-of-column-test
  (testing "A count of a column keeps its column, so it still skips the NULLs of the column"
    (doseq [[tag count-fn] {:count lib/count, :cum-count lib/cum-count}]
      (testing tag
        (is (=? [tag {} (case-pattern total-pattern)]
                (lib/filter-aggregation (count-fn (meta/field-metadata :orders :total)) (condition))))))))

(deftest ^:parallel filter-aggregation-arithmetic-test
  (testing "The condition goes into every aggregation of an expression"
    (let [total    (meta/field-metadata :orders :total)
          filtered (lib/filter-aggregation (lib// (lib/sum total) (lib/+ (lib/count) 1)) (condition))
          uuids    #(keep :lib/uuid (tree-seq coll? seq %))]
      (is (=? [:/ {}
               [:sum {} (case-pattern total-pattern)]
               [:+ {} [:count {} (case-pattern 1)] 1]]
              filtered))
      (testing "and each copy of it has UUIDs of its own"
        (is (apply distinct? (uuids filtered)))
        (testing "also the copy in the second count of each :share"
          (let [cheap #(lib/< total 100)]
            (is (apply distinct? (uuids (lib/filter-aggregation (lib/+ (lib/share (cheap)) (lib/share (cheap)))
                                                                (condition)))))))))))

(deftest ^:parallel filter-aggregation-twice-test
  (testing "A second condition wraps the first, so a count stays a count (#88989)"
    (is (=? [:count {} [:case {} [[[:< {} total-pattern 100] (case-pattern 1)]]]]
            (-> (lib/count)
                (lib/filter-aggregation (condition))
                (lib/filter-aggregation (lib/< (meta/field-metadata :orders :total) 100)))))))

(deftest ^:parallel filter-aggregation-throws-for-a-clause-it-cannot-filter-test
  (let [options #(hash-map :lib/uuid (str (random-uuid)))]
    (doseq [[tag clause] {:aggregation [:aggregation (options) (str (random-uuid))]
                          :filtered    (lib/filtered (lib/count) (condition))
                          :measure     [:measure (options) 1]
                          :metric      [:metric (options) 1]}
            aggregation  [clause
                          (lib/+ (lib/count) clause)]]
      (testing (pr-str aggregation)
        (is (thrown-with-msg?
             #?(:clj Exception :cljs :default)
             (re-pattern (str "Cannot apply a filter to the aggregation " tag))
             (lib/filter-aggregation aggregation (condition))))))))

(defn- orders-query []
  (lib/query meta/metadata-provider (meta/table-metadata :orders)))

(defn- expanded-aggregations [query]
  (-> query lib/expand-filtered-aggregations (lib/aggregations 0)))

(deftest ^:parallel expand-filtered-aggregations-test
  (let [total  (meta/field-metadata :orders :total)
        clause (lib/filtered (lib/median total) (condition))]
    (testing "The expansion keeps the UUID of the clause, and its names"
      (is (=? [[:median
                {:lib/uuid     (lib.options/uuid clause)
                 :name         "median"
                 :display-name "Median of Total where Quantity is greater than 5"}
                (case-pattern total-pattern)]]
              (expanded-aggregations (lib/aggregate (orders-query) clause)))))
    (testing "A name given to the clause wins"
      (is (=? [[:median {:name "Big", :display-name "Big"} (case-pattern total-pattern)]]
              (expanded-aggregations (lib/aggregate (orders-query) (lib/with-expression-name clause "Big"))))))
    (testing "Inside an expression, the expansion has the display name of the clause, so the expression keeps its own"
      (let [query (lib/aggregate (orders-query) (lib/+ clause (lib/count)))]
        (is (=? [[:+ {}
                  [:median {:display-name "Median of Total where Quantity is greater than 5"}
                   (case-pattern total-pattern)]
                  [:count {}]]]
                (expanded-aggregations query)))
        (is (= (map :display-name (lib/returned-columns query))
               (map :display-name (lib/returned-columns (lib/expand-filtered-aggregations query)))))))
    (testing "A query with no :filtered clause is returned as it is"
      (let [query (lib/aggregate (orders-query) (lib/count))]
        (is (identical? query
                        (lib/expand-filtered-aggregations query)))))))

(deftest ^:parallel expand-nested-filtered-aggregations-test
  (testing "A :filtered clause inside another one is expanded first"
    (let [cheap #(lib/< (meta/field-metadata :orders :total) 100)]
      (is (=? [[:count
                {:name         "count"
                 :display-name "Count where Quantity is greater than 5 where Total is less than 100"}
                [:case {} [[[:< {} total-pattern 100] (case-pattern 1)]]]]]
              (expanded-aggregations
               (lib/aggregate (orders-query)
                              (lib/filtered (lib/filtered (lib/count) (condition)) (cheap)))))))))

(deftest ^:parallel expand-filtered-aggregations-in-every-stage-test
  (let [inner (-> (orders-query)
                  (lib/breakout (meta/field-metadata :orders :user-id))
                  (lib/aggregate (lib/filtered (lib/count) (condition))))]
    (testing "in a stage that is not the last one"
      (is (=? {:stages [{:aggregation [[:count {} (case-pattern 1)]]}
                        {}]}
              (lib/expand-filtered-aggregations (lib/append-stage inner)))))
    (testing "in the stages of a join"
      (is (=? {:stages [{:joins [{:stages [{:aggregation [[:count {} (case-pattern 1)]]}]}]}]}
              (lib/expand-filtered-aggregations
               (lib/join (lib/query meta/metadata-provider (meta/table-metadata :people))
                         (lib/join-clause inner
                                          [(lib/= (meta/field-metadata :people :id)
                                                  (m/find-first #(= (:name %) "USER_ID")
                                                                (lib/returned-columns inner)))]))))))))
