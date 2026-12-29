(ns metabase.lib-metric.ast.compile-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing]]
   [metabase.lib-metric.ast.compile :as ast.compile]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

;;; -------------------------------------------------- Test Data --------------------------------------------------

(def ^:private uuid-1 "550e8400-e29b-41d4-a716-446655440001")
(def ^:private uuid-2 "550e8400-e29b-41d4-a716-446655440002")

(def ^:private dim-ref-1 {:node/type :ast/dimension-ref :dimension-id uuid-1})
(def ^:private dim-ref-2 {:node/type :ast/dimension-ref :dimension-id uuid-2 :options {:temporal-unit :month}})

(def ^:private sample-ast
  {:node/type  :ast/source-query
   :source     {:node/type   :source/metric
                :id          42
                :name        "Test Metric"
                :aggregation {:node/type :aggregation/count}
                :base-table  {:node/type :ast/table :id 100}
                :metadata    {:lib/type      :metadata/metric
                              :id            42
                              :name          "Test Metric"
                              :type          :metric
                              :database-id   1
                              :dataset-query {:lib/type :mbql/query
                                              :database 1
                                              :stages   [{:lib/type     :mbql.stage/mbql
                                                          :source-table 100}]}}}
   :dimensions [{:node/type    :ast/dimension
                 :id           uuid-1
                 :name         "category"
                 :display-name "Category"}
                {:node/type    :ast/dimension
                 :id           uuid-2
                 :name         "created_at"
                 :display-name "Created At"}]
   :mappings   [{:node/type    :ast/dimension-mapping
                 :dimension-id uuid-1
                 :table-id     100
                 :column       {:node/type :ast/column :id 1}}
                {:node/type    :ast/dimension-mapping
                 :dimension-id uuid-2
                 :table-id     100
                 :column       {:node/type :ast/column :id 2}}]
   :filter     nil
   :group-by   []})

;;; -------------------------------------------------- Basic Compilation --------------------------------------------------

(deftest ^:parallel compile-to-mbql-basic-test
  (let [result (ast.compile/compile-to-mbql sample-ast)]
    (testing "produces valid MBQL structure"
      (is (= :mbql/query (:lib/type result)))
      (is (= 1 (:database result)))
      (is (= 1 (count (:stages result)))))
    (testing "has correct stage structure"
      (let [stage (first (:stages result))]
        (is (= :mbql.stage/mbql (:lib/type stage)))
        (is (= 100 (:source-table stage)))
        (is (= 1 (count (:aggregation stage))))))
    (testing "compiles count aggregation"
      (let [agg (first (get-in result [:stages 0 :aggregation]))]
        (is (= :count (first agg)))
        (is (string? (get-in agg [1 :lib/uuid])))))
    (testing "has no filters when AST has none"
      (is (nil? (get-in result [:stages 0 :filters]))))
    (testing "has no breakout when AST has none"
      (is (nil? (get-in result [:stages 0 :breakout]))))))

;;; -------------------------------------------------- Database ID Resolution --------------------------------------------------

(deftest ^:parallel compile-missing-database-id-throws-test
  (let [ast-no-db (assoc-in sample-ast [:source :metadata] {:lib/type   :metadata/measure
                                                            :id         1
                                                            :name       "Measure without a definition"
                                                            :table-id   100
                                                            :definition nil})]
    (testing "throws when metadata has no database ID"
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                            #"Cannot determine database ID"
                            (ast.compile/compile-to-mbql ast-no-db))))))

;;; -------------------------------------------------- Aggregation Compilation --------------------------------------------------

(deftest ^:parallel compile-sum-aggregation-test
  (let [ast-with-sum (assoc-in sample-ast [:source :aggregation]
                               {:node/type :aggregation/sum
                                :column    {:node/type :ast/column :id 10}})
        result       (ast.compile/compile-to-mbql ast-with-sum)
        agg          (first (get-in result [:stages 0 :aggregation]))]
    (is (= :sum (first agg)))
    (is (= :field (first (nth agg 2))))
    (is (= 10 (nth (nth agg 2) 2)))))

