(ns metabase.lib.schema-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [are deftest is testing]]
   [malli.error :as me]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols]
   [metabase.lib.normalize :as lib.normalize]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.util :as lib.schema.util]
   [metabase.lib.schema.util-test :as lib.schema.util-test]
   [metabase.lib.test-metadata :as meta]
   [metabase.util.malli.registry :as mr]))

(comment
  metabase.lib.metadata.protocols/keep-me ; so `:metabase.lib.metadata.protocols/metadata-provider` gets loaded
  #?(:cljs metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(deftest ^:parallel disallow-duplicate-uuids-test
  (testing "sanity check: make sure query is valid with different UUIDs"
    (is (not (mr/explain ::lib.schema/query lib.schema.util-test/query-with-no-duplicate-uuids))))
  (testing "should not validate if UUIDs are duplicated"
    (is (mr/explain ::lib.schema/query lib.schema.util-test/query-with-duplicate-uuids))
    (is (= ["Duplicate :lib/uuid #{\"00000000-0000-0000-0000-000000000001\"}"]
           (me/humanize (mr/explain ::lib.schema/query lib.schema.util-test/query-with-duplicate-uuids))))))

;;; TODO (Cam 7/29/25) -- move these tests to [[metabase.lib.schema.order-by-test]] ??
(deftest ^:parallel disallow-duplicate-order-bys-test
  (testing "query should validate if order-bys are not duplicated"
    (let [query-with-no-duplicate-order-bys
          {:lib/type :mbql/query
           :database 1
           :stages   [{:lib/type :mbql.stage/mbql
                       :source-table 2
                       :order-by
                       [[:asc
                         {:lib/uuid "00000000-0000-0000-0000-000000000020"}
                         [:field
                          {:lib/uuid "00000000-0000-0000-0000-000000000030"
                           :base-type :type/BigInteger}
                          3]]
                        [:desc
                         {:lib/uuid "00000000-0000-0000-0000-000000000040"}
                         [:field
                          {:lib/uuid "00000000-0000-0000-0000-000000000050"
                           :base-type :type/Integer}
                          4]]]}]}]
      (is (not (mr/explain ::lib.schema/query query-with-no-duplicate-order-bys))))))