(deftest ^:parallel compile-avg-aggregation-test
  (let [ast-with-avg (assoc-in sample-ast [:source :aggregation]
                               {:node/type :aggregation/avg
                                :column    {:node/type :ast/column :id 10}})
        result       (ast.compile/compile-to-mbql ast-with-avg)
        agg          (first (get-in result [:stages 0 :aggregation]))]
    (is (= :avg (first agg)))))

(deftest ^:parallel compile-min-aggregation-test
  (let [ast-with-min (assoc-in sample-ast [:source :aggregation]
                               {:node/type :aggregation/min
                                :column    {:node/type :ast/column :id 10}})
        result       (ast.compile/compile-to-mbql ast-with-min)
        agg          (first (get-in result [:stages 0 :aggregation]))]
    (is (= :min (first agg)))
    (is (= :field (first (nth agg 2))))
    (is (= 10 (nth (nth agg 2) 2)))))

(deftest ^:parallel compile-max-aggregation-test
  (let [ast-with-max (assoc-in sample-ast [:source :aggregation]
                               {:node/type :aggregation/max
                                :column    {:node/type :ast/column :id 10}})
        result       (ast.compile/compile-to-mbql ast-with-max)
        agg          (first (get-in result [:stages 0 :aggregation]))]
    (is (= :max (first agg)))
    (is (= :field (first (nth agg 2))))
    (is (= 10 (nth (nth agg 2) 2)))))

(deftest ^:parallel compile-distinct-aggregation-test
  (let [ast-with-distinct (assoc-in sample-ast [:source :aggregation]
                                    {:node/type :aggregation/distinct
                                     :column    {:node/type :ast/column :id 10}})
        result            (ast.compile/compile-to-mbql ast-with-distinct)
        agg               (first (get-in result [:stages 0 :aggregation]))]
    (is (= :distinct (first agg)))
    (is (= :field (first (nth agg 2))))
    (is (= 10 (nth (nth agg 2) 2)))))

(deftest ^:parallel compile-mbql-aggregation-test
  (let [raw-clause  [:sum {:lib/uuid "550e8400-e29b-41d4-a716-446655440003"}
                     [:field {:lib/uuid "550e8400-e29b-41d4-a716-446655440004"} 10]]
        ast-with-mbql (assoc-in sample-ast [:source :aggregation]
                                {:node/type :aggregation/mbql
                                 :clause    raw-clause})
        result        (ast.compile/compile-to-mbql ast-with-mbql)
        agg           (first (get-in result [:stages 0 :aggregation]))]
    (is (= raw-clause agg))))

;;; -------------------------------------------------- Filter Compilation --------------------------------------------------

(deftest ^:parallel compile-comparison-filter-test
  (let [ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/comparison
                                :operator  :=
                                :dimension dim-ref-1
                                :values    ["Electronics"]})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter          (first (get-in result [:stages 0 :filters]))]
    (is (= := (first filter)))
    (is (string? (get-in filter [1 :lib/uuid])))
    (is (= :field (first (nth filter 2))))
    (is (= 1 (nth (nth filter 2) 2))) ; field id from mapping
    (is (= "Electronics" (nth filter 3)))))

(deftest ^:parallel compile-between-filter-test
  (let [ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/between
                                :dimension dim-ref-1
                                :min       10
                                :max       100})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter          (first (get-in result [:stages 0 :filters]))]
    (is (= :between (first filter)))
    (is (= 10 (nth filter 3)))
    (is (= 100 (nth filter 4)))))

(deftest ^:parallel compile-string-filter-test
  (doseq [op     [:contains :does-not-contain :starts-with :ends-with]
          values [["foo"] ["foo" "bar"]]]
    (testing (pr-str op values)
      (let [ast-with-filter (assoc sample-ast :filter
                                   {:node/type :filter/string
                                    :operator  op
                                    :dimension dim-ref-1
                                    :values    values
                                    :options   {:case-sensitive false}})
            result          (ast.compile/compile-to-mbql ast-with-filter)
            filter          (first (get-in result [:stages 0 :filters]))]
        (is (= op (first filter)))
        (is (= false (get-in filter [1 :case-sensitive])))
        (is (= values (drop 3 filter)))))))

(deftest ^:parallel compile-null-filter-test
  (let [ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/null
                                :operator  :is-null
                                :dimension dim-ref-1})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter          (first (get-in result [:stages 0 :filters]))]
    (is (= :is-null (first filter)))
    (is (= :field (first (nth filter 2))))))

(deftest ^:parallel compile-in-filter-test
  (let [ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/in
                                :operator  :in
                                :dimension dim-ref-1
                                :values    ["a" "b" "c"]})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter          (first (get-in result [:stages 0 :filters]))]
    (is (= :in (first filter)))
    ;; field ref at index 2, then values
    (is (= "a" (nth filter 3)))
    (is (= "b" (nth filter 4)))
    (is (= "c" (nth filter 5)))))

(deftest ^:parallel compile-not-in-filter-test
  (let [ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/in
                                :operator  :not-in
                                :dimension dim-ref-1
                                :values    ["x" "y"]})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter          (first (get-in result [:stages 0 :filters]))]
    (is (= :not-in (first filter)))
    (is (= :field (first (nth filter 2))))
    (is (= "x" (nth filter 3)))
    (is (= "y" (nth filter 4)))))

(deftest ^:parallel compile-inside-filter-test
  (let [ast-with-filter (assoc sample-ast :filter
                               {:node/type     :filter/inside
                                :lat-dimension dim-ref-1
                                :lon-dimension dim-ref-2
                                :north         40.0
                                :east          -73.0
                                :south         39.0
                                :west          -74.0})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter          (first (get-in result [:stages 0 :filters]))]
    (is (= :inside (first filter)))
    (is (= :field (first (nth filter 2))))
    (is (= :field (first (nth filter 3))))
    (is (= 40.0 (nth filter 4)))
    (is (= -73.0 (nth filter 5)))
    (is (= 39.0 (nth filter 6)))
    (is (= -74.0 (nth filter 7)))))

(deftest ^:parallel compile-temporal-filter-test
  (let [ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/temporal
                                :operator  :time-interval
                                :dimension dim-ref-1
                                :value     -30
                                :unit      :day})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter-clause   (first (get-in result [:stages 0 :filters]))]
    (is (= :time-interval (first filter-clause)))
    (is (= -30 (nth filter-clause 3)))
    (is (= :day (nth filter-clause 4)))
    ;; No offset keys in opts when not specified
    (is (not (contains? (nth filter-clause 1) :offset-value)))
    (is (= 5 (count filter-clause)))))

(deftest ^:parallel compile-relative-time-interval-filter-test
  (let [ast-with-filter (assoc sample-ast :filter
                               {:node/type    :filter/temporal
                                :operator     :relative-time-interval
                                :dimension    dim-ref-1
                                :value        -7
                                :unit         :day
                                :offset-value -1
                                :offset-unit  :month})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter-clause   (first (get-in result [:stages 0 :filters]))]
    (is (= :relative-time-interval (first filter-clause)))
    (is (= -7 (nth filter-clause 3)))
    (is (= :day (nth filter-clause 4)))
    ;; Offsets should be positional, not in opts map
    (is (= -1 (nth filter-clause 5)))
    (is (= :month (nth filter-clause 6)))
    (is (= [:lib/uuid] (keys (nth filter-clause 1))))
    (is (= 7 (count filter-clause)))))

(deftest ^:parallel compile-and-filter-test
  (let [filter-a        {:node/type :filter/comparison :operator := :dimension dim-ref-1 :values ["a"]}
        filter-b        {:node/type :filter/comparison :operator :> :dimension dim-ref-2 :values [10]}
        ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/and
                                :children  [filter-a filter-b]})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter          (first (get-in result [:stages 0 :filters]))]
    (is (= :and (first filter)))
    (is (= 2 (count (drop 2 filter)))) ; two children after tag and opts
    (is (= := (first (nth filter 2))))
    (is (= :> (first (nth filter 3))))))

(deftest ^:parallel compile-or-filter-test
  (let [filter-a        {:node/type :filter/comparison :operator := :dimension dim-ref-1 :values ["a"]}
        filter-b        {:node/type :filter/comparison :operator := :dimension dim-ref-1 :values ["b"]}
        ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/or
                                :children  [filter-a filter-b]})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter          (first (get-in result [:stages 0 :filters]))]
    (is (= :or (first filter)))))