(deftest ^:parallel disallow-duplicate-order-bys-test-2
  (testing "query should not validate if order-bys are duplicated"
    (let [query-with-duplicate-order-bys
          {:lib/type :mbql/query
           :database 1
           :stages   [{:lib/type :mbql.stage/mbql
                       :source-table 2
                       :order-by
                       [[:asc
                         {:lib/uuid "00000000-0000-0000-0000-000000000020"}
                         [:field
                          {:lib/uuid "00000000-0000-0000-0000-000000000030"
                           :base-type :type/Integer}
                          3]]
                        [:asc
                         {:lib/uuid "00000000-0000-0000-0000-000000000040"}
                         [:field
                          {:lib/uuid "00000000-0000-0000-0000-000000000050"
                           :base-type :type/Integer}
                          3]]]}]}]
      (is (mr/explain ::lib.schema/query query-with-duplicate-order-bys))
      (is (=? {:stages [{:order-by [#"^values must be distinct MBQL clauses ignoring namespaced keys and type info:.*"]}]}
              (me/humanize (mr/explain ::lib.schema/query query-with-duplicate-order-bys)))))))

(deftest ^:parallel allow-blank-database-test
  (testing ":database field can be missing"
    (is (not (mr/explain ::lib.schema/query {:lib/type :mbql/query
                                             :stages   [{:lib/type :mbql.stage/native
                                                         :native   "SELECT 1"}]})))))

(def ^:private valid-ag-1
  [:count {:lib/uuid (str (random-uuid))}])

(def ^:private valid-ag-2
  [:sum
   {:lib/uuid (str (random-uuid))}
   [:field
    {:lib/uuid (str (random-uuid))}
    2]])

(deftest ^:parallel check-aggregation-references-test
  (let [bad-ref  (str (random-uuid))
        good-ref (:lib/uuid (second valid-ag-1))]
    (are [stage errors] (= errors
                           (me/humanize (mr/explain ::lib.schema/stage stage)))
      {:lib/type     :mbql.stage/mbql
       :source-table 1
       :aggregation  [valid-ag-1 valid-ag-2]
       :fields       [[:aggregation {:lib/uuid (str (random-uuid))} good-ref]]}
      nil

      {:lib/type     :mbql.stage/mbql
       :source-table 1
       :fields       [[:aggregation {:lib/uuid (str (random-uuid))} bad-ref]]}
      [(str "Invalid :aggregation reference: no aggregation with uuid " bad-ref)]

      {:lib/type     :mbql.stage/mbql
       :source-table 1
       :aggregation  [valid-ag-1]
       :fields       [[:aggregation {:lib/uuid (str (random-uuid))} bad-ref]]}
      [(str "Invalid :aggregation reference: no aggregation with uuid " bad-ref)]

      ;; if we forget to remove legacy ag refs from some part of the query make sure we get a useful error message
      ;; alongside whatever the slot they were left in says about them.
      {:lib/type     :mbql.stage/mbql
       :source-table 1
       :fields       [[:aggregation 0]]}
      {:fields      [["invalid tuple size 2, expected 3"]]
       :malli/error ["Invalid :aggregation reference: [:aggregation 0]"]}

      ;; don't recurse into joins.
      {:lib/type     :mbql.stage/mbql
       :source-table 1
       :joins        [{:lib/type    :mbql/join
                       :alias       "Q1"
                       :fields      :all
                       :conditions  [[:=
                                      {:lib/uuid (str (random-uuid))}
                                      [:field {:lib/uuid (str (random-uuid))} 1]
                                      [:field {:join-alias "Q1", :lib/uuid (str (random-uuid))} 2]]]
                       :stages      [{:lib/type     :mbql.stage/mbql
                                      :source-table 3
                                      :aggregation  [valid-ag-1]
                                      :order-by     [[:asc
                                                      {:lib/uuid (str (random-uuid))}
                                                      [:aggregation {:lib/uuid (str (random-uuid))} good-ref]]]}
                                     {:lib/type :mbql.stage/mbql}]}]}
      nil)))

(def ^:private valid-expression
  [:+
   {:lib/uuid (str (random-uuid))
    :lib/expression-name "price + 2"}
   [:field
    {:lib/uuid (str (random-uuid))}
    2]
   2])

(deftest ^:parallel check-expression-references-test
  (are [stage errors] (= errors
                         (me/humanize (mr/explain ::lib.schema/stage stage)))
    {:lib/type     :mbql.stage/mbql
     :source-table 1
     :expressions  [valid-expression]
     :fields       [[:expression {:lib/uuid (str (random-uuid))} "price + 2"]]}
    nil

    {:lib/type     :mbql.stage/mbql
     :source-table 1
     :expressions  [valid-expression]
     :fields       [[:expression {:lib/uuid (str (random-uuid))} "price + 1"]]}
    ["Invalid :expression reference: no expression named \"price + 1\""]

    {:lib/type     :mbql.stage/mbql
     :source-table 1
     :fields       [[:expression {:lib/uuid (str (random-uuid))} "price + 2"]]}
    ["Invalid :expression reference: no expression named \"price + 2\""]

    ;; don't recurse into joins.
    {:lib/type     :mbql.stage/mbql
     :source-table 1
     :joins        [{:lib/type    :mbql/join
                     :alias       "Q1"
                     :fields      :all
                     :conditions  [[:=
                                    {:lib/uuid (str (random-uuid))}
                                    [:field {:lib/uuid (str (random-uuid))} 1]
                                    [:field {:join-alias "Q1", :lib/uuid (str (random-uuid))} 2]]]
                     :stages      [{:lib/type     :mbql.stage/mbql
                                    :source-table 3
                                    :expressions  [valid-expression]
                                    :order-by     [[:asc
                                                    {:lib/uuid (str (random-uuid))}
                                                    [:expression {:lib/uuid (str (random-uuid))} "price + 2"]]]}
                                   {:lib/type :mbql.stage/mbql}]}]}
    nil))

(defn- valid-join
  ([join-alias]
   (valid-join
    join-alias
    [:=
     {:lib/uuid (str (random-uuid))}
     [:field {:lib/uuid (str (random-uuid))} 1]
     [:field {:lib/uuid (str (random-uuid)), :join-alias join-alias} 2]]))

  ([join-alias condition]
   {:lib/type    :mbql/join
    :alias       join-alias
    :conditions  [condition]
    :stages      [{:lib/type     :mbql.stage/mbql
                   :source-table 2}]}))

(deftest ^:parallel check-join-references-test
  (are [stage errors] (= errors
                         (me/humanize (mr/explain ::lib.schema/stages stage)))
    [{:lib/type     :mbql.stage/mbql
      :source-table 1
      :joins        [(valid-join "Y")]
      :fields       [[:field {:lib/uuid (str (random-uuid)), :join-alias "Y"} 1]]}]
    nil

    [{:lib/type     :mbql.stage/mbql
      :source-table 1
      :fields       [[:field {:lib/uuid (str (random-uuid)), :join-alias "X"} 1]]}]
    ["Invalid :field reference in stage 0: no join named \"X\""]

    ;; join referencing another join: should be OK
    [{:lib/type    :mbql.stage/mbql
      :source-card 1
      :joins       [(valid-join "A" [:=
                                     {:lib/uuid (str (random-uuid))}
                                     [:field {:lib/uuid (str (random-uuid))} 1]
                                     [:field {:lib/uuid (str (random-uuid))} 2]])
                    (valid-join "B" [:=
                                     {:lib/uuid (str (random-uuid))}
                                     [:field {:lib/uuid (str (random-uuid)), :join-alias "A"} 1]
                                     [:field {:lib/uuid (str (random-uuid)), :join-alias "B"} 2]])]
      :fields      [[:field {:lib/uuid (str (random-uuid)), :join-alias "A"} 1]
                    [:field {:lib/uuid (str (random-uuid)), :join-alias "B"} 1]]}]
    nil

    ;; reference for a join from a previous stage: should be ok
    [{:lib/type    :mbql.stage/mbql
      :source-card 1
      :joins       [(valid-join "Y")]}
     {:lib/type :mbql.stage/mbql
      :fields   [[:field {:lib/uuid (str (random-uuid)), :join-alias "Y"} 1]]}]
    nil

    [{:lib/type     :mbql.stage/mbql
      :source-table 1
      :joins        [(valid-join "X")]}
     {:lib/type :mbql.stage/mbql
      :fields   [[:field {:lib/uuid (str (random-uuid)), :join-alias "Y"} 1]]}]
    ["Invalid :field reference in stage 1: no join named \"Y\""]

    ;; we have no way of knowing what sort of joins are inside a Card, so if we have a Card source query unfortunately
    ;; we're just going to have to skip validation for now.
    [{:lib/type    :mbql.stage/mbql
      :source-card 1
      :joins       [(valid-join "X")]}
     {:lib/type :mbql.stage/mbql
      :fields   [[:field {:lib/uuid (str (random-uuid)), :join-alias "Y"} 1]]}]
    nil

    ;; apparently, this is also allowed for join aliases introduced inside the joins themselves =(
    [{:lib/type    :mbql.stage/mbql
      :source-card 1
      :joins       [(assoc-in (valid-join "X") [:stages 0 :joins] [(valid-join "A")])]}
     {:lib/type :mbql.stage/mbql
      :fields   [[:field {:lib/uuid (str (random-uuid)), :join-alias "A"} 1]]}]
    nil))

(deftest ^:parallel enforce-distinct-breakouts-and-fields-test
  (let [duplicate-refs [[:field {:lib/uuid "00000000-0000-0000-0000-000000000000"} 1]
                        [:field {:lib/uuid "00000000-0000-0000-0000-000000000001"} 1]]]
    (testing #'lib.schema.util/distinct-mbql-clauses?
      (is (not (#'lib.schema.util/distinct-mbql-clauses? duplicate-refs))))
    (testing "breakouts/fields schemas"
      (are [schema error] (= error
                             (me/humanize (mr/explain schema duplicate-refs)))
        ::lib.schema/breakouts ["values must be distinct MBQL clauses ignoring namespaced keys and type info: ([:field {} 1] [:field {} 1])"]
        ::lib.schema/fields    ["values must be distinct MBQL clauses ignoring namespaced keys and type info: ([:field {} 1] [:field {} 1])"]))
    (testing "stage schema"
      (are [k error] (= error
                        (me/humanize (mr/explain ::lib.schema/stage {:lib/type :mbql.stage/mbql, k duplicate-refs})))
        :breakout {:breakout ["values must be distinct MBQL clauses ignoring namespaced keys and type info: ([:field {} 1] [:field {} 1])"]}
        :fields   {:fields ["values must be distinct MBQL clauses ignoring namespaced keys and type info: ([:field {} 1] [:field {} 1])"]}))))

(deftest ^:parallel normalize-query-test
  (let [normalized (lib.normalize/normalize
                    ::lib.schema/query
                    {:stages [{:lib/type     :mbql.stage/mbql
                               :source-table 1
                               :aggregation  [[:count {:name "count"}]]
                               :breakout     [[:field {:temporal-unit :quarter} 2]
                                              [:field {:temporal-unit :day-of-week} 2]]
                               :order-by     [[:asc {} [:field {:temporal-unit :quarter} 2]]
                                              [:asc {} [:field {:temporal-unit :day-of-week} 2]]]}]})]
    (is (not (me/humanize (mr/explain ::lib.schema/query normalized))))))

(deftest ^:parallel normalize-fields-breakouts-deduplicate-test
  (doseq [schema [::lib.schema/fields
                  ::lib.schema/breakouts]]
    (testing (str "normalizing " (name schema) " should remove duplicates")
      (let [fields [[:field {:lib/uuid "00000000-0000-0000-0000-000000000000", :base-type :type/Integer} 100]
                    [:field {:lib/uuid "00000000-0000-0000-0000-000000000001", :base-type :type/Integer} 101]
                    [:field {:lib/uuid "00000000-0000-0000-0000-000000000002", :base-type :type/Number} 101]
                    [:field {:lib/uuid "00000000-0000-0000-0000-000000000003", :base-type :type/Integer, :temporal-unit :month} 101]]]
        (is (= [[:field {:lib/uuid "00000000-0000-0000-0000-000000000000", :base-type :type/Integer} 100]
                [:field {:lib/uuid "00000000-0000-0000-0000-000000000001", :base-type :type/Integer} 101]
                ;; ok because it has a different temporal unit
                [:field {:lib/uuid "00000000-0000-0000-0000-000000000003", :base-type :type/Integer, :temporal-unit :month} 101]]
               (lib/normalize schema fields)))))))

(deftest ^:parallel normalize-stage-infer-type-test
  (are [stage expected] (= expected
                           (lib/normalize ::lib.schema/stage stage))
    {:source-table 10}
    {:lib/type :mbql.stage/mbql, :source-table 10}

    {:source-card 10}
    {:lib/type :mbql.stage/mbql, :source-card 10}

    {:native "SELECT *"}
    {:lib/type :mbql.stage/native, :native "SELECT *"}

    ;; if we can't infer the type, return the stage as-is
    {:breakout [[:field {:lib/uuid "00000000-0000-0000-0000-000000000000"} 1]]}
    {:breakout [[:field {:lib/uuid "00000000-0000-0000-0000-000000000000"} 1]]}))

(deftest ^:parallel normalize-stages-add-subsequent-stage-types-test
  (are [stages expected] (= expected
                            (lib/normalize ::lib.schema/stages stages))
    ;; add `:lib/type` to subsequent stages automatically
    [{:source-table 1} {}]
    [{:lib/type :mbql.stage/mbql, :source-table 1}
     {:lib/type :mbql.stage/mbql}]

    [{:source-table 1}
     {:breakout [[:field {:lib/uuid "00000000-0000-0000-0000-000000000000"} 1]]}]
    [{:lib/type :mbql.stage/mbql, :source-table 1}
     {:lib/type :mbql.stage/mbql, :breakout [[:field {:lib/uuid "00000000-0000-0000-0000-000000000000"} 1]]}]

    ;; don't stomp on existing `:lib/type` even if it's wrong
    [{:source-table 1} {:lib/type :mbql.stage/native}]
    [{:lib/type :mbql.stage/mbql, :source-table 1}
     {:lib/type :mbql.stage/native}]

    [{:source-table 1} {"lib/type" :mbql.stage/native}]
    [{:lib/type :mbql.stage/mbql, :source-table 1}
     {:lib/type :mbql.stage/native}]))

(deftest ^:parallel normalize-remove-disallowed-keys-test
  (is (= {:source-table 1, :lib/type :mbql.stage/mbql}
         (lib/normalize ::lib.schema/stage {:source-table 1, :type "query"}))))

(deftest ^:parallel remove-empty-stage-metadata-test
  (is (= {:lib/type :mbql/query
          :database 1493
          :stages   [{:template-tags [{:id "6c3d5730-6f9b-4bd6-ae25-3496e8b95011", :type :text, :name "x", :display-name "X"}]
                      :lib/type      :mbql.stage/native
                      :native        "update users set name = 'foo' where id = {{x}}"}]}
         (lib/normalize
          '{:lib/type "mbql/query"
            :database 1493
            :stages   ({:template-tags      {:x {:id "6c3d5730-6f9b-4bd6-ae25-3496e8b95011", :type "text", :name "x", :display-name "X"}}
                        :lib/type           "mbql.stage/native"
                        :lib/stage-metadata nil
                        :native             "update users set name = 'foo' where id = {{x}}"})}))))

(deftest ^:parallel first-mbql-stage-cannot-be-empty-test
  (is (= {:stages [["Initial MBQL stage must have exactly one of :source-table, :source-card, :source-cte, or :source-sequence"]]}
         (me/humanize (mr/explain ::lib.schema/query
                                  {:lib/type :mbql/query, :database 2378, :stages [{:lib/type :mbql.stage/mbql}]})))))

;; these two queries are taken from the representations repository
(def basic-external-query
  {:lib/type :mbql/query
   :database "Sample Database"
   :stages [{:lib/type :mbql.stage/mbql
             :source-table ["Sample Database" "PUBLIC" "ORDERS"]
             :aggregation [[:sum {} [:field {:base-type :type/Float}
                                     ["Sample Database" "PUBLIC" "ORDERS" "TOTAL"]]]]}]})

(def native-external-query
  {:lib/type :mbql/query
   :database "Sample Database"
   :stages
   [{:lib/type :mbql.stage/native
     :native "SELECT *
                FROM ORDERS
               WHERE TOTAL > {{min_total}}
                 AND CREATED_AT > {{after_date}}
                 AND USER_ID = {{user_id}}
                 AND {{is_active}}"
     :template-tags [{:type :number
                      :name "min_total"
                      :id "aa000001-0000-0000-0000-000000000001"
                      :display-name "Minimum Total"
                      :default 50
                      :required true}
                     {:type :date
                      :name "after_date"
                      :id "aa000002-0000-0000-0000-000000000002"
                      :display-name "After Date"
                      :default "2024-01-01"}
                     {:type :text
                      :name "user_id"
                      :id "aa000003-0000-0000-0000-000000000003"
                      :display-name "User ID"
                      :default "1"}
                     {:type :boolean
                      :name "is_active"
                      :id "aa000004-0000-0000-0000-000000000004"
                      :display-name "Is Active"
                      :default true}]}]})

(deftest ^:parallel external-test
  ;; this one is not valid according to the internal schema because it
  ;; uses a string tuple for the field instead of an integer.
  (is (mr/explain ::lib.schema/query basic-external-query))
  ;; if these fail, it's likely because the :mbql.clause/field or ::common/options
  ;; schemas changed; see the comment in ::lib.schema/external-query for details.
  (is (not (me/humanize (mr/explain ::lib.schema/external-query
                                    basic-external-query))))
  (is (not (me/humanize (mr/explain ::lib.schema/external-query
                                    native-external-query)))))

(deftest ^:parallel normalize-query-drop-limit-in-stage-with-page-test
  (testing "If a query has `:page` we should drop `:limit` since the two conflict during normalization"
    (let [stage {:lib/type     :mbql.stage/mbql
                 :source-table (:id (meta/table-metadata :venues))
                 :page         {:page 1, :items 15}
                 :limit        20}]
      (is (=? {:page  {:page 1, :items 15}
               :limit (symbol "nil #_\"key is not present.\"")}
              (lib/normalize ::lib.schema/stage stage))))))

(deftest ^:parallel normalize-template-tags-map-to-vector-test
  (testing "Template tags should get transformed from a map to a vector; preserve `:name` from map keys"
    (let [query      {:lib/type :mbql/query
                      :stages   [{:lib/type :mbql.stage/native
                                  :template-tags {"parameter_0" {:widget-type  :category
                                                                 :id           "00000000-0000-0000-0000-000000000000"
                                                                 :name         "<WRONG NAME>"
                                                                 :display-name "Parameter 0"
                                                                 :type         :dimension
                                                                 :field-id     1
                                                                 :default      nil}
                                                  "parameter_1" {:widget-type  :category
                                                                 :id           "00000000-0000-0000-0000-000000000001"
                                                                 ;; (`:name` is missing)
                                                                 :display-name "Parameter 1"
                                                                 :type         :dimension
                                                                 :field-id     1
                                                                 :default      nil}}
                                  :native   "<<NATIVE QUERY>>"}]
                      :database 2}
          normalized (lib/normalize ::lib.schema/query query)]
      (is (=? {:stages   [{:template-tags [{:name "parameter_0"}
                                           {:name "parameter_1"}]
                           :lib/type      :mbql.stage/native}]
               :lib/type :mbql/query}
              normalized)))))

(defn- habit-analysis []
  {:kind              "habit"
   :base-query        (lib/query meta/metadata-provider (meta/table-metadata :orders))
   :date-range        "past30days"
   :columns.person    "USER_ID"
   :columns.timestamp "CREATED_AT"
   :habit.values      "count"
   :granularity       "week"})

(deftest ^:parallel product-analysis-kind-test
  (let [normalize (fn [analysis] (lib/normalize ::lib.schema/product-analysis analysis))
        error     (fn [analysis] (me/humanize (mr/explain ::lib.schema/product-analysis (normalize analysis))))]
    (testing "an analysis is read by its kind, sent as a string or a keyword"
      (doseq [kind ["habit" :habit]
              :let [analysis (normalize (assoc (habit-analysis) :kind kind))]]
        (is (=? {:kind :habit, :habit.values :count, :granularity :week}
                analysis))
        (is (not (mr/explain ::lib.schema/product-analysis analysis)))))
    (testing "an unknown or a missing kind is not an analysis"
      (is (= ["Invalid analysis :kind"]
             (error (assoc (habit-analysis) :kind "determination"))))
      (is (= ["Invalid analysis :kind"]
             (error (dissoc (habit-analysis) :kind)))))
    (testing "a kind requires its own settings"
      (is (=? {:habit.values ["missing required key"]}
              (error (dissoc (habit-analysis) :habit.values)))))
    (testing "a setting that no kind has is not accepted"
      (is (=? {:funnel.steps ["disallowed key"]}
              (error (assoc (habit-analysis) :funnel.steps [])))))
    (testing "a setting of another kind is not accepted"
      (let [cohorts (-> (habit-analysis)
                        (dissoc :habit.values)
                        (assoc :kind "cohorts", :cohorts.return-rule "or-later"))]
        (is (=? {:kind :cohorts, :cohorts.return-rule :or-later}
                (normalize cohorts)))
        (is (not (error cohorts)))
        (is (=? {:habit.values ["disallowed key"]}
                (error (assoc cohorts :habit.values "count"))))
        (is (=? {:cohorts.return-rule ["disallowed key"]}
                (error (assoc (habit-analysis) :cohorts.return-rule "exactly"))))
        (testing "Cohorts can show the periods after the last event, and Habit can't"
          (doseq [show? [true false]]
            (is (not (error (assoc cohorts :cohorts.show-empty-periods show?)))))
          (is (=? {:cohorts.show-empty-periods [some?]}
                  (error (assoc cohorts :cohorts.show-empty-periods "yes"))))
          (is (=? {:cohorts.show-empty-periods ["disallowed key"]}
                  (error (assoc (habit-analysis) :cohorts.show-empty-periods true)))))
        (testing "nor a granularity or a breakout that the kind doesn't have"
          (is (=? {:granularity [some?]}
                  (error (assoc cohorts :granularity "year"))))
          (is (=? {:breakout ["disallowed key"]}
                  (error (assoc cohorts :breakout nil)))))))
    (testing "the settings every kind shares are accepted"
      (is (not (error (assoc (habit-analysis)
                             :display.settings {:graph.show_values true}
                             :display.colors   {"series" "#EF8C8C"})))))))

(deftest ^:parallel source-cte-references-test
  (let [venues   (lib/query meta/metadata-provider (meta/table-metadata :venues))
        bogus    "00000000-0000-0000-0000-000000000bad"
        valid?   #(mr/validate ::lib.schema/query %)
        wrapped  (lib/wrap-as-cte venues "a")
        twice    (lib/wrap-as-cte wrapped "b")
        joined   (lib/join venues (lib/join-clause wrapped [(lib/= (meta/field-metadata :venues :id)
                                                                   (meta/field-metadata :venues :id))]))
        union    (lib/union-all [wrapped venues])]
    (testing "a query whose `:source-cte`s point at its CTEs is valid"
      (is (valid? wrapped))
      (testing "including a CTE body reading a CTE declared beside it"
        (is (valid? twice)))
      (testing "including a join reading the CTE it declares"
        (is (valid? joined)))
      (testing "including a set-operation branch reading the CTE it declares"
        (is (valid? union))))
    (testing "a `:source-cte` that points at no CTE is invalid"
      (is (= [(str "Unresolvable :source-cte #{" (pr-str bogus) "}")]
             (me/humanize (mr/explain ::lib.schema/query (assoc-in wrapped [:stages 0 :source-cte] bogus)))))
      (testing "in a CTE body"
        (is (not (valid? (assoc-in twice [:ctes 1 :query :stages 0 :source-cte] bogus)))))
      (testing "in a join"
        (is (not (valid? (assoc-in joined [:stages 0 :joins 0 :stages 0 :source-cte] bogus)))))
      (testing "in a set-operation branch"
        (is (not (valid? (assoc-in union [:set-operation :branches 0 :stages 0 :source-cte] bogus))))))
    (testing "a set-operation branch can't read a CTE of the query that holds it"
      (is (not (valid? (-> union
                           (assoc :ctes (:ctes wrapped))
                           (update-in [:set-operation :branches 0] dissoc :ctes))))))))