(deftest ^:parallel compile-not-filter-test
  (let [filter-a        {:node/type :filter/comparison :operator := :dimension dim-ref-1 :values ["exclude"]}
        ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/not
                                :child     filter-a})
        result          (ast.compile/compile-to-mbql ast-with-filter)
        filter          (first (get-in result [:stages 0 :filters]))]
    (is (= :not (first filter)))
    (is (= := (first (nth filter 2))))))

;;; -------------------------------------------------- Dimension Expression Compilation --------------------------------------------------

(deftest ^:parallel compile-dimension-expression-filter-test
  (testing "compiles filter with dimension-expression node (exclude day-of-week)"
    (let [dim-expr {:node/type     :ast/dimension-expression
                    :expression-op :get-day-of-week
                    :dimension     dim-ref-2
                    :args          [:iso]}
          ast-with-filter (assoc sample-ast :filter
                                 {:node/type :filter/comparison
                                  :operator  :!=
                                  :dimension dim-expr
                                  :values    [1 7]})
          result          (ast.compile/compile-to-mbql ast-with-filter)
          filter-clause   (first (get-in result [:stages 0 :filters]))]
      (is (= :!= (first filter-clause)))
      (is (string? (get-in filter-clause [1 :lib/uuid])))
      ;; The third element should be the expression wrapping the field
      (let [expr (nth filter-clause 2)]
        (is (= :get-day-of-week (first expr)))
        (is (string? (get-in expr [1 :lib/uuid])))
        ;; Inner field ref
        (is (= :field (first (nth expr 2))))
        (is (= 2 (nth (nth expr 2) 2))) ; field id from mapping
        ;; Extra arg :iso
        (is (= :iso (nth expr 3))))
      ;; Values
      (is (= 1 (nth filter-clause 3)))
      (is (= 7 (nth filter-clause 4)))))
  (testing "compiles filter with dimension-expression node without extra args"
    (let [dim-expr {:node/type     :ast/dimension-expression
                    :expression-op :get-month
                    :dimension     dim-ref-2}
          ast-with-filter (assoc sample-ast :filter
                                 {:node/type :filter/comparison
                                  :operator  :!=
                                  :dimension dim-expr
                                  :values    [3 12]})
          result          (ast.compile/compile-to-mbql ast-with-filter)
          filter-clause   (first (get-in result [:stages 0 :filters]))]
      (is (= :!= (first filter-clause)))
      (let [expr (nth filter-clause 2)]
        (is (= :get-month (first expr)))
        (is (= :field (first (nth expr 2))))
        ;; No extra args beyond opts and field ref
        (is (= 3 (count expr))))
      (is (= 3 (nth filter-clause 3)))
      (is (= 12 (nth filter-clause 4))))))

;;; -------------------------------------------------- Group By / Breakout Compilation --------------------------------------------------

(deftest ^:parallel compile-group-by-test
  (let [ast-with-groupby (assoc sample-ast :group-by [dim-ref-1])
        result           (ast.compile/compile-to-mbql ast-with-groupby)
        breakout         (get-in result [:stages 0 :breakout])]
    (is (= 1 (count breakout)))
    (let [field-ref (first breakout)]
      (is (= :field (first field-ref)))
      (is (= 1 (nth field-ref 2))))))

(deftest ^:parallel compile-group-by-with-temporal-unit-test
  (let [ast-with-groupby (assoc sample-ast :group-by [dim-ref-2])
        result           (ast.compile/compile-to-mbql ast-with-groupby)
        breakout         (get-in result [:stages 0 :breakout])
        field-ref        (first breakout)]
    (is (= :field (first field-ref)))
    (is (= :month (get-in field-ref [1 :temporal-unit])))
    (is (= 2 (nth field-ref 2)))))

(deftest ^:parallel compile-multiple-group-by-test
  (let [ast-with-groupby (assoc sample-ast :group-by [dim-ref-1 dim-ref-2])
        result           (ast.compile/compile-to-mbql ast-with-groupby)
        breakout         (get-in result [:stages 0 :breakout])]
    (is (= 2 (count breakout)))))

(deftest ^:parallel compile-group-by-with-binning-test
  (testing "compiles group-by with binning strategy :default"
    (let [dim-ref-with-binning {:node/type    :ast/dimension-ref
                                :dimension-id uuid-1
                                :options      {:binning {:strategy :default}}}
          ast-with-binning     (assoc sample-ast :group-by [dim-ref-with-binning])
          result               (ast.compile/compile-to-mbql ast-with-binning)
          breakout             (get-in result [:stages 0 :breakout])
          field-ref            (first breakout)]
      (is (= :field (first field-ref)))
      (is (= {:strategy :default} (get-in field-ref [1 :binning])))))
  (testing "compiles group-by with binning strategy :num-bins"
    (let [dim-ref-with-binning {:node/type    :ast/dimension-ref
                                :dimension-id uuid-1
                                :options      {:binning {:strategy :num-bins :num-bins 10}}}
          ast-with-binning     (assoc sample-ast :group-by [dim-ref-with-binning])
          result               (ast.compile/compile-to-mbql ast-with-binning)
          breakout             (get-in result [:stages 0 :breakout])
          field-ref            (first breakout)]
      (is (= :field (first field-ref)))
      (is (= {:strategy :num-bins :num-bins 10} (get-in field-ref [1 :binning])))))
  (testing "compiles group-by with binning strategy :bin-width"
    (let [dim-ref-with-binning {:node/type    :ast/dimension-ref
                                :dimension-id uuid-1
                                :options      {:binning {:strategy :bin-width :bin-width 5}}}
          ast-with-binning     (assoc sample-ast :group-by [dim-ref-with-binning])
          result               (ast.compile/compile-to-mbql ast-with-binning)
          breakout             (get-in result [:stages 0 :breakout])
          field-ref            (first breakout)]
      (is (= :field (first field-ref)))
      (is (= {:strategy :bin-width :bin-width 5} (get-in field-ref [1 :binning]))))))

;;; -------------------------------------------------- FK Dimension Compilation --------------------------------------------------

(def ^:private uuid-fk "550e8400-e29b-41d4-a716-446655440003")

(def ^:private fk-dim-ref {:node/type :ast/dimension-ref :dimension-id uuid-fk})

(def ^:private sample-ast-with-fk
  (-> sample-ast
      (update :dimensions conj {:node/type    :ast/dimension
                                :id           uuid-fk
                                :name         "fk_category_name"
                                :display-name "Category Name"})
      (update :mappings conj {:node/type    :ast/dimension-mapping
                              :dimension-id uuid-fk
                              :table-id     200
                              :column       {:node/type    :ast/column
                                             :id           123
                                             :source-field 42
                                             :table-id     200}})))

(deftest ^:parallel compile-fk-dimension-breakout-test
  (testing "FK dimension produces :source-field in breakout field ref"
    (let [ast-with-fk-groupby (assoc sample-ast-with-fk :group-by [fk-dim-ref])
          result              (ast.compile/compile-to-mbql ast-with-fk-groupby)
          breakout            (get-in result [:stages 0 :breakout])
          field-ref           (first breakout)]
      (is (= :field (first field-ref)))
      (is (= 123 (nth field-ref 2)))
      (is (= 42 (get-in field-ref [1 :source-field]))))))

(deftest ^:parallel compile-fk-dimension-filter-test
  (testing "FK dimension produces :source-field in filter field ref"
    (let [ast-with-fk-filter (assoc sample-ast-with-fk :filter
                                    {:node/type :filter/comparison
                                     :operator  :=
                                     :dimension fk-dim-ref
                                     :values    ["Widgets"]})
          result             (ast.compile/compile-to-mbql ast-with-fk-filter)
          filter-clause      (first (get-in result [:stages 0 :filters]))
          field-ref          (nth filter-clause 2)]
      (is (= :field (first field-ref)))
      (is (= 123 (nth field-ref 2)))
      (is (= 42 (get-in field-ref [1 :source-field]))))))

(deftest ^:parallel compile-fk-aggregation-column-test
  (testing "aggregation over an FK column produces :source-field on the compiled field ref (implicit join)"
    (let [ast (assoc-in sample-ast [:source :aggregation]
                        {:node/type :aggregation/sum
                         :column    {:node/type :ast/column :id 53 :source-field 3}})]
      ;; a single stage in the pattern also verifies we stay single-stage (no explicit joins required)
      (is (=? {:stages [{:aggregation [[:sum {} [:field {:source-field 3} 53]]]}]}
              (ast.compile/compile-to-mbql ast))))))

;;; -------------------------------------------------- Options --------------------------------------------------

(deftest ^:parallel compile-with-limit-test
  (let [result (ast.compile/compile-to-mbql sample-ast :limit 10)]
    (is (= 10 (get-in result [:stages 0 :limit])))))

;;; -------------------------------------------------- Combined Filters and Group By --------------------------------------------------

(deftest ^:parallel compile-full-exploration-test
  (let [full-ast (-> sample-ast
                     (assoc :filter {:node/type :filter/and
                                     :children  [{:node/type :filter/comparison
                                                  :operator  :=
                                                  :dimension dim-ref-1
                                                  :values    ["Electronics"]}
                                                 {:node/type :filter/temporal
                                                  :operator  :time-interval
                                                  :dimension dim-ref-2
                                                  :value     -30
                                                  :unit      :day}]})
                     (assoc :group-by [dim-ref-1 dim-ref-2]))
        result   (ast.compile/compile-to-mbql full-ast :limit 1000)
        stage    (first (:stages result))]
    (testing "has filters"
      (is (seq (:filters stage)))
      ;; Should be wrapped in :and since we have compound filter
      (let [filter (first (:filters stage))]
        (is (= :and (first filter)))))
    (testing "has breakouts"
      (is (= 2 (count (:breakout stage)))))
    (testing "has limit"
      (is (= 1000 (:limit stage))))
    (testing "has aggregation"
      (is (= 1 (count (:aggregation stage)))))))

;;; -------------------------------------------------- Dimension Resolution Errors --------------------------------------------------

(def ^:private unknown-uuid "99999999-9999-9999-9999-999999999999")

(deftest ^:parallel compile-unresolved-dimension-error-test
  (let [unknown-dim-ref {:node/type :ast/dimension-ref :dimension-id unknown-uuid}
        ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/comparison
                                :operator  :=
                                :dimension unknown-dim-ref
                                :values    ["value"]})]
    (testing "throws when dimension cannot be resolved"
      (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo)
                            #"Unable to resolve dimension"
                            (ast.compile/compile-to-mbql ast-with-filter))))))

;;; -------------------------------------------------- Source Filters --------------------------------------------------

(deftest ^:parallel compile-with-source-filters-test
  (let [source-filter {:node/type :filter/comparison
                       :operator  :=
                       :dimension dim-ref-1
                       :values    ["source-value"]}
        ast-with-source-filter (assoc-in sample-ast [:source :filters] source-filter)
        result                 (ast.compile/compile-to-mbql ast-with-source-filter)
        filters                (get-in result [:stages 0 :filters])]
    (testing "includes source filters in output"
      (is (= 1 (count filters)))
      (is (= := (first (first filters)))))))

(deftest ^:parallel compile-combines-source-and-user-filters-test
  (let [source-filter {:node/type :filter/comparison
                       :operator  :=
                       :dimension dim-ref-1
                       :values    ["source-value"]}
        user-filter   {:node/type :filter/comparison
                       :operator  :>
                       :dimension dim-ref-2
                       :values    [100]}
        ast           (-> sample-ast
                          (assoc-in [:source :filters] source-filter)
                          (assoc :filter user-filter))
        result        (ast.compile/compile-to-mbql ast)
        filters       (get-in result [:stages 0 :filters])
        filter        (first filters)]
    (testing "combines source and user filters with :and"
      (is (= 1 (count filters)))
      (is (= :and (first filter)))
      ;; Should have source filter and user filter as children
      (is (= 2 (count (drop 2 filter)))))))

;;; -------------------------------------------------- Two-Stage Compilation (Joins) --------------------------------------------------

(def ^:private sample-join
  {:lib/type    :mbql/join
   :alias       "Products"
   :conditions  [[:=
                  {:lib/uuid "550e8400-e29b-41d4-a716-446655440005"}
                  [:field {:lib/uuid "550e8400-e29b-41d4-a716-446655440006"} 10]
                  [:field {:lib/uuid "550e8400-e29b-41d4-a716-446655440007", :join-alias "Products"} 20]]]
   :stages      [{:lib/type :mbql.stage/mbql, :source-table 200}]
   :fields      :all})

(def ^:private ast-with-joins
  (-> sample-ast
      (assoc-in [:source :joins]
                [{:node/type :ast/join
                  :mbql-join sample-join}])))

(deftest ^:parallel compile-two-stage-query-test
  (let [result (ast.compile/compile-to-mbql ast-with-joins)]
    (testing "produces two stages when joins present"
      (is (= :mbql/query (:lib/type result)))
      (is (= 2 (count (:stages result)))))
    (testing "stage 0 has source-table and joins"
      (let [stage-0 (first (:stages result))]
        (is (= :mbql.stage/mbql (:lib/type stage-0)))
        (is (= 100 (:source-table stage-0)))
        (is (= 1 (count (:joins stage-0))))
        (is (= sample-join (first (:joins stage-0))))))
    (testing "stage 1 has aggregation"
      (let [stage-1 (second (:stages result))]
        (is (= :mbql.stage/mbql (:lib/type stage-1)))
        (is (nil? (:source-table stage-1)))
        (is (= 1 (count (:aggregation stage-1))))
        (is (= :count (first (first (:aggregation stage-1)))))))))

(deftest ^:parallel compile-two-stage-join-placement-test
  (testing "joins appear only in stage 0"
    (let [result  (ast.compile/compile-to-mbql ast-with-joins)
          stage-0 (first (:stages result))
          stage-1 (second (:stages result))]
      (is (seq (:joins stage-0)))
      (is (nil? (:joins stage-1))))))

(deftest ^:parallel compile-two-stage-join-fields-test
  (testing "join without :fields gets :all in stage 0"
    (let [join-no-fields (dissoc sample-join :fields)
          ast            (assoc-in sample-ast [:source :joins]
                                   [{:node/type :ast/join
                                     :mbql-join join-no-fields}])
          result         (ast.compile/compile-to-mbql ast)
          stage-0-join   (first (:joins (first (:stages result))))]
      (is (= :all (:fields stage-0-join)))))
  (testing "join with explicit :fields is overridden to :all (dimension system advertises all joined columns)"
    (let [join-with-fields (assoc sample-join :fields [[:field {:lib/uuid "550e8400-e29b-41d4-a716-446655440008", :join-alias "Products"} 20]])
          ast              (assoc-in sample-ast [:source :joins]
                                     [{:node/type :ast/join
                                       :mbql-join join-with-fields}])
          result           (ast.compile/compile-to-mbql ast)
          stage-0-join     (first (:joins (first (:stages result))))]
      (is (= :all (:fields stage-0-join))))))

(deftest ^:parallel compile-two-stage-filter-separation-test
  (let [source-filter {:node/type :filter/mbql
                       :clause    [:=
                                   {:lib/uuid "550e8400-e29b-41d4-a716-446655440009"}
                                   [:field {:lib/uuid "550e8400-e29b-41d4-a716-44665544000a"} 30]
                                   "active"]}
        user-filter   {:node/type :filter/comparison
                       :operator  :=
                       :dimension dim-ref-1
                       :values    ["Electronics"]}
        ast           (-> ast-with-joins
                          (assoc-in [:source :filters] source-filter)
                          (assoc :filter user-filter))
        result        (ast.compile/compile-to-mbql ast)
        stage-0       (first (:stages result))
        stage-1       (second (:stages result))]
    (testing "source filters go in stage 0"
      (is (= 1 (count (:filters stage-0))))
      (let [filter (first (:filters stage-0))]
        (is (= := (first filter)))))
    (testing "user filters go in stage 1"
      (is (= 1 (count (:filters stage-1))))
      (let [filter (first (:filters stage-1))]
        (is (= := (first filter)))))))

(deftest ^:parallel compile-two-stage-aggregation-placement-test
  (testing "aggregation appears only in stage 1"
    (let [result  (ast.compile/compile-to-mbql ast-with-joins)
          stage-0 (first (:stages result))
          stage-1 (second (:stages result))]
      (is (nil? (:aggregation stage-0)))
      (is (= 1 (count (:aggregation stage-1)))))))

(deftest ^:parallel compile-two-stage-breakout-placement-test
  (let [ast-with-groupby (assoc ast-with-joins :group-by [dim-ref-1 dim-ref-2])
        result           (ast.compile/compile-to-mbql ast-with-groupby)
        stage-0          (first (:stages result))
        stage-1          (second (:stages result))]
    (testing "breakouts appear only in stage 1"
      (is (nil? (:breakout stage-0)))
      (is (= 2 (count (:breakout stage-1)))))))

(deftest ^:parallel compile-two-stage-limit-placement-test
  (let [result  (ast.compile/compile-to-mbql ast-with-joins :limit 100)
        stage-0 (first (:stages result))
        stage-1 (second (:stages result))]
    (testing "limit appears only in stage 1"
      (is (nil? (:limit stage-0)))
      (is (= 100 (:limit stage-1))))))

(deftest ^:parallel compile-single-stage-backward-compatibility-test
  (testing "metrics without joins produce single-stage queries"
    (let [result (ast.compile/compile-to-mbql sample-ast)]
      (is (= 1 (count (:stages result))))
      (is (nil? (:joins (first (:stages result))))))))

;;; -------------------------------------------------- Values Query Compilation --------------------------------------------------

(deftest ^:parallel compile-to-values-query-basic-test
  (let [result (ast.compile/compile-to-values-query sample-ast)]
    (testing "produces valid MBQL structure without aggregation"
      (is (= :mbql/query (:lib/type result)))
      (is (= 1 (:database result)))
      (is (= 1 (count (:stages result)))))
    (testing "stage has no :aggregation key"
      (let [stage (first (:stages result))]
        (is (= :mbql.stage/mbql (:lib/type stage)))
        (is (= 100 (:source-table stage)))
        (is (not (contains? stage :aggregation)))))))

(deftest ^:parallel compile-to-values-query-with-breakout-test
  (let [ast-with-groupby (assoc sample-ast :group-by [dim-ref-1])
        result           (ast.compile/compile-to-values-query ast-with-groupby)
        stage            (first (:stages result))]
    (testing "produces breakout but no aggregation"
      (is (= 1 (count (:breakout stage))))
      (is (not (contains? stage :aggregation))))))

(deftest ^:parallel compile-to-values-query-with-filters-test
  (let [ast-with-filter (assoc sample-ast :filter
                               {:node/type :filter/comparison
                                :operator  :=
                                :dimension dim-ref-1
                                :values    ["Electronics"]})
        result          (ast.compile/compile-to-values-query ast-with-filter)
        stage           (first (:stages result))]
    (testing "produces filters but no aggregation"
      (is (seq (:filters stage)))
      (is (not (contains? stage :aggregation))))))

(deftest ^:parallel compile-to-values-query-with-limit-test
  (let [result (ast.compile/compile-to-values-query sample-ast :limit 50)
        stage  (first (:stages result))]
    (testing "limit flows through"
      (is (= 50 (:limit stage)))
      (is (not (contains? stage :aggregation))))))

(deftest ^:parallel compile-to-values-query-two-stage-test
  (let [result (ast.compile/compile-to-values-query ast-with-joins)]
    (testing "produces two stages with no aggregation in either"
      (is (= 2 (count (:stages result))))
      (let [stage-0 (first (:stages result))
            stage-1 (second (:stages result))]
        (is (= 100 (:source-table stage-0)))
        (is (seq (:joins stage-0)))
        (is (not (contains? stage-0 :aggregation)))
        (is (not (contains? stage-1 :aggregation)))))))

(deftest ^:parallel compile-to-values-query-two-stage-with-breakout-test
  (let [ast-with-groupby (assoc ast-with-joins :group-by [dim-ref-1 dim-ref-2])
        result           (ast.compile/compile-to-values-query ast-with-groupby)
        stage-0          (first (:stages result))
        stage-1          (second (:stages result))]
    (testing "breakouts in stage 1, no aggregation anywhere"
      (is (nil? (:breakout stage-0)))
      (is (= 2 (count (:breakout stage-1))))
      (is (not (contains? stage-0 :aggregation)))
      (is (not (contains? stage-1 :aggregation))))))
