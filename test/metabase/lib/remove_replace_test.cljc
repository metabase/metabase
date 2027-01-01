(ns metabase.lib.remove-replace-test
  (:require
   #?(:cljs [metabase.test-runner.assert-exprs.approximately-equal])
   [clojure.test :refer [are deftest is testing]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.fe-util :as lib.fe-util]
   [metabase.lib.field.util :as lib.field.util]
   [metabase.lib.join :as lib.join]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.remove-replace :as lib.remove-replace]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.macros :as lib.tu.macros]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(deftest ^:parallel remove-clause-order-bys-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/order-by (meta/field-metadata :venues :name))
                  (lib/order-by (meta/field-metadata :venues :price)))
        order-bys (lib/order-bys query)]
    (is (= 2 (count order-bys)))
    (is (= 1 (-> query
                 (lib/remove-clause (first order-bys))
                 (lib/order-bys)
                 count)))
    (is (nil? (-> query
                  (lib/remove-clause (first order-bys))
                  (lib/remove-clause (second order-bys))
                  (lib/order-bys))))))

(deftest ^:parallel remove-clause-filters-test
  (lib.tu.macros/with-testing-against-standard-queries query
    (let [query (-> query
                    (lib/filter (lib/= (meta/field-metadata :venues :price) 4))
                    (lib/filter (lib/= (meta/field-metadata :venues :name) "x")))
          filters (lib/filters query)]
      (is (= 2 (count filters)))
      (is (= 1 (-> query
                   (lib/remove-clause (first filters))
                   (lib/filters)
                   count)))
      (is (nil? (-> query
                    (lib/remove-clause (first filters))
                    (lib/remove-clause (second filters))
                    (lib/filters)))))))

(deftest ^:parallel remove-clause-join-conditions-test
  (testing "directly removing the final join condition throws an exception"
    (let [query (-> (lib.tu/venues-query)
                    (lib/join (lib/join-clause (lib/query meta/metadata-provider (meta/table-metadata :categories))
                                               [(lib/= (meta/field-metadata :venues :price) 4)
                                                (lib/= (meta/field-metadata :venues :name) "x")])))
          conditions (lib/join-conditions (first (lib/joins query)))]
      (is (= 2 (count conditions)))
      (is (= [(second conditions)]
             (-> query
                 (lib/remove-clause (first conditions))
                 lib/joins
                 first
                 lib/join-conditions)))
      (is (thrown-with-msg?
           #?(:clj Exception :cljs js/Error)
           #"Cannot remove the final join condition"
           (-> query
               (lib/remove-clause (first conditions))
               (lib/remove-clause (second conditions)))))))
  (testing "a cascading delete that removes the final join condition should remove the whole join (#36690)"
    (let [base   (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                     (lib/join (lib/join-clause (meta/table-metadata :products)
                                                [(lib/= (meta/field-metadata :orders :product-id)
                                                        (meta/field-metadata :products :id))]))
                     (lib/aggregate (lib/count))
                     (lib/breakout (meta/field-metadata :products :id))
                     lib/append-stage)
          cols   (lib/returned-columns base)
          id     (first cols)
          query  (lib/join base (lib/join-clause (meta/table-metadata :reviews)
                                                 [(lib/= id (meta/field-metadata :reviews :product-id))]))]
      (is (=? {:stages [{:joins       [{:conditions [[:= {} vector? vector?]]}]
                         :aggregation [[:count {}]]
                         :breakout    [[:field {} int?]]}
                        {:joins       [{:conditions [[:= {} vector? vector?]]}]
                         :aggregation (symbol "nil #_\"key is not present.\"")
                         :breakout    (symbol "nil #_\"key is not present.\"")}]}
              query))
      (is (=? {:stages [{:joins       [{:conditions [[:= {} vector? vector?]]}]
                         :aggregation [[:count {}]]
                         :breakout    (symbol "nil #_\"key is not present.\"")}
                        {:joins (symbol "nil #_\"key is not present.\"")}]}
              (lib/remove-clause query 0 (first (lib/breakouts query 0))))))))

(deftest ^:parallel remove-clause-breakout-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/aggregate (lib/count))
                  (lib/breakout (meta/field-metadata :venues :id))
                  (lib/breakout (meta/field-metadata :venues :name)))
        breakouts (lib/breakouts query)]
    (is (= 2 (count breakouts)))
    (is (=? [{:display-name "ID"}
             {:display-name "Name"}
             {:display-name "Count"}]
            (lib/returned-columns query)))
    (let [query'  (lib/remove-clause query (first breakouts))
          query'' (lib/remove-clause query' (second breakouts))]
      (is (= 1 (-> query' lib/breakouts count)))
      (is (=? [{:display-name "Name"}
               {:display-name "Count"}]
              (lib/returned-columns query')))
      (is (nil? (lib/breakouts query'')))
      (is (=? [{:display-name "Count"}]
              (lib/returned-columns query''))))
    (testing "removing with dependent should cascade"
      (is (=? {:stages [{:breakout [(second breakouts)]} (complement :filters)]}
              (-> query
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                  (lib/remove-clause 0 (first breakouts)))))
      (is (=? {:stages [{:breakout [(second breakouts)]}
                        (complement :fields)
                        (complement :filters)]}
              (-> query
                  (lib/append-stage)
                  (lib/with-fields [[:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"]])
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                  (lib/remove-clause 0 (first breakouts)))))
      (is (nil? (-> query
                    (lib/remove-clause 0 (second breakouts))
                    (lib/append-stage)
                    (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                    (lib/remove-clause 0 (first breakouts))
                    (lib/breakouts 0)))))))

(deftest ^:parallel remove-clause-fields-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/expression "myadd" (lib/+ 1 (meta/field-metadata :venues :category-id)))
                  (lib/with-fields [(meta/field-metadata :venues :id) (meta/field-metadata :venues :name)]))
        fields (lib/fields query)]
    (is (= 3 (count fields)))
    (is (= 2 (-> query
                 (lib/remove-clause (first fields))
                 (lib/fields)
                 count)))
    (is (nil? (-> query
                  (lib/remove-clause (first fields))
                  (lib/remove-clause (second fields))
                  (lib/fields))))
    (testing "removing with dependent should cascade"
      (is (=? {:stages [{:fields (rest fields)} (complement :filters)]}
              (-> query
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                  (lib/remove-clause 0 (first fields)))))
      (is (=? {:stages [{:fields (rest fields)}
                        (complement :fields)
                        (complement :filters)]}
              (-> query
                  (lib/append-stage)
                  (lib/with-fields [[:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"]])
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                  (lib/remove-clause 0 (first fields)))))
      (is (nil? (-> query
                    (lib/remove-clause 0 (second fields))
                    (lib/append-stage)
                    (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                    (lib/remove-clause 0 (first fields))
                    (lib/fields 0)))))))

(deftest ^:parallel remove-clause-join-fields-test
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :categories))
                  (lib/join (-> (lib/join-clause (lib.tu/venues-query)
                                                 [(lib/= (meta/field-metadata :venues :price) 4)])
                                (lib/with-join-fields [(meta/field-metadata :venues :price)
                                                       (meta/field-metadata :venues :id)]))))
        fields (lib/join-fields (first (lib/joins query)))]
    (is (= 2 (count fields)))
    (is (= [(second fields)]
           (-> query
               (lib/remove-clause (first fields))
               lib/joins
               first
               lib/join-fields)))
    (is (nil? (-> query
                  (lib/remove-clause (first fields))
                  (lib/remove-clause (second fields))
                  lib/joins
                  first
                  lib/join-fields)))
    (testing "removing with dependent should cascade"
      (is (=? {:stages [{:joins [{:fields [(second fields)]}]} (complement :filters)]}
              (-> query
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "Venues__PRICE"] 1))
                  (lib/remove-clause 0 (first fields)))))
      (is (=? {:stages [{:joins [{:fields [(second fields)]}]} (complement :fields) (complement :filters)]}
              (-> query
                  (lib/append-stage)
                  (lib/with-fields [[:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "Venues__PRICE"]])
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "Venues__PRICE"] 1))
                  (lib/remove-clause 0 (first fields))))))))

(deftest ^:parallel replace-clause-join-with-all-fields-test
  (testing "Joins with :all fields selected can be handled (#31858)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :categories))
                    (lib/breakout (meta/field-metadata :categories :id))
                    (lib/aggregate (lib/sum (meta/field-metadata :categories :id)))
                    (lib/join (-> (lib/join-clause (lib.tu/venues-query)
                                                   [(lib/= (meta/field-metadata :venues :category-id)
                                                           (meta/field-metadata :categories :id))])
                                  (lib/with-join-fields :all))))
          query' (lib/order-by query (lib/aggregation-ref query 0))
          aggs (lib/aggregations query')]
      (is (=? {:lib/type :mbql/query
               :stages
               [{:lib/type :mbql.stage/mbql
                 :breakout [[:field {} (meta/id :categories :id)]]
                 :aggregation [[:avg {} [:length {} [:field {} (meta/id :categories :name)]]]]
                 :joins
                 [{:lib/type :mbql/join
                   :stages [{:lib/type :mbql.stage/mbql, :source-table (meta/id :venues)}]
                   :conditions [[:= {}
                                 [:field {:join-alias "Venues"} (meta/id :venues :category-id)]
                                 [:field {} (meta/id :categories :id)]]]
                   ;; No :fields :all because it gets removed on joins when there are aggregations/breakouts.
                   :fields (symbol "nil #_\"key is not present.\"")
                   :alias "Venues"}]}]}
              (lib/replace-clause query'
                                  (first aggs)
                                  (lib/avg (lib/length (meta/field-metadata :categories :name)))))))))

(deftest ^:parallel remove-clause-aggregation-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/aggregate (lib/sum (meta/field-metadata :venues :id)))
                  (lib/aggregate (lib/sum (meta/field-metadata :venues :price))))
        aggregations (lib/aggregations query)]
    (is (= 2 (count aggregations)))
    (is (= 1 (-> query
                 (lib/remove-clause (first aggregations))
                 (lib/aggregations)
                 count)))
    (is (nil? (-> query
                  (lib/remove-clause (first aggregations))
                  (lib/remove-clause (second aggregations))
                  (lib/aggregations))))
    (testing "removing with dependent should cascade"
      (is (=? {:stages [{:aggregation [(second aggregations)] :order-by (symbol "nil #_\"key is not present.\"")}
                        (complement :filters)]}
              (-> query
                  (as-> <> (lib/order-by <> (lib/aggregation-ref <> 0)))
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "sum"] 1))
                  (lib/remove-clause 0 (first aggregations))))))))

(defn- by-desired-alias
  [columns desired-alias]
  (let [columns (into []
                      (lib.field.util/add-source-and-desired-aliases-xform (lib/query meta/metadata-provider (meta/table-metadata :venues)))
                      columns)]
    (m/find-first (comp #{desired-alias} :lib/desired-column-alias) columns)))

(deftest ^:parallel remove-clause-aggregation-with-ref-test
  (testing "removing an aggregation removes references in order-by (#12625)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/aggregate (lib/count))
                    (lib/aggregate (lib/sum (meta/field-metadata :orders :total)))
                    (lib/aggregate (lib/sum (meta/field-metadata :orders :subtotal)))
                    (as-> $q (lib/order-by $q (lib/aggregation-ref $q 2))))
          aggregations (lib/aggregations query)]
      (is (=? {:stages [(complement :order-by)]}
              (lib/remove-clause query (last aggregations))))
      (let [query (lib/append-stage query)
            sum-col (by-desired-alias (lib/visible-columns query) "sum_2")
            query (lib/order-by query sum-col)]
        (is (=? {:stages [(complement :order-by) (complement :order-by)]}
                (lib/remove-clause query 0 (last aggregations))))))))

(deftest ^:parallel remove-clause-adjust-ref-names-test
  (testing "Field identifiers of same name field refs are adjusted on field removal"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/aggregate (lib/sum (meta/field-metadata :orders :total)))
                    (lib/aggregate (lib/sum (meta/field-metadata :orders :subtotal)))
                    (lib/breakout (meta/field-metadata :orders :user-id))
                    lib/append-stage)
          [a0-column a1-column] (-> query
                                    lib/visible-columns
                                    (->> (filter #(= (:name %) "sum"))))
          _ (is (=? {:name "sum", :lib/source-column-alias "sum"}
                    a0-column))
          _ (is (=? {:name "sum", :lib/source-column-alias "sum_2"}
                    a1-column))
          query (-> query
                    (lib/expression "xix" (lib/ref a0-column))
                    (lib/expression "yiy" (lib/ref a1-column)))
          a0-ref (first (lib/aggregations query 0))]
      (testing "Base: Second stage field refs are identified as sum and sum_2"
        (is (=? {:stages [{:lib/type :mbql.stage/mbql,
                           :aggregation [[:sum {} [:field {} (meta/id :orders :total)]]
                                         [:sum {} [:field {} (meta/id :orders :subtotal)]]]
                           :breakout [[:field {} (meta/id :orders :user-id)]]}
                          {:lib/type :mbql.stage/mbql,
                           :expressions
                           [[:field
                             {:base-type :type/Float
                              :effective-type :type/Float
                              :lib/expression-name "xix"}
                             "sum"]
                            [:field
                             {:base-type :type/Float
                              :effective-type :type/Float
                              :lib/expression-name "yiy"}
                             "sum_2"]]}]}
                query)))
      (testing "Second stage field ref indetifier is adjusted from sum_2 to sum."
        (is (=? {:stages [{:lib/type :mbql.stage/mbql,
                           :aggregation [[:sum {} [:field {} (meta/id :orders :subtotal)]]]
                           :breakout [[:field {} (meta/id :orders :user-id)]]}
                          {:lib/type :mbql.stage/mbql,
                           :expressions
                           [[:field
                             {:base-type :type/Float
                              :effective-type :type/Float
                              :lib/expression-name "yiy"}
                             "sum"]]}]}
                (lib/remove-clause query 0 a0-ref)))))))

(deftest ^:parallel remove-clause-expression-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/expression "a" (meta/field-metadata :venues :id))
                  (lib/expression "b" (meta/field-metadata :venues :price)))
        [expr-a expr-b :as expressions] (lib/expressions query)]
    (is (= 2 (count expressions)))
    (is (= 1 (-> query
                 (lib/remove-clause expr-a)
                 (lib/expressions)
                 count)))
    (is (nil? (-> query
                  (lib/remove-clause expr-a)
                  (lib/remove-clause expr-b)
                  (lib/expressions))))
    (testing "removing with dependent should cascade"
      (is (=? {:stages [{:expressions [expr-b] :order-by (symbol "nil #_\"key is not present.\"")}
                        (complement :filters)]}
              (-> query
                  (as-> <> (lib/order-by <> (lib/expression-ref <> "a")))
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "a"] 1))
                  (lib/remove-clause 0 expr-a)))))))

(deftest ^:parallel remove-clause-expression-used-in-aggregation-and-breakout-test
  (let [query (as-> (lib/query meta/metadata-provider (meta/table-metadata :orders)) q
                (lib/expression q "Item price" 1.23)
                (lib/aggregate q (lib/sum (lib/expression-ref q "Item price")))
                (lib/breakout q (lib/expression-ref q "Item price"))
                (lib/append-stage q))]
    (is (=? {:stages [{:expressions (symbol "nil #_\"key is not present.\"")
                       :aggregation (symbol "nil #_\"key is not present.\"")
                       :breakout    (symbol "nil #_\"key is not present.\"")}]}
            (lib/remove-clause query 0 (first (lib/expressions query 0)))))))

(deftest ^:parallel remove-clause-expression-used-in-fields-and-aggregation-test
  (let [query             (as-> (lib/query meta/metadata-provider (meta/table-metadata :orders)) q
                            (lib/with-fields q [(meta/field-metadata :orders :id)])
                            (lib/expression q "column1" (lib/> (meta/field-metadata :orders :subtotal) 100))
                            (lib/expression q "column2" (lib/case [[(lib/expression-ref q "column1") 0]]
                                                          (meta/field-metadata :orders :total)))
                            (lib/aggregate q (lib/sum (lib/expression-ref q "column2")))
                            (lib/append-stage q))
        [column1 column2] (lib/expressions query 0)]
    (testing "Removing a custom column removes the custom column that uses it, and the aggregation of that one (#88598)"
      (is (=? {:stages [{:fields      [[:field {} (meta/id :orders :id)]]
                         :expressions (symbol "nil #_\"key is not present.\"")
                         :aggregation (symbol "nil #_\"key is not present.\"")}
                        {}]}
              (lib/remove-clause query 0 column1))))
    (testing "Removing a custom column used in an aggregation removes the aggregation (#88598)"
      (is (=? {:stages [{:fields      [[:field {} (meta/id :orders :id)]
                                       [:expression {} "column1"]]
                         :expressions [column1]
                         :aggregation (symbol "nil #_\"key is not present.\"")}
                        {}]}
              (lib/remove-clause query 0 column2))))))

(deftest ^:parallel remove-clause-aggregation-used-in-other-aggregations-test
  (let [query (as-> (lib/query meta/metadata-provider (meta/table-metadata :orders)) q
                (lib/aggregate q (lib/sum (meta/field-metadata :orders :total)))
                (lib/aggregate q (lib/+ (lib/aggregation-ref q 0) 1))
                (lib/aggregate q (lib/* (lib/aggregation-ref q 0) 2))
                (lib/breakout q (meta/field-metadata :orders :product-id))
                (lib/append-stage q))]
    (is (=? {:stages [{:aggregation (symbol "nil #_\"key is not present.\"")
                       :breakout    [[:field {} (meta/id :orders :product-id)]]}
                      {}]}
            (lib/remove-clause query 0 (first (lib/aggregations query 0)))))))

(deftest ^:parallel replace-clause-order-by-test
  (binding [lib.schema.expression/*suppress-expression-type-check?* true]
    (let [query (-> (lib.tu/venues-query)
                    (lib/filter (lib/= "myvenue" (meta/field-metadata :venues :name)))
                    (lib/order-by (meta/field-metadata :venues :name))
                    (lib/order-by (meta/field-metadata :venues :price)))
          order-bys (lib/order-bys query)]
      (is (= 2 (count order-bys)))
      (let [replaced (-> query
                         (lib/replace-clause (first order-bys) (lib/order-by-clause (meta/field-metadata :venues :id))))
            replaced-order-bys (lib/order-bys replaced)]
        (is (not= order-bys replaced-order-bys))
        (is (=? [:asc {} [:field {} (meta/id :venues :id)]]
                (first replaced-order-bys)))
        (is (= 2 (count replaced-order-bys)))
        (is (= (second order-bys) (second replaced-order-bys)))))))

(deftest ^:parallel replace-clause-filters-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/filter (lib/= (meta/field-metadata :venues :name) "myvenue"))
                  (lib/filter (lib/= (meta/field-metadata :venues :price) 2)))
        filters (lib/filters query)]
    (is (= 2 (count filters)))
    (let [replaced (-> query
                       (lib/replace-clause (first filters) (lib/= (meta/field-metadata :venues :id) 1)))
          replaced-filters (lib/filters replaced)]
      (is (not= filters replaced-filters))
      (is (=? [:= {} [:field {} (meta/id :venues :id)] 1]
              (first replaced-filters)))
      (is (= 2 (count replaced-filters)))
      (is (= (second filters) (second replaced-filters))))))

(deftest ^:parallel replace-clause-join-conditions-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/join (lib/join-clause (lib/query meta/metadata-provider (meta/table-metadata :categories))
                                             [(lib/= (meta/field-metadata :venues :price) 4)])))
        conditions (lib/join-conditions (first (lib/joins query)))]
    (is (= 1 (count conditions)))
    (let [replaced (-> query
                       (lib/replace-clause (first conditions) (lib/= (meta/field-metadata :venues :id) 1)))
          replaced-conditions (lib/join-conditions (first (lib/joins replaced)))]
      (is (not= conditions replaced-conditions))
      (is (=? [:= {} [:field {} (meta/id :venues :id)] 1]
              (first replaced-conditions)))
      (is (= 1 (count replaced-conditions)))
      (is (= (second conditions) (second replaced-conditions))))))

(deftest ^:parallel replace-clause-join-fields-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/join
                   (-> (lib/join-clause (lib/query meta/metadata-provider (meta/table-metadata :categories))
                                        [(lib/= (meta/field-metadata :venues :price) 4)])
                       (lib/with-join-fields
                         [(meta/field-metadata :categories :id)]))))
        fields (lib/join-fields (first (lib/joins query)))]
    (is (= 1 (count fields)))
    (let [replaced (-> query
                       (lib/replace-clause (first fields) (meta/field-metadata :categories :name)))
          replaced-fields (lib/join-fields (first (lib/joins replaced)))]
      (is (not= fields replaced-fields))
      (is (=? [:field {} (meta/id :categories :name)]
              (first replaced-fields)))
      (is (= 1 (count fields)))
      (is (= 1 (count replaced-fields))))))

(deftest ^:parallel replace-clause-breakout-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/breakout (meta/field-metadata :venues :id))
                  (lib/breakout (meta/field-metadata :venues :name)))
        breakouts (lib/breakouts query)
        replaced (-> query
                     (lib/replace-clause (first breakouts) (meta/field-metadata :venues :price)))
        replaced-breakouts (lib/breakouts replaced)]
    (is (= 2 (count breakouts)))
    (is (=? [:field {} (meta/id :venues :price)]
            (first replaced-breakouts)))
    (is (not= breakouts replaced-breakouts))
    (is (= 2 (count replaced-breakouts)))
    (is (= (second breakouts) (second replaced-breakouts)))
    (testing "replacing with dependent should cascade"
      (is (=? {:stages [{:breakout [[:field {} (meta/id :venues :price)] (second breakouts)]}
                        (complement :filters)]}
              (-> query
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                  (lib/replace-clause 0 (first breakouts) (meta/field-metadata :venues :price)))))
      (is (not= breakouts (-> query
                              (lib/append-stage)
                              (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                              (lib/replace-clause 0 (second breakouts) (meta/field-metadata :venues :price))
                              (lib/breakouts 0)))))))

(deftest ^:parallel replace-clause-breakout-test-2
  (testing "should ignore duplicate breakouts"
    (let [id-column    (meta/field-metadata :venues :id)
          price-column (meta/field-metadata :venues :price)
          query        (-> (lib.tu/venues-query)
                           (lib/breakout id-column)
                           (lib/breakout price-column))
          breakouts    (lib/breakouts query)]
      (is (= query
             (lib/replace-clause query (first breakouts) price-column))))))

(deftest ^:parallel replace-clause-breakout-test-3
  (testing "should ignore duplicate breakouts with the same temporal bucket when converting from legacy MBQL"
    (let [column (meta/field-metadata :people :birth-date)
          ;; legacy MBQL, written by hand: this test is about converting it
          query  (lib/query meta/metadata-provider
                            {:database (meta/id)
                             :type     :query
                             :query    {:source-table (meta/id :people)
                                        :breakout     [[:field
                                                        (meta/id :people :birth-date)
                                                        {:base-type :type/Date, :temporal-unit :year}]
                                                       [:field
                                                        (meta/id :people :birth-date)
                                                        {:base-type :type/Date, :temporal-unit :month}]]}})]
      (is (= query
             (lib/replace-clause query
                                 (first (lib/breakouts query))
                                 (lib/with-temporal-bucket column :month)))))))

(deftest ^:parallel replace-clause-fields-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/with-fields [(meta/field-metadata :venues :id) (meta/field-metadata :venues :name)]))
        fields (lib/fields query)
        replaced (-> query
                     (lib/replace-clause (first fields) (meta/field-metadata :venues :price)))
        replaced-fields (lib/fields replaced)]
    (is (= 2 (count fields)))
    (is (=? [:field {} (meta/id :venues :price)]
            (first replaced-fields)))
    (is (not= fields replaced-fields))
    (is (= 2 (count replaced-fields)))
    (is (= (second fields) (second replaced-fields)))
    (testing "replacing with dependent should cascade"
      (is (=? {:stages [{:fields [[:field {} (meta/id :venues :price)] (second fields)]}
                        (complement :filters)]}
              (-> query
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                  (lib/replace-clause 0 (first fields) (meta/field-metadata :venues :price)))))
      (is (not= fields (-> query
                           (lib/append-stage)
                           (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "ID"] 1))
                           (lib/replace-clause 0 (second fields) (meta/field-metadata :venues :price))
                           (lib/fields 0)))))))

(deftest ^:parallel replace-clause-aggregation-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/aggregate (lib/sum (meta/field-metadata :venues :id)))
                  (lib/aggregate (lib/distinct (meta/field-metadata :venues :name))))
        aggregations (lib/aggregations query)
        replaced (-> query
                     (lib/replace-clause (first aggregations) (lib/sum (meta/field-metadata :venues :price))))
        replaced-aggregations (lib/aggregations replaced)]
    (is (= 2 (count aggregations)))
    (is (=? [:sum {} [:field {} (meta/id :venues :price)]]
            (first replaced-aggregations)))
    (is (not= aggregations replaced-aggregations))
    (is (= 2 (count replaced-aggregations)))
    (is (= (second aggregations) (second replaced-aggregations)))
    (testing "replacing with dependent should cascade keeping valid parts"
      (let [query' (-> query
                       (as-> <> (lib/aggregate <> (lib/with-expression-name (lib/aggregation-ref <> 0) "expr")))
                       (lib/append-stage)
                       (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "sum"] 1))
                       (lib/replace-clause 0 (first aggregations) (lib/max (meta/field-metadata :venues :price))))
            agg0-id (get-in query' [:stages 0 :aggregation 0 1 :lib/uuid])]
        (is (=? {:stages [{:aggregation [[:max {:lib/uuid string?} [:field {} (meta/id :venues :price)]]
                                         (second aggregations)
                                         [:aggregation {:name "expr", :display-name "expr"} string?]]}
                          {:filters [[:= {} [:field {} "max"] 1]]}]}
                query'))
        (is (string? agg0-id))
        (is (= agg0-id (get-in query' [:stages 0 :aggregation 2 2])))))
    (testing "replacing with dependent should cascade removing invalid parts"
      (binding [lib.schema.expression/*suppress-expression-type-check?* false]
        (is (=? {:stages [{:aggregation [[:sum {} [:field {} (meta/id :products :id)]]
                                         [:max {} [:field {} (meta/id :products :price)]]]}
                          (fn [stage] (not-any? stage [:filters :expressions]))]}
                (-> (lib/query meta/metadata-provider (meta/table-metadata :products))
                    (lib/aggregate (lib/sum (meta/field-metadata :products :id)))
                    (lib/aggregate (lib/max (meta/field-metadata :products :created-at)))
                    (lib/append-stage)
                    (as-> <>
                          (lib/expression <> "max month" (lib/get-month (lib/ref (m/find-first (comp #{"max"} :name)
                                                                                               (lib/orderable-columns <>)))))
                      (lib/filter <> (lib/= (lib/ref (m/find-first (comp #{"max month"} :name)
                                                                   (lib/filterable-columns <>)))
                                            1))
                      (lib/replace-clause <> 0
                                          (second (lib/aggregations <> 0))
                                          (lib/max (meta/field-metadata :products :price)))))))))))

(deftest ^:parallel replace-metric-test
  (testing "replacing with metric should work"
    (let [metadata-provider (lib.tu/mock-metadata-provider
                             meta/metadata-provider
                             {:cards [{:id          100
                                       :name        "Sum of Cans"
                                       :database-id (meta/id)
                                       :table-id    (meta/id :venues)
                                       :dataset-query
                                       (-> (lib.tu/venues-query)
                                           (lib/filter (lib/= (meta/field-metadata :venues :price) 4))
                                           (lib/aggregate (lib/sum (meta/field-metadata :venues :price))))
                                       :description "Number of toucans plus number of pelicans"
                                       :type :metric}]})
          query (-> (lib/query metadata-provider (lib.metadata/card metadata-provider 100))
                    (lib/aggregate (lib/count)))]
      (is (=? {:stages [{:aggregation [[:metric {:lib/uuid string?} 100]
                                       [:count {:lib/uuid string?}]]}]}
              query))
      (is (=? {:stages [{:aggregation [[:metric {:lib/uuid string?} 100]
                                       [:metric {:lib/uuid string?} 100]]}]}
              (lib/replace-clause
               query
               (second (lib/aggregations query))
               (or (first (lib/available-metrics query))
                   (throw (ex-info "lib/available-metrics is unexpectedly empty" {:query query}))))))
      (is (=? {:stages [{:aggregation [[:count {:lib/uuid string?}]
                                       [:metric {:lib/uuid string?} 100]]}]}
              (-> query
                  (lib/replace-clause
                   (second (lib/aggregations query))
                   (or (first (lib/available-metrics query))
                       (throw (ex-info "lib/available-metrics is unexpectedly empty" {:query query}))))
                  (as-> $q (lib/replace-clause $q (first (lib/aggregations $q)) (lib/count)))))))))

(deftest ^:parallel replace-segment-test
  (testing "replacing with segment should work"
    (let [metadata-provider (lib.tu/mock-metadata-provider
                             meta/metadata-provider
                             {:segments  [{:id          100
                                           :name        "Price is 4"
                                           :definition  {:source-table (meta/id :venues)
                                                         :filter
                                                         [:= [:field (meta/id :venues :price) nil] 4]}
                                           :table-id    (meta/id :venues)}
                                          {:id          200
                                           :name        "Price is 5"
                                           :definition  {:source-table (meta/id :venues)
                                                         :filter
                                                         [:= [:field (meta/id :venues :price) nil] 5]}
                                           :table-id    (meta/id :venues)}]})
          query (-> (lib/query metadata-provider (meta/table-metadata :venues))
                    (lib/filter (lib/segment 100)))]
      (is (=? {:stages [{:filters [[:segment {:lib/uuid string?} 200]]}]}
              (lib/replace-clause
               query
               (first (lib/filters query))
               (second (lib/available-segments query))))))))

(deftest ^:parallel replace-clause-expression-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/expression "a" (meta/field-metadata :venues :id))
                  (lib/expression "b" (meta/field-metadata :venues :name)))
        [expr-a expr-b :as expressions] (lib/expressions query)
        replaced (-> query
                     (lib/replace-clause expr-a (meta/field-metadata :venues :price)))
        [_repl-expr-a repl-expr-b :as replaced-expressions] (lib/expressions replaced)]
    (is (= 2 (count expressions)))
    (is (=? [[:field {:lib/expression-name "a"} (meta/id :venues :price)]
             expr-b]
            replaced-expressions))
    (is (not= expressions replaced-expressions))
    (is (= 2 (count replaced-expressions)))
    (is (= expr-b repl-expr-b))
    (testing "replacing with an aggregation dependent should drop the aggregation"
      (is (=? {:stages [{:aggregation (symbol "nil #_\"key is not present.\"")
                         :expressions [[:field {:lib/expression-name "a"} (meta/id :venues :price)]
                                       expr-b]}]}
              (-> query
                  (as-> <> (lib/aggregate <> (lib/sum (lib/expression-ref <> "a"))))
                  (lib/replace-clause 0 expr-a (meta/field-metadata :venues :price))))))
    (testing "replacing with a later-stage dependent should drop the later-stage reference"
      (is (=? {:stages [{:expressions [[:field {:lib/expression-name "a"} (meta/id :venues :price)]
                                       expr-b]}
                        (complement :filters)]}
              (-> query
                  (as-> <> (lib/with-fields <> [(lib/expression-ref <> "a")]))
                  (lib/append-stage)
                  (lib/filter (lib/= [:field {:lib/uuid (str (random-uuid)) :base-type :type/Integer} "a"] 1))
                  (lib/replace-clause 0 expr-a (meta/field-metadata :venues :price))))))
    (testing "replace with literal expression"
      (is (=? {:stages [{:expressions [[:value {:lib/expression-name "a" :effective-type :type/Integer} 999]
                                       expr-b]}]}
              (-> query
                  (lib/replace-clause 0 expr-a 999)))))))

(deftest ^:parallel replace-clause-expression-used-in-breakout-test
  (let [query    (-> (lib.tu/venues-query)
                     (lib/expression "a" (lib/+ (meta/field-metadata :venues :name) 7))
                     (as-> $q (lib/breakout $q -1 (lib/expression-ref $q -1 "a"))))
        [expr]   (lib/expressions query)
        edited   (lib/replace-clause query -1 expr (lib/with-expression-name expr "b"))]
    (is (=? [{:lib/expression-name "b"}]
            (map lib.options/options (lib/expressions edited))))
    (is (=? [[:expression {} "b"]]
            (lib/breakouts edited)))))

(defn- expression-column
  [query expression-name]
  (m/find-first (comp #{expression-name} :name) (lib/breakoutable-columns query)))

(defn- next-day-query
  "Orders with a `Next day` date expression grouped by `unit`."
  [unit]
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                  (lib/expression "Next day" (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day)))]
    (lib/breakout query (lib/with-temporal-bucket (expression-column query "Next day") unit))))

(defn- replace-first-expression
  [query replacement new-name]
  (lib/replace-clause query 0 (first (lib/expressions query 0)) (lib/with-expression-name replacement new-name)))

(defn- rename-next-day
  "Replace the `Next day` expression of stage 0 with `replacement`, or with itself, under the name `Tomorrow`."
  [query replacement]
  (replace-first-expression query (or replacement (first (lib/expressions query 0))) "Tomorrow"))

(defn- unbucketed? [options]
  (not (contains? options :temporal-unit)))

(defn- unbucketed-integer? [options]
  (and (unbucketed? options)
       (= (:effective-type options) :type/Integer)))

(defn- expression-names [query stage-number]
  (map (comp :lib/expression-name lib.options/options) (lib/expressions query stage-number)))

(deftest ^:parallel replace-expression-keeps-bucketing-of-references-test
  (let [base-query (-> (next-day-query :month)
                       lib/append-stage
                       (as-> $q (lib/breakout $q (lib/with-temporal-bucket (expression-column $q "Next day") :year))))
        query      (-> base-query
                       (as-> $q (lib/filter $q 0 (lib/> (lib/with-temporal-bucket (lib/expression-ref $q 0 "Next day") :month)
                                                        "2026-01-01")))
                       (as-> $q (lib/breakout $q (lib/with-temporal-bucket (expression-column $q "Next day") :month-of-year)))
                       (as-> $q (lib/filter $q (lib/< (expression-column $q "Next day") "2026-03-15"))))
        renamed    (rename-next-day query nil)
        retyped    (rename-next-day base-query (lib/+ (meta/field-metadata :orders :total) 1))]
    (testing "a replacement of the same type keeps the bucketing of each reference, in this and later stages"
      (is (=? [[:expression {:temporal-unit :month} "Tomorrow"]] (lib/breakouts renamed 0)))
      (is (=? [[:> {} [:expression {:temporal-unit :month} "Tomorrow"] "2026-01-01"]] (lib/filters renamed 0)))
      (is (=? [[:field {:temporal-unit :year} "Tomorrow"]
               [:field {:temporal-unit :month-of-year, :effective-type :type/Integer} "Tomorrow"]]
              (lib/breakouts renamed 1)))
      (is (=? [[:< {} [:field unbucketed? "Tomorrow"] "2026-03-15"]] (lib/filters renamed 1))))
    (testing "a replacement of another type drops the bucketing"
      (is (=? [[:expression unbucketed? "Tomorrow"]] (lib/breakouts retyped 0)))
      (is (=? [[:field unbucketed? "Tomorrow"]] (lib/breakouts retyped 1))))))

(deftest ^:parallel replace-expression-with-extraction-unit-test
  (testing "the extraction unit of this stage is not bucketing of the later stage's references to its integer column"
    (let [query   (-> (next-day-query :month-of-year)
                      lib/append-stage
                      (as-> $q (lib/breakout $q (lib/with-binning (expression-column $q "Next day")
                                                                  {:strategy :num-bins, :num-bins 4})))
                      (as-> $q (lib/filter $q (lib/> (expression-column $q "Next day") 3))))
          renamed (rename-next-day query nil)]
      (is (=? [[:expression {:temporal-unit :month-of-year, :effective-type :type/Integer} "Tomorrow"]]
              (lib/breakouts renamed 0)))
      (is (=? [[:field #(and (unbucketed? %) (= {:strategy :num-bins, :num-bins 4} (:binning %))) "Tomorrow"]]
              (lib/breakouts renamed 1)))
      (is (=? [[:> {} [:field unbucketed? "Tomorrow"] 3]] (lib/filters renamed 1))))))

(defn- coalesce-of [query expression-name]
  (lib/coalesce (lib/expression-ref query expression-name) (lib/expression-ref query expression-name)))

(defn- dependent-expressions-query
  "Orders with custom column `A` defined as `expression`, `B` as `(definition-fn query \"A\")` and `C` as
  `(definition-fn query \"B\")`."
  [expression definition-fn]
  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
      (lib/expression "A" expression)
      (as-> $q (lib/expression $q "B" (definition-fn $q "A")))
      (as-> $q (lib/expression $q "C" (definition-fn $q "B")))))

(deftest ^:parallel replace-expression-keeps-aliases-test
  (let [quantity+1 (lib/+ (meta/field-metadata :orders :quantity) 1)
        total*2    (lib/* (meta/field-metadata :orders :total) 2)
        query      (dependent-expressions-query quantity+1 lib/expression-ref)
        query      (-> query
                       (lib/filter (lib/> (lib/expression-ref query "B") 3))
                       (lib/breakout (lib/expression-ref query "B")))]
    (doseq [[message replacement new-name operator]
            [["renamed"               (first (lib/expressions query)) "A2" :+]
             ["redefined"             total*2                         "A"  :*]
             ["renamed and redefined" total*2                         "A2" :*]]]
      (testing (str "a column that is only a reference to a " message " column is kept, with its uses")
        (let [replaced (replace-first-expression query replacement new-name)]
          (is (=? [[operator {:lib/expression-name new-name} some? some?]
                   [:expression {:lib/expression-name "B"} new-name]
                   [:expression {:lib/expression-name "C"} "B"]]
                  (lib/expressions replaced)))
          (is (=? [[:> {} [:expression {} "B"] 3]] (lib/filters replaced)))
          (is (=? [[:expression {} "B"]] (lib/breakouts replaced))))))))

(deftest ^:parallel replace-expression-keeps-bucketing-of-aliases-test
  (let [next-day (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day)
        number   (lib/+ (meta/field-metadata :orders :quantity) 1)
        query    (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                     (lib/expression "A" next-day)
                     (as-> $q (lib/expression $q "B" (lib/with-temporal-bucket (lib/expression-ref $q "A") :month))))]
    (testing "a replacement of the same type keeps the bucketing"
      (is (=? [some? [:expression {:lib/expression-name "B", :temporal-unit :month} "A2"]]
              (lib/expressions (replace-first-expression query next-day "A2")))))
    (testing "a replacement of another type drops the bucketing"
      (is (=? [some? [:expression #(and (unbucketed? %) (= (:lib/expression-name %) "B")) "A2"]]
              (lib/expressions (replace-first-expression query number "A2")))))))

(deftest ^:parallel replace-expression-keeps-later-stage-aliases-test
  (let [query   (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/expression "A" (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day))
                    lib/append-stage
                    (as-> $q (lib/expression $q "B" (expression-column $q "A")))
                    (as-> $q (lib/filter $q (lib/> (lib/expression-ref $q "B") "2026-01-01")))
                    (as-> $q (lib/breakout $q (lib/with-temporal-bucket (lib/expression-ref $q "B") :month))))
        renamed (replace-first-expression query (first (lib/expressions query 0)) "A2")]
    (testing "a later stage's column that is only a reference to a renamed column is kept, with its uses"
      (is (=? [[:field {:lib/expression-name "B"} "A2"]] (lib/expressions renamed 1)))
      (is (=? [[:> {} [:expression unbucketed? "B"] "2026-01-01"]] (lib/filters renamed 1)))
      (is (=? [[:expression {:temporal-unit :month} "B"]] (lib/breakouts renamed 1))))))

(deftest ^:parallel retype-expression-updates-indirect-references-test
  (let [next-day (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day)
        number   (lib/+ (meta/field-metadata :orders :quantity) 1)]
    (doseq [[message definition-fn] {"a plain reference"   lib/expression-ref
                                     "a larger expression" coalesce-of}]
      (testing (str "references to a column that uses a retyped column through " message)
        (let [query    (dependent-expressions-query next-day definition-fn)
              query    (-> query
                           (lib/filter (lib/not-null (lib/expression-ref query "B")))
                           (lib/breakout (lib/with-temporal-bucket (lib/expression-ref query "B") :month))
                           (lib/breakout (lib/with-temporal-bucket (lib/expression-ref query "C") :month))
                           lib/append-stage
                           (as-> $q (lib/breakout $q (lib/with-temporal-bucket (expression-column $q "C") :year))))
              retyped  (replace-first-expression query number "A2")
              same     (replace-first-expression
                        query (lib/datetime-add (meta/field-metadata :orders :created-at) 2 :day) "A2")]
          (testing "get the new type and lose their bucketing"
            (is (=? [[:not-null {} [:expression unbucketed-integer? "B"]]] (lib/filters retyped 0)))
            (is (=? [[:expression unbucketed-integer? "B"] [:expression unbucketed-integer? "C"]]
                    (lib/breakouts retyped 0)))
            (is (=? [[:field unbucketed-integer? "C"]] (lib/breakouts retyped 1))))
          (testing "keep their bucketing when the type stays the same"
            (is (=? [[:expression {:temporal-unit :month} "B"] [:expression {:temporal-unit :month} "C"]]
                    (lib/breakouts same 0)))
            (is (=? [[:field {:temporal-unit :year} "C"]] (lib/breakouts same 1)))))))))

(deftest ^:parallel retype-expression-updates-edited-expression-test
  (testing "the type stored in a definition by an earlier edit is recalculated"
    (let [query   (dependent-expressions-query (lib/+ (meta/field-metadata :orders :quantity) 1) coalesce-of)
          query   (lib/replace-clause query (second (lib/expressions query))
                                      (lib/with-expression-name (second (lib/expressions query)) "B2"))
          query   (lib/breakout query (lib/expression-ref query "B2"))
          retyped (replace-first-expression query (lib/concat "a" "b") "A")]
      (is (=? [:coalesce {:effective-type :type/Integer} some? some?]
              (second (lib/expressions query))))
      (is (=? [:coalesce {:effective-type :type/Text} some? some?]
              (second (lib/expressions retyped))))
      (is (=? [[:expression {:effective-type :type/Text} "B2"]] (lib/breakouts retyped))))))

(deftest ^:parallel retype-expression-updates-reordered-expressions-test
  (testing "references are updated when a column is defined before the columns that it uses"
    (let [query   (dependent-expressions-query (lib/+ (meta/field-metadata :orders :quantity) 1) coalesce-of)
          [a _ c] (lib/expressions query)
          query   (lib/swap-clauses query 0 a c)
          query   (lib/breakout query (lib/expression-ref query "C"))
          retyped (lib/replace-clause query a (lib/with-expression-name (lib/concat "a" "b") "A"))]
      (is (= ["C" "B" "A"] (expression-names retyped 0)))
      (is (=? [[:expression {:effective-type :type/Text} "C"]] (lib/breakouts retyped))))))

(deftest ^:parallel retype-expression-updates-later-stage-expressions-test
  (testing "references to a later stage's column that uses a retyped column"
    (let [query   (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                      (lib/expression "A" (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day))
                      lib/append-stage
                      (as-> $q (lib/expression $q "B" (lib/coalesce
                                                       (expression-column $q "A") (expression-column $q "A"))))
                      (as-> $q (lib/breakout $q (lib/with-temporal-bucket (lib/expression-ref $q "B") :month))))
          retyped (replace-first-expression query (lib/+ (meta/field-metadata :orders :quantity) 1) "A2")]
      (is (=? [[:expression unbucketed-integer? "B"]]
              (lib/breakouts retyped 1))))))

(deftest ^:parallel retype-expression-removes-conflicting-indirect-clauses-test
  (binding [lib.schema.expression/*suppress-expression-type-check?* false]
    (doseq [[message definition-fn] {"a plain reference"   lib/expression-ref
                                     "a larger expression" coalesce-of}]
      (testing (str "with type checks, clauses that do not fit the new type of " message " are removed")
        (let [query   (dependent-expressions-query (meta/field-metadata :orders :created-at) definition-fn)
              query   (-> query
                          (lib/filter (lib/not-null (lib/expression-ref query "B")))
                          (lib/filter (lib/= (lib/get-week (lib/expression-ref query "B") :iso) 3)))
              retyped (replace-first-expression query (lib/+ (meta/field-metadata :orders :quantity) 1) "A2")]
          (is (=? [[:not-null {} [:expression {:effective-type :type/Integer} "B"]]]
                  (lib/filters retyped))))))))

(defn- breakout-by-units
  [query column units]
  (reduce (fn [query unit]
            (lib/breakout query (lib/with-temporal-bucket (lib/ref column) unit)))
          query
          units))

(deftest ^:parallel retype-expression-grouped-by-several-units-test
  (doseq [[message definition-fn] {"plain references"   lib/expression-ref
                                   "larger expressions" coalesce-of}
          column-name             ["A" "B" "C"]]
    (testing (str "groupings and sorts of " column-name " that a new type makes equal are merged, with " message)
      (let [query   (dependent-expressions-query (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day)
                                                 definition-fn)
            column  (expression-column query column-name)
            query   (-> query
                        (breakout-by-units column [:month :year])
                        (lib/order-by (lib/with-temporal-bucket (lib/ref column) :month))
                        (lib/order-by (lib/with-temporal-bucket (lib/ref column) :year))
                        (lib/aggregate (lib/count)))
            retyped (replace-first-expression query (lib/+ (meta/field-metadata :orders :quantity) 1) "A")]
        (is (= ["A" "B" "C"] (expression-names retyped 0)))
        (is (=? [[:expression unbucketed? column-name]] (lib/breakouts retyped)))
        (is (=? [[:asc {} [:expression unbucketed? column-name]]] (lib/order-bys retyped)))
        (is (=? [[:count {}]] (lib/aggregations retyped)))))))

(deftest ^:parallel retype-expression-grouped-by-several-units-in-later-stage-test
  (testing "a later stage's groupings that a new type makes equal are merged"
    (let [query   (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                      (lib/expression "A" (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day))
                      lib/append-stage
                      (as-> $q (lib/expression $q "B" (lib/coalesce
                                                       (expression-column $q "A") (expression-column $q "A"))))
                      (as-> $q (breakout-by-units $q (expression-column $q "B") [:month :year])))
          retyped (replace-first-expression query (lib/+ (meta/field-metadata :orders :quantity) 1) "A")]
      (is (= ["B"] (expression-names retyped 1)))
      (is (=? [[:expression unbucketed? "B"]] (lib/breakouts retyped 1))))))

(deftest ^:parallel retype-expression-merged-groupings-used-in-later-stage-test
  (testing "a later stage keeps what uses the remaining grouping and loses what uses the merged one"
    (let [query        (dependent-expressions-query
                        (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day) lib/expression-ref)
          query        (-> query
                           (breakout-by-units (expression-column query "B") [:month :year])
                           lib/append-stage)
          [month year] (lib/filterable-columns query)
          query        (-> query
                           (lib/filter (lib/not-null month))
                           (lib/filter (lib/is-null year)))
          retyped      (replace-first-expression query (lib/+ (meta/field-metadata :orders :quantity) 1) "A")]
      (is (=? [[:not-null {} [:field unbucketed? "B"]]] (lib/filters retyped 1))))))

(deftest ^:parallel replace-expression-keeps-joined-query-references-test
  (let [next-day (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day)
        number   (lib/+ (meta/field-metadata :orders :quantity) 1)
        joined   (fn [column-name]
                   (-> (lib/query meta/metadata-provider (meta/table-metadata :products))
                       (lib/expression column-name (lib/upper (meta/field-metadata :products :category)))
                       (as-> $q (lib/filter $q (lib/= (lib/expression-ref $q column-name) "GADGET")))))
        joining  (fn [query column-name condition-column]
                   (lib/join query (-> (lib/join-clause (joined column-name)
                                                        [(lib/= (lib/expression-ref query condition-column)
                                                                (meta/field-metadata :products :created-at))])
                                       (lib/with-join-alias "P"))))
        stages   #(-> % (lib/joins 0) first :stages)
        lhs      #(-> % (lib/joins 0) first lib/join-conditions first (nth 2))]
    (testing "a joined query's reference to its own column of the same name stays the same"
      (testing "when the outer column is retyped indirectly"
        (let [query   (joining (dependent-expressions-query next-day coalesce-of) "B" "B")
              retyped (replace-first-expression query number "A")]
          (is (= (stages query) (stages retyped)))
          (is (=? [:expression {:effective-type :type/Integer} "B"] (lhs retyped)))))
      (testing "when the outer column is renamed"
        (let [query   (dependent-expressions-query next-day lib/expression-ref)
              query   (-> query
                          (lib/filter (lib/not-null (lib/expression-ref query "A")))
                          (joining "A" "A"))
              renamed (replace-first-expression query next-day "A2")]
          (is (= (stages query) (stages renamed)))
          (is (=? [:expression {} "A2"] (lhs renamed)))
          (is (=? [[:not-null {} [:expression {} "A2"]]] (lib/filters renamed))))))))

(deftest ^:parallel earlier-stage-change-keeps-joined-query-references-test
  (let [orders        (lib/query meta/metadata-provider (meta/table-metadata :orders))
        next-day      (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day)
        join-to       (fn [query joined column-name]
                        (lib/join query (-> (lib/join-clause joined
                                                             [(lib/= (expression-column query column-name)
                                                                     (meta/field-metadata :orders :quantity))])
                                            (lib/with-join-alias "J"))))
        joined-stages #(-> % (lib/joins 1) first :stages)
        lhs           #(-> % (lib/joins 1) first lib/join-conditions first (nth 2))]
    (testing "a joined query's references stay the same when an earlier stage of the outer query changes"
      (testing "by renaming a column that has the name of a joined query's column"
        (let [joined  (-> orders
                          (lib/expression "A" (lib/concat "a" "b"))
                          lib/append-stage
                          (as-> $q (lib/filter $q (lib/not-null (expression-column $q "A")))))
              query   (-> orders
                          (lib/expression "A" next-day)
                          lib/append-stage
                          (join-to joined "A"))
              renamed (replace-first-expression query next-day "A2")]
          (is (= (joined-stages query) (joined-stages renamed)))
          (is (=? [:field {} "A2"] (lhs renamed)))))
      (testing "by removing a clause"
        (let [joined  (lib/filter orders (lib/> (meta/field-metadata :orders :quantity) 1))
              query   (-> orders
                          (lib/breakout (meta/field-metadata :orders :quantity))
                          (lib/aggregate (lib/count))
                          lib/append-stage
                          (join-to joined "QUANTITY"))
              removed (lib/remove-clause query 0 (first (lib/aggregations query 0)))]
          (is (= (joined-stages query) (joined-stages removed)))
          (is (=? [:field {} "QUANTITY"] (lhs removed))))))))

(defn- join-in-next-stage
  "Append a stage to `query` that joins `joined` as `J` on `column-name` = `J.joined-column-name`, and breaks out by
  `J.joined-column-name`."
  [query column-name joined joined-column-name]
  (let [query         (lib/append-stage query)
        joined-column (-> (m/find-first (comp #{joined-column-name} :name) (lib/returned-columns joined))
                          (lib/with-join-alias "J"))
        condition     (lib/= (expression-column query column-name) joined-column)]
    (-> query
        (lib/join (lib/with-join-alias (lib/join-clause joined [condition]) "J"))
        (lib/breakout joined-column))))

(deftest ^:parallel earlier-stage-change-keeps-references-to-joined-columns-test
  (let [orders         (lib/query meta/metadata-provider (meta/table-metadata :orders))
        next-day       #(lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day)
        unjoined?      #(not (contains? % :join-alias))
        join-condition #(-> % (lib/joins 1) first lib/join-conditions first)]
    (testing "a later stage's references to a joined column stay the same when a column of the same name is"
      (let [joined (-> orders (lib/expression "A" (next-day)) lib/append-stage)
            query  (-> orders
                       (lib/expression "A" (next-day))
                       (lib/expression "B" (next-day))
                       (join-in-next-stage "B" joined "A"))]
        (doseq [[message changed]
                {"renamed" (replace-first-expression query (next-day) "A2")
                 "retyped" (replace-first-expression query (lib/+ (meta/field-metadata :orders :quantity) 1) "A")
                 "removed" (lib/remove-clause query 0 (first (lib/expressions query 0)))}]
          (testing message
            (is (=? [:= {} [:field unjoined? "B"] [:field {:join-alias "J"} "A"]] (join-condition changed)))
            (is (=? [[:field {:join-alias "J"} "A"]] (lib/breakouts changed 1))))))
      (testing "replaced as an aggregation"
        (let [counts  #(-> orders
                           (lib/aggregate (lib/count))
                           (lib/breakout (meta/field-metadata :orders :quantity)))
              query   (join-in-next-stage (counts) "QUANTITY" (lib/append-stage (counts)) "count")
              changed (lib/replace-clause query 0
                                          (first (lib/aggregations query 0))
                                          (lib/sum (meta/field-metadata :orders :total)))]
          (is (=? [:= {} [:field unjoined? "QUANTITY"] [:field {:join-alias "J"} "count"]] (join-condition changed)))
          (is (=? [[:field {:join-alias "J"} "count"]] (lib/breakouts changed 1))))))))

(deftest ^:parallel earlier-stage-change-keeps-references-to-implicitly-joined-columns-test
  (testing "a later stage's reference to an implicitly joined column stays the same when a column of the same name is"
    (let [next-day   #(lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day)
          joined-ref (lib/ensure-uuid [:field {:base-type :type/Text, :source-field (meta/id :orders :product-id)} "A"])
          query      (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                         (lib/expression "A" (next-day))
                         (lib/expression "B" (next-day))
                         lib/append-stage
                         (lib/filter (lib/not-null joined-ref)))]
      (doseq [[message changed] {"renamed" (replace-first-expression query (next-day) "A2")
                                 "removed" (lib/remove-clause query 0 (first (lib/expressions query 0)))}]
        (testing message
          (is (=? [[:not-null {} [:field {:source-field (meta/id :orders :product-id)} "A"]]]
                  (lib/filters changed 1))))))))

(deftest ^:parallel retype-expression-sorted-in-both-directions-test
  (testing "of the sorts by a column that a new type makes equal, only the first is kept"
    (let [query   (lib/expression (lib/query meta/metadata-provider (meta/table-metadata :orders))
                                  "A" (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day))
          column  (expression-column query "A")
          query   (-> query
                      (lib/order-by (lib/with-temporal-bucket (lib/ref column) :month) :asc)
                      (lib/order-by (lib/with-temporal-bucket (lib/ref column) :year) :desc))
          retyped (replace-first-expression query (lib/+ (meta/field-metadata :orders :quantity) 1) "A")]
      (is (=? [[:asc {} [:expression unbucketed? "A"]]] (lib/order-bys retyped))))))

(deftest ^:parallel retype-expression-used-in-fields-test
  (testing "fields that a new type makes equal are merged"
    (let [query   (lib/expression (lib/query meta/metadata-provider (meta/table-metadata :orders))
                                  "A" (lib/datetime-add (meta/field-metadata :orders :created-at) 1 :day))
          column  (expression-column query "A")
          query   (lib/with-fields query [(lib/with-temporal-bucket (lib/ref column) :month)
                                          (lib/with-temporal-bucket (lib/ref column) :year)])
          retyped (replace-first-expression query (lib/+ (meta/field-metadata :orders :quantity) 1) "A")]
      (is (=? [[:expression {:temporal-unit :month} "A"] [:expression {:temporal-unit :year} "A"]] (lib/fields query)))
      (is (=? [[:expression unbucketed? "A"]] (lib/fields retyped))))))

(deftest ^:parallel replace-aggregation-keeps-later-stage-aliases-test
  (let [query    (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                     (lib/aggregate (lib/sum (meta/field-metadata :orders :total)))
                     lib/append-stage
                     (as-> $q (lib/expression $q "B" (expression-column $q "sum")))
                     (as-> $q (lib/filter $q (lib/> (lib/expression-ref $q "B") 3))))
        replaced (lib/replace-clause query 0
                                     (first (lib/aggregations query 0))
                                     (lib/max (meta/field-metadata :orders :total)))]
    (testing "a later stage's column that is only a reference to a replaced aggregation is kept, with its uses"
      (is (=? [[:field {:lib/expression-name "B"} "max"]] (lib/expressions replaced 1)))
      (is (=? [[:> {} [:expression {} "B"] 3]] (lib/filters replaced 1))))))

(defn- last-stage-column
  [query column-name]
  (m/find-first (comp #{column-name} :name) (lib/breakoutable-columns query)))

(defn- created-at-query
  "Orders counted by `Created At` with temporal `unit`, with a second stage on top."
  [unit]
  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
      (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) unit))
      (lib/aggregate (lib/count))
      lib/append-stage))

(defn- replace-stage-0-breakout
  "Replace the stage 0 breakout ref of `query` with `(f breakout)`."
  [query f]
  (let [[breakout] (lib/breakouts query 0)]
    (lib/replace-clause query 0 breakout (f breakout))))

(defn- replace-stage-0-unit
  [query unit]
  (replace-stage-0-breakout query #(lib/with-temporal-bucket % unit)))

(deftest ^:parallel replace-extraction-breakout-keeps-later-ref-type-test
  (testing "changing Month of year -> Day of week preserves effective-type on a later stage ref"
    (let [query (as-> (created-at-query :month-of-year) $q
                  (lib/filter $q (lib/> (last-stage-column $q "CREATED_AT") 3)))]
      (is (=? [[:> {} [:field {:effective-type :type/Integer} "CREATED_AT"] 3]]
              (lib/filters (replace-stage-0-unit query :day-of-week) 1))))))

(deftest ^:parallel replace-breakout-unit-keeps-later-stage-clauses-test
  (testing "changing Month -> Week keeps the later stage's own unit and its unbucketed filter"
    (let [query    (as-> (created-at-query :month) $q
                     (lib/breakout $q (lib/with-temporal-bucket (last-stage-column $q "CREATED_AT") :quarter))
                     (lib/filter $q (lib/> (last-stage-column $q "CREATED_AT") "2026-01-01")))
          replaced (replace-stage-0-unit query :week)]
      (is (=? [[:field {:temporal-unit :week} (meta/id :orders :created-at)]]
              (lib/breakouts replaced 0)))
      (is (=? [[:field {:temporal-unit :quarter, :inherited-temporal-unit :week} "CREATED_AT"]]
              (lib/breakouts replaced 1)))
      (is (=? [[:> {} [:field unbucketed? "CREATED_AT"] "2026-01-01"]]
              (lib/filters replaced 1))))))

(deftest ^:parallel replace-breakout-unit-keeps-clauses-three-stages-test
  (testing "changing Month -> Week keeps the units of each later stage, and each inherits from the stage before it"
    (let [query    (as-> (created-at-query :month) $q
                     (lib/breakout $q (lib/with-temporal-bucket (last-stage-column $q "CREATED_AT") :quarter))
                     (lib/aggregate $q (lib/count))
                     (lib/append-stage $q)
                     (lib/breakout $q (lib/with-temporal-bucket (last-stage-column $q "CREATED_AT") :year))
                     (lib/filter $q (lib/> (last-stage-column $q "CREATED_AT") "2026-01-01")))
          replaced (replace-stage-0-unit query :week)]
      (is (=? [[:field {:temporal-unit :quarter, :inherited-temporal-unit :week} "CREATED_AT"]]
              (lib/breakouts replaced 1)))
      (is (=? [[:field {:temporal-unit :year, :inherited-temporal-unit :quarter} "CREATED_AT"]]
              (lib/breakouts replaced 2)))
      (is (=? [[:> {} [:field unbucketed? "CREATED_AT"] "2026-01-01"]]
              (lib/filters replaced 2))))))

(deftest ^:parallel replace-joined-breakout-unit-keeps-later-stage-ref-test
  (testing "changing a joined column's Month -> Quarter keeps the later stage's ref by its stage alias, with its own unit"
    (let [query    (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                       (lib/join (lib/join-clause (meta/table-metadata :products)
                                                  [(lib/= (meta/field-metadata :orders :product-id)
                                                          (meta/field-metadata :products :id))]))
                       (as-> $q (lib/breakout $q (lib/with-temporal-bucket
                                                   (m/find-first (comp #{(meta/id :products :created-at)} :id)
                                                                 (lib/breakoutable-columns $q))
                                                   :month)))
                       (lib/aggregate (lib/count))
                       lib/append-stage
                       (as-> $q (lib/breakout $q (lib/with-temporal-bucket (last-stage-column $q "CREATED_AT") :year))))
          replaced (replace-stage-0-unit query :quarter)]
      (is (=? [[:field {:temporal-unit :year, :inherited-temporal-unit :quarter} "Products__CREATED_AT"]]
              (lib/breakouts replaced 1))))))

(deftest ^:parallel replace-breakout-unit-drops-finer-later-stage-unit-test
  (testing "changing Day -> Quarter drops the later stage's Month unit, which is finer than the stage 0 unit"
    (let [query (as-> (created-at-query :day) $q
                  (lib/breakout $q (lib/with-temporal-bucket (last-stage-column $q "CREATED_AT") :month)))]
      (is (=? [[:field #(and (unbucketed? %) (= :quarter (:inherited-temporal-unit %))) "CREATED_AT"]]
              (lib/breakouts (replace-stage-0-unit query :quarter) 1))))))

(deftest ^:parallel replace-breakout-binning-keeps-later-stage-binning-test
  (testing "changing 10 bins -> 50 bins keeps the later stage's own binning and its unbinned filter"
    (let [query    (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                       (lib/breakout (lib/with-binning (meta/field-metadata :orders :total)
                                                       {:strategy :num-bins, :num-bins 10}))
                       (lib/aggregate (lib/count))
                       lib/append-stage
                       (as-> $q (lib/breakout $q (lib/with-binning (last-stage-column $q "TOTAL")
                                                                   {:strategy :num-bins, :num-bins 4})))
                       (as-> $q (lib/filter $q (lib/> (last-stage-column $q "TOTAL") 20))))
          replaced (replace-stage-0-breakout query #(lib/with-binning % {:strategy :num-bins, :num-bins 50}))]
      (is (=? [[:field {:binning {:strategy :num-bins, :num-bins 50}} (meta/id :orders :total)]]
              (lib/breakouts replaced 0)))
      (is (=? [[:field {:binning {:strategy :num-bins, :num-bins 4}} "TOTAL"]]
              (lib/breakouts replaced 1)))
      (is (=? [[:> {} [:field #(not (contains? % :binning)) "TOTAL"] 20]]
              (lib/filters replaced 1))))))

(deftest ^:parallel replace-aggregation-keeps-later-stage-binning-test
  (testing "changing Sum -> Max keeps the later stage's binning of the aggregate column"
    (let [query    (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                       (lib/aggregate (lib/sum (meta/field-metadata :orders :total)))
                       (lib/breakout (meta/field-metadata :orders :product-id))
                       lib/append-stage
                       (as-> $q (lib/breakout $q (lib/with-binning (last-stage-column $q "sum")
                                                                   {:strategy :num-bins, :num-bins 4}))))
          replaced (lib/replace-clause query 0 (first (lib/aggregations query 0))
                                       (lib/max (meta/field-metadata :orders :total)))]
      (is (=? [[:field {:binning {:strategy :num-bins, :num-bins 4}} "max"]]
              (lib/breakouts replaced 1))))))

(deftest ^:parallel replace-order-by-breakout-col-test
  (testing "issue #30980"
    (testing "Bucketing should keep order-by in sync"
      (let [query (lib/query meta/metadata-provider (meta/table-metadata :users))
            breakout-col (->> (lib/breakoutable-columns query)
                              (m/find-first (comp #{"LAST_LOGIN"} :name)))
            month (->> (lib/available-temporal-buckets query breakout-col)
                       (m/find-first (comp #{:month} :unit))
                       (lib/with-temporal-bucket breakout-col))
            day (->> (lib/available-temporal-buckets query breakout-col)
                     (m/find-first (comp #{:day} :unit))
                     (lib/with-temporal-bucket breakout-col))
            q2 (-> query
                   (lib/breakout month))
            cols (lib/orderable-columns q2)
            q3 (-> q2
                   (lib/order-by (first cols))
                   (lib/replace-clause (first (lib/breakouts q2)) day))
            q4 (lib/replace-clause q3 (first (lib/breakouts q3)) month)]
        (is (= :day (:temporal-unit (second (last (first (lib/order-bys q3)))))))
        (is (= :month (:temporal-unit (second (last (first (lib/order-bys q4)))))))))
    (testing "Binning should keep in order-by in sync"
      (let [query (lib.tu/venues-query)
            breakout-col (->> (lib/breakoutable-columns query)
                              (m/find-first (comp #{"PRICE"} :name)))
            ten (->> (lib/available-binning-strategies query breakout-col)
                     (m/find-first (comp #{"10 bins"} :display-name))
                     (lib/with-binning breakout-col))
            hundo (->> (lib/available-binning-strategies query breakout-col)
                       (m/find-first (comp #{"100 bins"} :display-name))
                       (lib/with-binning breakout-col))
            q2 (-> query
                   (lib/breakout ten))
            cols (lib/orderable-columns q2)
            q3 (-> q2
                   (lib/order-by (first cols))
                   (lib/replace-clause (first (lib/breakouts q2)) hundo))
            q4 (lib/replace-clause q3 (first (lib/breakouts q3)) ten)]
        (is (= 100 (:num-bins (:binning (second (last (first (lib/order-bys q3))))))))
        (is (= 10 (:num-bins (:binning (second (last (first (lib/order-bys q4))))))))))
    (testing "Replace the correct order-by bin when there are multiple"
      (let [query (lib.tu/venues-query)
            breakout-col (->> (lib/breakoutable-columns query)
                              (m/find-first (comp #{"PRICE"} :name)))
            ten (->> (lib/available-binning-strategies query breakout-col)
                     (m/find-first (comp #{"10 bins"} :display-name))
                     (lib/with-binning breakout-col))
            fiddy (->> (lib/available-binning-strategies query breakout-col)
                       (m/find-first (comp #{"50 bins"} :display-name))
                       (lib/with-binning breakout-col))
            hundo (->> (lib/available-binning-strategies query breakout-col)
                       (m/find-first (comp #{"100 bins"} :display-name))
                       (lib/with-binning breakout-col))
            auto (->> (lib/available-binning-strategies query breakout-col)
                      (m/find-first (comp #{"Auto bin"} :display-name))
                      (lib/with-binning breakout-col))
            q2 (-> query
                   (lib/breakout auto)
                   (lib/breakout ten)
                   (lib/breakout hundo))
            cols (lib/orderable-columns q2)
            q3 (-> q2
                   (lib/order-by (first cols))
                   (lib/order-by (second cols))
                   (lib/order-by (last cols)))
            ten-breakout (second (lib/breakouts q3))]
        (is (= ["Price: Auto binned" "Price: 10 bins" "Price: 100 bins"]
               (map (comp :display-name #(lib/display-info q2 %)) cols)))
        (is (= 10 (-> ten-breakout second :binning :num-bins)))
        (is (=? [{:strategy :default} {:num-bins 10} {:num-bins 100}]
                (map (comp :binning second last)
                     (lib/order-bys q3))))
        (is (=? [{:strategy :default} {:num-bins 50} {:num-bins 100}]
                (map (comp :binning second last)
                     (-> q3
                         (lib/replace-clause ten-breakout fiddy)
                         lib/order-bys))))))
    (testing "Replacing with a new field should remove the order by"
      (let [query (lib.tu/venues-query)
            breakout-col (->> (lib/breakoutable-columns query)
                              (m/find-first (comp #{"PRICE"} :name)))
            new-breakout-col (->> (lib/breakoutable-columns query)
                                  (m/find-first (comp #{"NAME"} :name)))
            ten (->> (lib/available-binning-strategies query breakout-col)
                     (m/find-first (comp #{"10 bins"} :display-name))
                     (lib/with-binning breakout-col))
            q2 (-> query
                   (lib/breakout ten))
            cols (lib/orderable-columns q2)
            q3 (-> q2
                   (lib/order-by (first cols)))
            ten-breakout (first (lib/breakouts q3))]
        (is (nil?
             (-> q3
                 (lib/replace-clause ten-breakout new-breakout-col)
                 lib/order-bys)))))
    (testing "Removing a breakout should remove the order by"
      (let [query (lib.tu/venues-query)
            breakout-col (->> (lib/breakoutable-columns query)
                              (m/find-first (comp #{"PRICE"} :name)))
            q2 (-> query
                   (lib/breakout breakout-col))
            cols (lib/orderable-columns q2)
            q3 (-> q2
                   (lib/order-by (first cols)))
            ten-breakout (first (lib/breakouts q3))]
        (is (nil?
             (-> q3
                 (lib/remove-clause ten-breakout)
                 lib/order-bys)))))))

(deftest ^:parallel replace-breakout-syncs-extra-fields-to-order-by
  (testing "issue #52124"
    (testing "Changing a breakout should sync all fields to the order-by"
      (let [query (lib/query meta/metadata-provider (meta/table-metadata :users))
            breakout-col (->> (lib/breakoutable-columns query)
                              (m/find-first (comp #{"LAST_LOGIN"} :name)))
            month (lib/with-temporal-bucket breakout-col :month)
            day (lib/with-temporal-bucket breakout-col :day)
            q2 (-> query
                   (lib/breakout month))
            cols (lib/orderable-columns q2)
            q3 (-> q2
                   (lib/order-by (first cols))
                   (lib/replace-clause (first (lib/breakouts q2)) day))]
        (is (= (get-in q3 [:stages 0 :breakout 0 1 :temporal-unit])
               (get-in q3 [:stages 0 :order-by 0 2 1 :temporal-unit])
               :day))))))

(deftest ^:parallel empty-first-stage-gets-merged-test
  (testing "issue #45041"
    (testing "Emptying a stage via remove-replace should merge that stage into the next stage"
      (let [query (lib/query meta/metadata-provider (meta/table-metadata :products))
            q2 (-> query
                   (lib/aggregate (lib/count))
                   lib/append-stage
                   (lib/aggregate (lib/count)))
            to-remove (-> (lib/query-stage q2 0)
                          :aggregation
                          first)
            q3 (lib/remove-clause q2 0 to-remove)]
        (is (=? {:aggregation [[:count {}]]}
                (lib/query-stage q3 0)))))))

(deftest ^:parallel rename-join-test
  (let [joined-column (-> (meta/field-metadata :venues :id)
                          (lib/with-join-alias "alias"))
        join-clause (-> (lib/join-clause
                         (meta/table-metadata :venues)
                         [(lib/= (meta/field-metadata :checkins :venue-id)
                                 joined-column)])
                        (lib/with-join-alias "alias"))]
    (testing "Missing join"
      (let [query (lib/query meta/metadata-provider (meta/table-metadata :checkins))]
        (testing "by name"
          (is (= query
                 (lib/rename-join query "old-name" "new-name"))))
        (testing "by index"
          (are [idx]
               (= query
                  (lib/rename-join query idx "new-name"))
            -1 0 1))
        (testing "by join clause"
          (is (= query
                 (lib/rename-join query join-clause "new-name"))))))
    (let [query      (-> (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                         (lib/join join-clause)
                         (lib/filter (lib/> joined-column 3)))]
      (testing "Simple renaming"
        (let [renamed {:lib/type :mbql/query
                       :database (meta/id)
                       :stages [{:lib/type :mbql.stage/mbql,
                                 :source-table (meta/id :checkins)
                                 :joins [{:lib/type :mbql/join
                                          :stages [{:lib/type :mbql.stage/mbql
                                                    :source-table (meta/id :venues)}]
                                          :conditions [[:=
                                                        {}
                                                        [:field
                                                         {:base-type :type/Integer
                                                          :effective-type :type/Integer}
                                                         (meta/id :checkins :venue-id)]
                                                        [:field
                                                         {:base-type :type/BigInteger
                                                          :effective-type :type/BigInteger
                                                          :join-alias "locale"}
                                                         (meta/id :venues :id)]]],
                                          :alias "locale"}]
                                 :filters [[:>
                                            {}
                                            [:field
                                             {:base-type :type/BigInteger
                                              :effective-type :type/BigInteger
                                              :join-alias "locale"}
                                             (meta/id :venues :id)]
                                            3]]}]}]
          (testing "by name"
            (is (=? renamed
                    (lib/rename-join query "alias" "locale"))))
          (testing "by index"
            (is (=? renamed
                    (lib/rename-join query 0 "locale"))))
          (testing "by join clause"
            (is (=? renamed
                    (lib/rename-join query (first (lib/joins query)) "locale"))))))
      (testing "Clashing renaming"
        (let [query' (-> query
                         (lib/join (-> (lib/join-clause
                                        (meta/table-metadata :users)
                                        [(lib/= (meta/field-metadata :checkins :user-id)
                                                (-> (meta/field-metadata :users :id)
                                                    (lib/with-join-alias "Users")))])
                                       (lib/with-join-alias "Users"))))
              renamed {:lib/type :mbql/query
                       :database (meta/id)
                       :stages [{:lib/type :mbql.stage/mbql,
                                 :source-table (meta/id :checkins)
                                 :joins [{:lib/type :mbql/join
                                          :stages [{:lib/type :mbql.stage/mbql
                                                    :source-table (meta/id :venues)}]
                                          :conditions [[:=
                                                        {}
                                                        [:field
                                                         {:base-type :type/Integer
                                                          :effective-type :type/Integer}
                                                         (meta/id :checkins :venue-id)]
                                                        [:field
                                                         {:base-type :type/BigInteger
                                                          :effective-type :type/BigInteger
                                                          :join-alias "alias"}
                                                         (meta/id :venues :id)]]],
                                          :alias "alias"}
                                         {:lib/type :mbql/join
                                          :stages [{:lib/type :mbql.stage/mbql
                                                    :source-table (meta/id :users)}]
                                          :conditions [[:=
                                                        {}
                                                        [:field
                                                         {:base-type :type/Integer
                                                          :effective-type :type/Integer}
                                                         (meta/id :checkins :user-id)]
                                                        [:field
                                                         {:base-type :type/BigInteger
                                                          :effective-type :type/BigInteger
                                                          :join-alias "alias_2"}
                                                         (meta/id :users :id)]]],
                                          :alias "alias_2"}]
                                 :filters [[:>
                                            {}
                                            [:field
                                             {:base-type :type/BigInteger
                                              :effective-type :type/BigInteger
                                              :join-alias "alias"}
                                             (meta/id :venues :id)]
                                            3]]}]}]
          (testing "by name"
            (is (=? renamed
                    (lib/rename-join query' "Users" "alias"))))
          (testing "by index"
            (is (=? renamed
                    (lib/rename-join query' 1 "alias"))))
          (testing "by join clause"
            (is (=? renamed
                    (lib/rename-join query' (second (lib/joins query')) "alias")))))))))

(deftest ^:parallel remove-join-test
  (testing "Missing join"
    (let [query (lib/query meta/metadata-provider (meta/table-metadata :checkins))]
      (testing "by index"
        (are [idx] (= query
                      (lib/remove-join query 0 idx))
          -1 0 1))
      (testing "by name"
        (is (= query
               (lib/remove-join query 0 "old-alias"))))))
  (let [join-alias "alias"
        joined-column (-> (meta/field-metadata :venues :id)
                          (lib/with-join-alias join-alias))
        query (-> (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                  (lib/join (-> (lib/join-clause
                                 (meta/table-metadata :venues)
                                 [(lib/= (meta/field-metadata :checkins :venue-id)
                                         (-> (meta/field-metadata :venues :id)
                                             (lib/with-join-alias join-alias)))])
                                (lib/with-join-fields :all)
                                (lib/with-join-alias join-alias)))
                  (lib/filter (lib/> joined-column 3)))]
    (testing "Removing the last join"
      (let [result {:lib/type :mbql/query
                    :database (meta/id)
                    :stages   [{:lib/type     :mbql.stage/mbql,
                                :source-table (meta/id :checkins)}]
                    :joins    (symbol "nil #_\"key is not present.\"")
                    :filters  (symbol "nil #_\"key is not present.\"")}]
        (testing "by index"
          (is (=? result
                  (lib/remove-join query 0 0))))
        (testing "by name"
          (is (=? result
                  (lib/remove-join query 0 join-alias))))
        (testing "by join-clause"
          (is (=? result
                  (lib/remove-join query 0 (first (lib/joins query))))))))
    (testing "Removing one of the joins"
      (let [filter-field [:field {:base-type :type/DateTime} "Users__LAST_LOGIN"]
            query' (-> query
                       (lib/join (-> (lib/join-clause
                                      (meta/table-metadata :users)
                                      [(lib/= (meta/field-metadata :checkins :user-id)
                                              (-> (meta/field-metadata :users :id)
                                                  (lib/with-join-alias "Users")))])
                                     (lib/with-join-fields :all)
                                     (lib/with-join-alias "Users")))
                       lib/append-stage
                       (lib/filter (lib/not-null (lib.options/ensure-uuid filter-field)))
                       (lib/breakout (lib.options/ensure-uuid filter-field)))
            result {:lib/type :mbql/query
                    :database (meta/id)
                    :stages [{:lib/type :mbql.stage/mbql,
                              :source-table (meta/id :checkins)
                              :joins [{:lib/type :mbql/join
                                       :stages [{:lib/type :mbql.stage/mbql
                                                 :source-table (meta/id :venues)}]
                                       :fields :all
                                       :conditions [[:=
                                                     {}
                                                     [:field
                                                      {:base-type :type/Integer
                                                       :effective-type :type/Integer}
                                                      (meta/id :checkins :venue-id)]
                                                     [:field
                                                      {:base-type :type/BigInteger
                                                       :effective-type :type/BigInteger
                                                       :join-alias join-alias}
                                                      (meta/id :venues :id)]]],
                                       :alias join-alias}]
                              :filters [[:>
                                         {}
                                         [:field
                                          {:base-type :type/BigInteger,
                                           :effective-type :type/BigInteger,
                                           :join-alias join-alias}
                                          (meta/id :venues :id)]
                                         3]]}
                             {:filters  (symbol "nil #_\"key is not present.\"")
                              :breakout (symbol "nil #_\"key is not present.\"")}]}]
        (testing "by index"
          (is (=? result
                  (lib/remove-join query' 0 1))))
        (testing "by name"
          (is (=? result
                  (lib/remove-join query' 0 "Users"))))
        (testing "by join-clause"
          (is (=? result
                  (lib/remove-join query' 0 (second (lib/joins query' 0)))))
          (testing "using remove-clause"
            (is (=? result
                    (lib/remove-clause query' 0 (second (lib/joins query' 0)))))))))))

(deftest ^:parallel remove-dependent-join-test
  (let [first-join-clause (-> (lib/join-clause
                               (meta/table-metadata :checkins)
                               [(lib/= (meta/field-metadata :venues :id)
                                       (-> (meta/field-metadata :checkins :venue-id)
                                           (lib/with-join-alias "Checkins")))])
                              (lib/with-join-fields :all)
                              (lib/with-join-alias "Checkins"))
        query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                  (lib/join first-join-clause)
                  (lib/join (-> (lib/join-clause
                                 (meta/table-metadata :users)
                                 [(lib/= (-> (meta/field-metadata :checkins :user-id)
                                             (lib/with-join-alias "Checkins"))
                                         (-> (meta/field-metadata :users :id)
                                             (lib/with-join-alias "Users")))])
                                (lib/with-join-fields :all)
                                (lib/with-join-alias "Users"))))]
    (is (nil? (lib/joins (lib/remove-clause query 0 first-join-clause))))))

(deftest ^:parallel remove-dependent-join-from-subsequent-stage-test
  (testing "Join from previous stage used in join can be removed (#34404)"
    (let [join-query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                         (lib/join (-> (lib/join-clause
                                        (meta/table-metadata :checkins)
                                        [(lib/= (meta/field-metadata :venues :id)
                                                (-> (meta/field-metadata :checkins :venue-id)
                                                    (lib/with-join-alias "Checkins")))])
                                       (lib/with-join-fields :all)
                                       (lib/with-join-alias "Checkins"))))
          breakout-col (m/find-first (comp #{(meta/id :checkins :venue-id)} :id)
                                     (lib/breakoutable-columns join-query))
          breakout-query (-> join-query
                             (lib/breakout breakout-col)
                             (lib/aggregate (lib/count))
                             (lib/append-stage))
          query (-> breakout-query
                    (lib/join (-> (lib/join-clause
                                   (meta/table-metadata :checkins)
                                   [(lib/= (first (lib/returned-columns breakout-query))
                                           (-> (meta/field-metadata :checkins :venue-id)
                                               (lib/with-join-alias "Checkins2")))])
                                  (lib/with-join-fields :all)
                                  (lib/with-join-alias "Checkins2"))))]
      (is (nil? (lib/joins (lib/remove-clause query 0 (first (lib/joins query 0)))))))))

(deftest ^:parallel replace-join-test
  (let [query             (lib.tu/query-with-join)
        expected-original {:stages [{:joins [{:lib/type :mbql/join, :alias "Cat", :fields :all}]}]}
        [original-join]   (lib/joins query)
        new-join          (lib/with-join-fields original-join :none)]
    (assert (some? original-join))
    (assert (some? new-join))
    (is (=? expected-original
            query))
    (testing "dangling join-spec leads to no change"
      (are [join-spec] (=? expected-original
                           (lib/replace-join query 0 join-spec new-join))
        -1 1 "missing-alias"))
    (testing "replace using index"
      (is (=? {:stages [{:joins [{:lib/type :mbql/join, :alias "Cat", :fields :none}]}]}
              (lib/replace-join query 0 new-join))))
    (testing "replace using alias"
      (is (=? {:stages [{:joins [{:lib/type :mbql/join, :alias "Cat", :fields :none}]}]}
              (lib/replace-join query "Cat" new-join))))
    (testing "replace using replace-clause"
      (is (=? {:stages [{:joins [{:lib/type :mbql/join, :alias "Cat", :fields :none}]}]}
              (lib/replace-clause query original-join new-join))))
    (let [join-alias "alias"
          price-name (str join-alias "__PRICE")
          joined-column (-> (meta/field-metadata :venues :id)
                            (lib/with-join-alias join-alias))
          users-alias "Users"
          last-login-name (str users-alias "__LAST_LOGIN")
          breakout-field [:field {:base-type :type/DateTime} last-login-name]
          query (-> (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                    (lib/join (-> (lib/join-clause
                                   (meta/table-metadata :venues)
                                   [(lib/= (meta/field-metadata :checkins :venue-id)
                                           (-> (meta/field-metadata :venues :id)
                                               (lib/with-join-alias join-alias)))])
                                  (lib/with-join-fields :all)
                                  (lib/with-join-alias join-alias)))
                    (lib/filter (lib/> joined-column 3))
                    (lib/join (-> (lib/join-clause
                                   (meta/table-metadata :users)
                                   [(lib/= (meta/field-metadata :checkins :user-id)
                                           (-> (meta/field-metadata :users :id)
                                               (lib/with-join-alias users-alias)))])
                                  (lib/with-join-fields :all)
                                  (lib/with-join-alias users-alias)))
                    lib/append-stage
                    (lib/filter (lib/< (lib.options/ensure-uuid [:field {:base-type :type/Integer} price-name]) 3))
                    (lib/filter (lib/not-null (lib.options/ensure-uuid breakout-field)))
                    (lib/breakout (lib.options/ensure-uuid breakout-field)))
          [join0 join1] (lib/joins query 0)]
      (testing "effects are reflected in subsequent stages"
        (is (=? {:stages [{:joins [{:fields :none, :alias join-alias}
                                   {:fields :all, :alias users-alias}]
                           :filters [[:> {} [:field {:join-alias join-alias} (meta/id :venues :id)] 3]]}
                          {:filters [[:not-null {} [:field {} last-login-name]]]
                           :breakout [[:field {} last-login-name]]}]}
                (lib/replace-clause query 0 join0 (lib/with-join-fields join0 :none)))))
      (testing "replacing with nil removes the join"
        (is (=? {:stages
                 [{:joins [{:fields :all, :alias join-alias}]
                   :filters [[:> {} [:field {:join-alias join-alias} (meta/id :venues :id)] 3]]}
                  {:filters [[:< {} [:field {} price-name] 3]]}]}
                (lib/replace-clause query 0 join1 nil)))))))

(deftest ^:parallel replace-join-with-new-join-test
  (let [filter-1   #(lib/= (meta/field-metadata :orders :product-id)
                           (meta/field-metadata :products :id))
        filter-2   #(lib/=
                     (meta/field-metadata :orders :created-at)
                     (meta/field-metadata :products :created-at))
        query      (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                       (lib/join (lib/join-clause (meta/table-metadata :products) [(filter-1)])))
        new-clause (lib/join-clause (meta/table-metadata :products) [(filter-2)])]
    (testing "New clause alias is maintained if table is maintained"
      (let [multi-query     (-> query
                                (lib/join (lib/join-clause (meta/table-metadata :products) [(filter-2)]))
                                (lib/join (lib/join-clause (meta/table-metadata :products) [(filter-2)])))
            original-joins (lib/joins multi-query)
            replaced-joins (-> multi-query
                               (lib/replace-clause -1 (second (lib/joins multi-query)) new-clause)
                               lib/joins)]
        (is (= ["Products" "Products - Created At" "Products - Created At_2"]
               (map :alias original-joins)
               (map :alias replaced-joins)))))
    (testing "New clause alias reflects new table"
      (let [multi-query (-> query
                            (lib/join (lib/join-clause (meta/table-metadata :products) [(filter-2)]))
                            (lib/join (lib/join-clause (meta/table-metadata :products) [(filter-2)])))]
        (is (= ["Products" "Users" "Products - Created At_2"]
               (->> (lib/replace-clause multi-query -1 (second (lib/joins multi-query))
                                        (lib/join-clause (meta/table-metadata :users)
                                                         [(lib/= (meta/field-metadata :orders :user-id)
                                                                 (meta/field-metadata :users :id))]))
                    :stages
                    first
                    :joins
                    (map :alias))))))))

(deftest ^:parallel replace-join-on-models-test
  (testing "ambiguous model fields shouldn't get a join alias added incorrectly"
    (let [base-query {:lib/type :mbql/query
                      :lib/metadata (lib.tu/metadata-provider-with-mock-cards)
                      :database (meta/id)
                      :stages [{:lib/type :mbql.stage/mbql
                                :source-card (:id (:orders (lib.tu/mock-cards)))}]}
          product-card (:products (lib.tu/mock-cards))
          [orders-id orders-product-id] (lib/join-condition-lhs-columns base-query product-card nil nil)
          [products-id] (lib/join-condition-rhs-columns base-query product-card (lib/ref orders-product-id) nil)
          query (lib/join base-query (lib/join-clause product-card [(lib/= orders-product-id products-id)]))
          [join] (lib/joins query)
          new-clause (lib.join/with-join-alias
                      (lib/join-clause product-card [(lib/= orders-id products-id)])
                      "fake join alias")
          new-query (lib/replace-clause query join new-clause)
          [new-join] (lib/joins new-query)]
      (is (=? {:stages
               [{:joins
                 [{:conditions
                   [[:=
                     {}
                     [:field #(not (contains? % :join-alias)) "ID"]
                     [:field {:join-alias (:alias new-join)} any?]]]
                   :alias (:alias new-join)}]}]}
              new-query)))))

(deftest ^:parallel remove-first-in-long-series-of-join-test
  (testing "Recursive join removal (#35049)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :reviews))
                    (lib/join (meta/table-metadata :products))
                    (lib/join (lib/join-clause (meta/table-metadata :orders) [(lib/= (lib/with-join-alias (meta/field-metadata :products :id) "Products")
                                                                                     (lib/with-join-alias (meta/field-metadata :orders :product-id) "Orders"))]))
                    (lib/join (meta/table-metadata :people)))]
      (is (=?
           {:stages [(complement :joins)]}
           (lib/remove-clause query -1 (first (lib/joins query))))))))

(deftest ^:parallel removing-aggregation-leaves-breakouts
  (testing "Removing aggregation leaves breakouts (#28609)"
    (let [query (-> (lib.tu/venues-query)
                    (lib/aggregate (lib/count)))
          query (reduce lib/breakout
                        query
                        (lib/breakoutable-columns query))
          result (lib/remove-clause query (first (lib/aggregations query)))]
      (is (seq (lib/breakouts result)))
      (is (empty? (lib/aggregations result)))
      (is (= (lib/breakouts query) (lib/breakouts result))))))

(deftest ^:parallel removing-last-aggregation-brings-back-all-fields-on-joins
  (testing "Removing the last aggregation puts :fields :all on join clauses"
    (let [base   (-> (lib.tu/venues-query)
                     (lib/join (lib/join-clause (meta/table-metadata :products)
                                                [(lib/= (meta/field-metadata :orders :product-id)
                                                        (meta/field-metadata :products :id))])))
          query  (lib/aggregate base (lib/count))
          result (lib/remove-clause query (first (lib/aggregations query)))]
      (is (= :all (-> base :stages first :joins first :fields)))
      (is (= :all (-> result :stages first :joins first :fields)))
      (is (=? (map :name (lib/returned-columns base))
              (map :name (lib/returned-columns result)))))))

(deftest ^:parallel removing-last-breakout-brings-back-all-fields-on-joins
  (testing "Removing the last breakout puts :fields :all on join clauses"
    (let [base   (-> (lib.tu/venues-query)
                     (lib/join (lib/join-clause (meta/table-metadata :products)
                                                [(lib/= (meta/field-metadata :orders :product-id)
                                                        (meta/field-metadata :products :id))])))
          query  (-> base
                     (lib/aggregate (lib/count))
                     (lib/breakout (meta/field-metadata :products :category)))
          agg    (first (lib/aggregations query))
          brk    (first (lib/breakouts query))]
      (is (= :all (-> base :stages first :joins first :fields)))
      (testing "no change to join"
        (testing "when removing just the aggregation"
          (is (= (m/dissoc-in query [:stages 0 :aggregation])
                 (lib/remove-clause query agg))))
        (testing "when removing just the breakout"
          (is (= (m/dissoc-in query [:stages 0 :breakout])
                 (lib/remove-clause query brk)))))
      (testing "join gets :fields :all"
        (testing "removing aggregation and then breakout"
          (is (= :all
                 (-> query
                     (lib/remove-clause agg)
                     (lib/remove-clause brk)
                     :stages first :joins first :fields))))
        (testing "removing breakout and then aggregation"
          (is (= :all
                 (-> query
                     (lib/remove-clause brk)
                     (lib/remove-clause agg)
                     :stages first :joins first :fields))))))))

(deftest ^:parallel simple-tweak-expression-test
  (let [table     (lib/query meta/metadata-provider (meta/table-metadata :orders))
        base      (lib/expression table "Tax Rate" (lib// (meta/field-metadata :orders :tax)
                                                          (meta/field-metadata :orders :total)))
        query     (lib/filter base (lib/> (lib/expression-ref base "Tax Rate") 6))
        orig-expr (first (lib/expressions query))
        new-expr  (-> (lib/* (lib// (meta/field-metadata :orders :tax)
                                    (meta/field-metadata :orders :total))
                             100)
                      (lib/with-expression-name "Tax Rate"))]
    (is (=? {:lib/type :mbql/query,
             :stages
             [{:lib/type :mbql.stage/mbql
               :source-table (meta/id :orders)
               :expressions
               [[:* {:lib/expression-name "Tax Rate"}
                 [:/ {}
                  [:field {:effective-type :type/Float} (meta/id :orders :tax)]
                  [:field {:effective-type :type/Float} (meta/id :orders :total)]]
                 100]]
               :filters [[:> {} [:expression {:effective-type :type/Float} "Tax Rate"] 6]]}]}
            (lib/replace-clause query orig-expr new-expr)))))

(deftest ^:parallel simple-tweak-aggregation-test
  (let [base        (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                        (lib/aggregate (lib/with-expression-name
                                         (lib// (lib/sum (meta/field-metadata :orders :tax))
                                                (lib/count (meta/field-metadata :orders :tax)))
                                         "Avg Tax"))
                        (lib/breakout (meta/field-metadata :orders :user-id))
                        lib/append-stage)
        avg-tax-col (second (lib/returned-columns base))
        query       (lib/filter base (lib/> avg-tax-col 0.06))
        orig-agg    (first (lib/aggregations query 0))
        new-agg     (-> (lib/avg (meta/field-metadata :orders :tax))
                        (lib/with-expression-name "Avg Tax"))]
    (is (=? {:stages
             [{:lib/type :mbql.stage/mbql
               :source-table (meta/id :orders)
               :aggregation [[:avg {:name         "Avg Tax"
                                    :display-name "Avg Tax"}
                              [:field {:effective-type :type/Float} (meta/id :orders :tax)]]]
               :breakout [[:field {:effective-type :type/Integer} (meta/id :orders :user-id)]]}
              {:lib/type :mbql.stage/mbql,
               :filters [[:> {} [:field {:effective-type :type/Float} "Avg Tax"] 0.06]]}]}
            (lib/replace-clause query 0 orig-agg new-agg)))))

(deftest ^:parallel replace-clause-uses-custom-expression-name-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/expression "expr" (lib/+ 1 1)))
        expr  (first (lib/expressions query))]
    (is (=? [[:+ {:lib/expression-name "expr"} 1 1]]
            (lib/expressions query)))
    (is (=? [[:value {:lib/expression-name "evaluated expr"
                      :name (symbol "nil #_\"key is not present.\"")
                      :display-name (symbol "nil #_\"key is not present.\"")
                      :effective-type :type/Integer}
              2]]
            (-> query
                (lib/replace-clause expr (lib/with-expression-name 2 "evaluated expr"))
                lib/expressions)))))

(deftest ^:parallel normalize-fields-clauses-test
  (testing "queries with no :fields clauses should not be changed"
    (are [query-fn] (let [q (query-fn)] (= q (lib.remove-replace/normalize-fields-clauses q)))
      lib.tu/query-with-join
      lib.tu/query-with-self-join
      lib.tu/venues-query)))

(deftest ^:parallel normalize-fields-clauses-test-2
  (testing "a :fields clause with extras is retained"
    (let [base     (lib/query meta/metadata-provider (meta/table-metadata :orders))
          viz      (lib/visible-columns base)
          category (m/find-first #(= (:name %) "CATEGORY") viz)
          query    (lib/add-field base 0 category)]
      (is (= base  (lib.remove-replace/normalize-fields-clauses base)))
      (is (= query (lib.remove-replace/normalize-fields-clauses query))))))

(deftest ^:parallel normalize-fields-clauses-test-3
  (testing "a :fields clause with a default field removed is retained"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/remove-field 0 (assoc (meta/field-metadata :orders :tax)
                                               :lib/source :source/table-defaults)))]
      (is (= 8 (-> query :stages first :fields count)))
      (is (= query (lib.remove-replace/normalize-fields-clauses query))))))

(deftest ^:parallel normalize-fields-clauses-test-4a
  (testing "if :fields clause matches the defaults it is dropped"
    (testing "removing then restoring a field"
      (let [tax     (assoc (meta/field-metadata :orders :tax)
                           :lib/source :source/table-defaults)
            tax-ref (lib/ref tax)
            query   (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                        (lib/remove-field 0 tax)
                        ;; Can't use lib/add-field here because it will normalize the :fields clause.
                        (update-in [:stages 0 :fields] conj tax-ref))]
        (is (= 9 (-> query :stages first :fields count)))
        (is (nil? (-> query
                      lib.remove-replace/normalize-fields-clauses
                      :stages
                      first
                      :fields)))))))

(deftest ^:parallel normalize-fields-clauses-test-4b
  (testing "if :fields clause matches the defaults it is dropped"
    (testing "adding and dropping and implicit join field"
      (let [category (assoc (meta/field-metadata :products :category)
                            :lib/source :source/implicitly-joinable
                            :fk-field-id 1337) ; just make something up
            query    (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                         (lib/add-field 0 category)
                         ;; Can't use remove-field itself; it will normalize the fields clause.
                         (update-in [:stages 0 :fields] #(remove (comp #{(meta/id :products :category)} last) %)))]
        (is (= 9 (-> query :stages first :fields count)))
        (is (nil? (-> query
                      lib.remove-replace/normalize-fields-clauses
                      :stages
                      first
                      :fields)))))))

(deftest ^:parallel normalize-fields-clauses-test-5a
  (testing ":fields clauses on joins"
    (testing "are preserved if :none or :all"
      (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                      (lib/join (lib/join-clause (meta/table-metadata :products)
                                                 [(lib/= (meta/field-metadata :orders :product-id)
                                                         (meta/field-metadata :products :id))])))
            none  (assoc-in query [:stages 0 :joins 0 :fields] :none)]
        (is (= :all (-> query :stages first :joins first :fields)))
        (is (= query (lib.remove-replace/normalize-fields-clauses query)))
        (is (= none  (lib.remove-replace/normalize-fields-clauses none)))))))

(deftest ^:parallel normalize-fields-clauses-test-5b
  (testing ":fields clauses on joins"
    (testing "are preserved if they do not match the defaults"
      (let [join   (-> (lib/join-clause (meta/table-metadata :products)
                                        [(lib/= (meta/field-metadata :orders :product-id)
                                                (meta/field-metadata :products :id))])
                       (lib/with-join-fields (for [field (take 4 (meta/fields :products))]
                                               (meta/field-metadata :products field))))
            query  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                       (lib/join join))]
        (is (= 4 (-> query :stages first :joins first :fields count)))
        (is (= query (lib.remove-replace/normalize-fields-clauses query)))))))

(deftest ^:parallel normalize-fields-clauses-test-5c
  (testing ":fields clauses on joins"
    (testing "are replaced with :all if they include all the defaults"
      (let [join   (-> (lib/join-clause (meta/table-metadata :products)
                                        [(lib/= (meta/field-metadata :orders :product-id)
                                                (meta/field-metadata :products :id))])
                       (lib/with-join-fields (for [field (meta/fields :products)]
                                               (meta/field-metadata :products field))))
            query  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                       (lib/join join))]
        (is (= 8 (-> query :stages first :joins first :fields count)))
        (is (= (assoc-in query [:stages 0 :joins 0 :fields] :all)
               (lib.remove-replace/normalize-fields-clauses query)))))))

(defn- by-name
  [columns col-name]
  (m/find-first #(= (:name %) col-name) columns))

(def ^:private multi-stage-query-with-expressions
  (-> (lib.tu/venues-query)
      (lib/expression "double price" (lib/* (meta/field-metadata :venues :price) 2))
      (lib/expression "name length" (lib/length (meta/field-metadata :venues :name)))
      (as-> q
            (lib/filter q (lib/< (lib/expression-ref q "double price") 5))
        (lib/filter q (lib/> (lib/expression-ref q "name length") 9))
        (lib/breakout q (lib/expression-ref q "name length"))
        (lib/aggregate q (lib/sum (lib/expression-ref q "double price"))))
      lib/append-stage
      (as-> q
            (lib/filter q (lib/> (by-name (lib/filterable-columns q) "sum") 20))
        (lib/order-by q (by-name (lib/orderable-columns q) "sum") :desc)
        (lib/order-by q (by-name (lib/orderable-columns q) "name length")))
      lib/append-stage
      (as-> q
            (lib/breakout q (by-name (lib/breakoutable-columns q) "name length")))
      lib/append-stage
      lib/append-stage
      (as-> q
            (lib/filter q (lib/< (by-name (lib/filterable-columns q) "name length") 23)))))

(deftest ^:parallel rename-expression-test
  (let [q         multi-stage-query-with-expressions
        replaced  (lib/replace-clause q 0
                                      (first (lib/expressions q 0))
                                      (lib/with-expression-name
                                        (lib/+ (meta/field-metadata :venues :price) 2)
                                        "increased price"))]
    (is (=? {:stages [{:source-table (meta/id :venues)
                       :expressions [[:+ {:lib/expression-name "increased price"}
                                      [:field {:base-type :type/Integer} (meta/id :venues :price)] 2]
                                     [:length {:lib/expression-name "name length"}
                                      [:field {:base-type :type/Text} (meta/id :venues :name)]]]
                       :breakout [[:expression {:effective-type :type/Integer} "name length"]]
                       :aggregation [[:sum {} [:expression {:effective-type :type/Integer} "increased price"]]]
                       :filters [[:< {} [:expression {:effective-type :type/Integer} "increased price"] 5]
                                 [:> {} [:expression {:effective-type :type/Integer} "name length"] 9]]}
                      {:lib/type :mbql.stage/mbql
                       :filters [[:> {} [:field {:base-type :type/Integer} "sum"] 20]]
                       :order-by [[:desc {} [:field {:base-type :type/Integer} "sum"]]
                                  [:asc {} [:field {:base-type :type/Integer} "name length"]]]}
                      {:lib/type :mbql.stage/mbql
                       :breakout [[:field {:effective-type :type/Integer} "name length"]]}
                      {:lib/type :mbql.stage/mbql}
                      {:lib/type :mbql.stage/mbql
                       :filters [[:< {} [:field {:effective-type :type/Integer} "name length"] 23]]}]}
            replaced))))

(deftest ^:parallel rename-expression-propagation-test
  (let [q         multi-stage-query-with-expressions
        replaced  (lib/replace-clause q 0
                                      (second (lib/expressions q 0))
                                      (lib/with-expression-name
                                        (lib/* (lib/length (meta/field-metadata :venues :name)) 2)
                                        "double name len"))]
    (is (=? {:stages [{:lib/type :mbql.stage/mbql,
                       :expressions [[:* {:lib/expression-name "double price"}
                                      [:field {:effective-type :type/Integer} (meta/id :venues :price)] 2]
                                     [:* {:lib/expression-name "double name len"}
                                      [:length {} [:field {:effective-type :type/Text} (meta/id :venues :name)]] 2]]
                       :filters [[:< {} [:expression {:effective-type :type/Integer} "double price"] 5]
                                 [:> {} [:expression {:effective-type :type/Integer} "double name len"] 9]]
                       :breakout [[:expression {:effective-type :type/Integer} "double name len"]]
                       :aggregation [[:sum {} [:expression {:effective-type :type/Integer} "double price"]]]}
                      {:lib/type :mbql.stage/mbql,
                       :filters [[:> {} [:field {:effective-type :type/Integer} "sum"] 20]]
                       :order-by [[:desc {} [:field {:effective-type :type/Integer} "sum"]]
                                  [:asc {} [:field {:effective-type :type/Integer} "double name len"]]]}
                      {:lib/type :mbql.stage/mbql
                       :breakout [[:field {:effective-type :type/Integer} "double name len"]]}
                      {:lib/type :mbql.stage/mbql}
                      {:lib/type :mbql.stage/mbql
                       :filters [[:< {} [:field {:effective-type :type/Integer} "double name len"] 23]]}]}
            replaced))))

(deftest ^:parallel replace-breakout-propagation-test
  (let [q        multi-stage-query-with-expressions
        replaced (lib/replace-clause q 0
                                     (first (lib/breakouts q 0))
                                     (lib/ref (meta/field-metadata :venues :id)))]
    (is (=? {:stages [{:lib/type :mbql.stage/mbql,
                       :expressions [[:* {:lib/expression-name "double price"}
                                      [:field {:effective-type :type/Integer} (meta/id :venues :price)] 2]
                                     [:length {:lib/expression-name "name length"}
                                      [:field {:base-type :type/Text} (meta/id :venues :name)]]]
                       :filters [[:< {} [:expression {:effective-type :type/Integer} "double price"] 5]
                                 [:> {} [:expression {:effective-type :type/Integer} "name length"] 9]]
                       :breakout [[:field {:effective-type :type/BigInteger}
                                   (meta/id :venues :id)]]
                       :aggregation [[:sum {} [:expression {:effective-type :type/Integer} "double price"]]]}
                      {:lib/type :mbql.stage/mbql,
                       :filters [[:> {} [:field {:effective-type :type/Integer} "sum"] 20]]
                       :order-by [[:desc {} [:field {:effective-type :type/Integer} "sum"]]
                                  [:asc {} [:field {:effective-type :type/BigInteger} "ID"]]]}
                      {:lib/type :mbql.stage/mbql
                       :breakout [[:field {:effective-type :type/BigInteger} "ID"]]}
                      {:lib/type :mbql.stage/mbql}
                      {:lib/type :mbql.stage/mbql
                       :filters [[:< {} [:field {:effective-type :type/BigInteger} "ID"] 23]]}]}
            replaced))))

(deftest ^:parallel replace-aggregation-propagation-test
  (let [q        multi-stage-query-with-expressions
        replaced (lib/replace-clause q 0
                                     (first (lib/aggregations q 0))
                                     (lib/with-expression-name
                                       (lib/min (lib/length (meta/field-metadata :venues :name)))
                                       "min name len"))]
    (is (=? {:stages [{:lib/type :mbql.stage/mbql,
                       :expressions [[:* {:lib/expression-name "double price"}
                                      [:field {:effective-type :type/Integer} (meta/id :venues :price)] 2]
                                     [:length {:lib/expression-name "name length"}
                                      [:field {:base-type :type/Text} (meta/id :venues :name)]]]
                       :filters [[:< {} [:expression {:effective-type :type/Integer} "double price"] 5]
                                 [:> {} [:expression {:effective-type :type/Integer} "name length"] 9]]
                       :breakout [[:expression {:effective-type :type/Integer} "name length"]]
                       :aggregation [[:min {:name           "min name len"
                                            :display-name   "min name len",
                                            :effective-type :type/Integer}
                                      [:length {} [:field {:effective-type :type/Text} (meta/id :venues :name)]]]]}
                      {:lib/type :mbql.stage/mbql,
                       :filters [[:> {} [:field {:effective-type :type/Integer} "min name len"] 20]]
                       :order-by [[:desc {} [:field {:effective-type :type/Integer} "min name len"]]
                                  [:asc {} [:field {:base-type :type/Integer} "name length"]]]}
                      {:lib/type :mbql.stage/mbql
                       :breakout [[:field {:base-type :type/Integer} "name length"]]}
                      {:lib/type :mbql.stage/mbql}
                      {:lib/type :mbql.stage/mbql
                       :filters [[:< {} [:field {:base-type :type/Integer} "name length"] 23]]}]}
            replaced))))

(deftest ^:parallel replace-unrelated-type-test
  (let [people-query (lib/query meta/metadata-provider (meta/table-metadata :people))
        query (as-> people-query q
                (lib/expression q "created at" (meta/field-metadata :people :created-at))
                (lib/filter q (lib/not-null (lib/expression-ref q "created at"))))]
    (testing "replaced when there's no type conflict"
      (is (=? {:stages [{:lib/type :mbql.stage/mbql
                         :expressions [[:field {:effective-type :type/BigInteger, :lib/expression-name "id"}
                                        (meta/id :people :id)]]
                         :filters [[:not-null {} [:expression {:effective-type :type/BigInteger} "id"]]]}]}
              (lib/replace-clause query 0
                                  (first (lib/expressions query 0))
                                  (lib/with-expression-name
                                    (lib/ref (meta/field-metadata :people :id))
                                    "id")))))
    (testing "removed when types conflict"
      (binding [lib.schema.expression/*suppress-expression-type-check?* false]
        (let [query (lib/filter query 0 (lib/= (lib/get-week (lib/expression-ref query "created at") :iso) 3))]
          (is (= 2 (count (lib/filters query 0))))
          (is (=? {:stages [{:lib/type :mbql.stage/mbql
                             :expressions [[:field {:effective-type :type/BigInteger, :lib/expression-name "id"}
                                            (meta/id :people :id)]]
                             :filters [[:not-null {} [:expression {:effective-type :type/BigInteger} "id"]]]}]}
                  (lib/replace-clause query 0
                                      (first (lib/expressions query 0))
                                      (lib/with-expression-name
                                        (lib/ref (meta/field-metadata :people :id))
                                        "id")))))))))

(def ^:private join-query
  (let [products-query (lib/query meta/metadata-provider (meta/table-metadata :products))
        created-at-col (meta/field-metadata :products :created-at)
        products-summarized (-> products-query
                                (lib/breakout (meta/field-metadata :products :category))
                                (lib/breakout (->> (lib/available-temporal-buckets products-query created-at-col)
                                                   (m/find-first (comp #{:month} :unit))
                                                   (lib/with-temporal-bucket created-at-col)))
                                (lib/aggregate (lib/min created-at-col))
                                (lib/aggregate (lib/avg (meta/field-metadata :products :price)))
                                (lib/aggregate (lib/with-expression-name
                                                 (lib/distinct (meta/field-metadata :products :id))
                                                 "product count"))
                                lib/append-stage)
        summarized-cols (lib/returned-columns products-summarized)
        orders-join (-> (lib/join-clause (meta/table-metadata :orders)
                                         [(lib/< (by-desired-alias summarized-cols "min")
                                                 (meta/field-metadata :orders :created-at))])
                        (lib/with-join-fields [(meta/field-metadata :orders :created-at)
                                               (meta/field-metadata :orders :quantity)]))
        joined-query (lib/join products-summarized orders-join)
        joined-query-cols (lib/visible-columns joined-query)]
    (-> joined-query
        (lib/filter (lib/< (by-desired-alias joined-query-cols "Orders - Min of Created At__TOTAL") 100))
        (lib/filter (lib/> (lib/get-month (by-desired-alias joined-query-cols "min")) 6))
        (lib/filter (lib/= (by-desired-alias joined-query-cols "product count") 3)))))

;; TODO: do something about automagic join aliases getting out of date
(deftest ^:parallel replace-unrelated-type-affecting-join-test
  (testing "replaced when there's no type conflict"
    (is (=? {:stages
             [{:breakout [[:field {:effective-type :type/Text} (meta/id :products :category)]
                          [:field {:effective-type :type/DateTimeWithLocalTZ, :temporal-unit :month}
                           (meta/id :products :created-at)]]
               :aggregation [[:max {} [:field {:effective-type :type/DateTimeWithLocalTZ}
                                       (meta/id :products :created-at)]]
                             [:avg {} [:field {:effective-type :type/Float}
                                       (meta/id :products :price)]]
                             [:distinct {:name "product count"} [:field {:effective-type :type/BigInteger}
                                                                 (meta/id :products :id)]]]}
              {:joins [{:stages
                        [{:source-table (meta/id :orders)}],
                        :fields [[:field {:effective-type :type/DateTimeWithLocalTZ
                                          :join-alias "Orders - Min of Created At"}
                                  (meta/id :orders :created-at)]
                                 [:field {:effective-type :type/Integer
                                          :join-alias "Orders - Min of Created At"}
                                  (meta/id :orders :quantity)]],
                        :conditions [[:< {}
                                      [:field {:effective-type :type/DateTimeWithLocalTZ} "max"]
                                      [:field {:effective-type :type/DateTimeWithLocalTZ
                                               :join-alias "Orders - Min of Created At"}
                                       (meta/id :orders :created-at)]]]
                        :alias "Orders - Min of Created At"}]
               :filters [[:< {}
                          [:field {:effective-type :type/Float
                                   :join-alias "Orders - Min of Created At"}
                           (meta/id :orders :total)]
                          100]
                         [:> {} [:get-month {} [:field {:effective-type :type/DateTimeWithLocalTZ} "max"]] 6]
                         [:= {} [:field {:effective-type :type/Integer} "product count"] 3]]}]}
            (lib/replace-clause join-query 0
                                (first (lib/aggregations join-query 0))
                                (lib/max (by-name (lib/orderable-columns join-query 0) "CREATED_AT"))))))
  (testing "removed when types conflict"
    (is (=? {:stages
             [{:breakout [[:field {:effective-type :type/Text} (meta/id :products :category)]
                          [:field {:effective-type :type/DateTimeWithLocalTZ, :temporal-unit :month}
                           (meta/id :products :created-at)]]
               :aggregation [[:min {} [:get-month {} [:field {:effective-type :type/DateTimeWithLocalTZ}
                                                      (meta/id :products :created-at)]]]
                             [:avg {} [:field {:effective-type :type/Float}
                                       (meta/id :products :price)]]
                             [:distinct {:name "product count"} [:field {:effective-type :type/BigInteger}
                                                                 (meta/id :products :id)]]]}
              {}]}
            (lib/replace-clause join-query 0
                                (first (lib/aggregations join-query 0))
                                (lib/min (lib/get-month (by-name (lib/orderable-columns join-query 0) "CREATED_AT"))))))))

(deftest ^:parallel replace-join-condition-updates-alias
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                  (lib/join (meta/table-metadata :products))
                  (lib/join (-> (meta/table-metadata :products)
                                lib/join-clause
                                (lib/with-join-fields [(meta/field-metadata :products :category)])
                                (lib/with-join-alias "Products_II"))))
        second-join (second (lib/joins query))
        second-joins-condition (first (lib/join-conditions second-join))]
    (is (= ["Products" "Products_II"] (map :alias (lib/joins query))))
    (testing "should rename alias"
      (doseq [[description query] [["when Replacing Join"
                                    (lib/replace-clause
                                     query
                                     second-join
                                     (lib/join-clause (meta/table-metadata :products)
                                                      [(lib/= (meta/field-metadata :orders :user-id)
                                                              (meta/field-metadata :products :id))]))]
                                   ["when Replacing Join using old join"
                                    (lib/replace-clause
                                     query
                                     second-join
                                     (lib/with-join-conditions second-join
                                                               [(lib/= (meta/field-metadata :orders :user-id)
                                                                       (meta/field-metadata :products :id))]))]
                                   ["when Replacing Condition"
                                    (lib/replace-clause
                                     query
                                     second-joins-condition
                                     (lib/= (meta/field-metadata :orders :user-id)
                                            (meta/field-metadata :products :id)))]]]
        (testing description
          (is (= ["Products" "Products - User"]
                 (map :alias (lib/joins query)))))))
    (testing "should not rename alias"
      (doseq [[description new-query] [["when Replacing Join"
                                        (lib/replace-clause
                                         query
                                         second-join
                                         (-> (meta/table-metadata :products)
                                             (lib/join-clause [(lib/= (meta/field-metadata :orders :product-id)
                                                                      (meta/field-metadata :products :id))])
                                             (lib/with-join-fields
                                               [(meta/field-metadata :products :category)])
                                             (lib/with-join-alias "Products_II")))]
                                       ["when Replacing Join using old join"
                                        (lib/replace-clause
                                         query
                                         second-join
                                         (lib/with-join-fields second-join
                                           [(meta/field-metadata :products :id)]))]
                                       ["when Replacing same condition"
                                        (lib/replace-clause
                                         query
                                         second-joins-condition
                                         (lib/= (meta/field-metadata :orders :product-id)
                                                (meta/field-metadata :products :id)))]]]
        (testing description
          (is (= ["Products" "Products_II"]
                 (map :alias (lib/joins new-query)))))))))

(deftest ^:parallel replaced-join-gets-updated-alias-even-with-fks-to-same-field-test
  (testing "replaced join gets replaced alias even if the replaced fk points to the same field (#40676)"
    (let [orig-query (-> (lib/query meta/metadata-provider (meta/table-metadata :ic/reports))
                         (lib/join (lib/join-clause (meta/table-metadata :ic/accounts)
                                                    [(lib/= (meta/field-metadata :ic/reports :created-by)
                                                            (meta/field-metadata :ic/accounts :id))])))
          [orig-join] (lib/joins orig-query)
          ;; This simulates how the FE updates the join via lib/with-join-conditions and lib/replace-clause.
          new-query  (lib/replace-clause orig-query orig-join (lib/with-join-conditions
                                                               orig-join
                                                               [(lib/= (meta/field-metadata :ic/reports :updated-by)
                                                                       (meta/field-metadata :ic/accounts :id))]))
          [new-join] (lib/joins new-query)
          id->breakout-name (fn [query id]
                              (->> query
                                   lib/breakoutable-columns
                                   (m/find-first #(= id (:id %)))
                                   (lib/display-info query)
                                   :long-display-name))
          orig-name  (id->breakout-name orig-query (meta/id :ic/accounts :name))
          new-name   (id->breakout-name new-query (meta/id :ic/accounts :name))]
      (testing "join gets correct join alias"
        (is (= "IC Accounts - Created By" (:alias orig-join)))
        (is (= "IC Accounts - Updated By" (:alias new-join))))
      (testing "breakoutable columns have correct long display name"
        (is (= "IC Accounts - Created By → Name" orig-name))
        (is (= "IC Accounts - Updated By → Name" new-name))))))

(deftest ^:parallel stale-clauses-test-unrelated-refs-are-stable
  (testing "deleting eg. an aggregation should not break a downstream ref to a breakout (#59441)"
    (let [base1  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                     (lib/join (meta/table-metadata :products))
                     (lib/aggregate (lib/count))
                     (lib/aggregate (lib/sum (meta/field-metadata :orders :subtotal))))
          cols   (m/index-by :lib/desired-column-alias
                             (into []
                                   (lib.field.util/add-source-and-desired-aliases-xform base1)
                                   (lib/breakoutable-columns base1)))
          base2  (-> base1
                     (lib/breakout (get cols "Products__CATEGORY"))           ; Explicitly joined
                     (lib/breakout (get cols "PEOPLE__via__USER_ID__SOURCE")) ; Implicitly joined
                     lib/append-stage)
          [category] (lib/visible-columns base2)
          ;; Adding an expression based on one of the breakouts.
          query      (lib/expression base2 "WidgetOrNah" (lib/case [[(lib/= category "Widget") "Widget!"]] "Nah"))
          [cnt sum]  (lib/aggregations query 0)]
      (is (=? [:count {}]
              cnt))
      (is (=? [:sum {} [:field {} (meta/id :orders :subtotal)]]
              sum))
      (is (=? (update-in query [:stages 0 :aggregation] (comp vector first))
              (lib/remove-clause query 0 sum)))
      (is (=? (update-in query [:stages 0 :aggregation] (comp vec rest))
              (lib/remove-clause query 0 cnt))))))

(deftest ^:parallel stale-clauses-test-no-capture-of-later-aggregations
  (testing "deleting an aggregation in stage 0 should not delete refs to a similar aggregation in stage 1"
    (let [base1                     (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                                        (lib/join (meta/table-metadata :products))
                                        (lib/aggregate (lib/count))
                                        (lib/aggregate (lib/sum (meta/field-metadata :orders :subtotal))))
          cols                      (m/index-by
                                     :lib/desired-column-alias
                                     (into []
                                           (lib.field.util/add-source-and-desired-aliases-xform base1)
                                           (lib/breakoutable-columns base1)))
          base2                     (-> base1
                                        (lib/breakout (get cols "Products__CATEGORY"))             ; Explicitly joined
                                        (lib/breakout (get cols "PEOPLE__via__USER_ID__SOURCE"))   ; Implicitly joined
                                        lib/append-stage)
          [category _source count0] (lib/visible-columns base2)
          ;; Adding a second stage with: a filter on stage 0's count, its own count aggregation, and order-by
          ;; (stage 1's) count, descending.
          base3                     (-> base2
                                        (lib/filter (lib/> count0 100))
                                        (lib/aggregate (lib/count))
                                        (lib/breakout category))
          [_cat1 cnt1]              (lib/orderable-columns base3)
          query                     (lib/order-by base3 cnt1 :desc)
          [cnt0]                    (lib/aggregations query 0)]
      (is (=? [:count {}]
              cnt0))
      ;; Deleting the :count aggregation from stage 0 should:
      ;; - Removing the filter on stage 1, which references the :count from stage 0.
      ;; - Preserve the order-by on stage 1, which references the :count from stage 1.
      (is (=? (-> query
                  (update-in [:stages 0 :aggregation] (comp vec rest))
                  (update-in [:stages 1] dissoc :filters))
              (lib/remove-clause query 0 cnt0))))))

(deftest ^:parallel removing-previous-stage-filter-keeps-next-stage-expression-test
  (testing "#14193 removing a stage-0 filter does not drop an unrelated stage-1 expression"
    (let [q0    (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/filter (lib/> (meta/field-metadata :orders :subtotal) 0))
                    (lib/aggregate (lib/sum (meta/field-metadata :orders :total)))
                    lib/append-stage)
          sum   (first (lib/filterable-columns q0))
          query (lib/expression q0 "Double the fun" (lib/* sum 2))
          fltr  (first (lib/filters query -2))
          after (lib/remove-clause query -2 fltr)]
      (is (= 1 (count (lib/expressions after -1))))
      (is (empty? (lib/filters after -2))))))

(deftest ^:parallel remove-last-expression-unwraps-wrapping-stage-test
  (testing "#19745 removing the only expression in a wrapping stage collapses it back to a single stage"
    (let [query (-> (lib.tu/query-with-source-card)
                    lib/append-stage
                    (lib/expression "CC" (lib/+ 1 1)))
          expr  (first (lib/expressions query -1))
          after (lib/remove-clause query -1 expr)]
      (is (= 2 (lib/stage-count query)))
      (is (= 1 (lib/stage-count after))))))

(deftest ^:parallel remove-one-of-two-same-field-self-join-columns-test
  (testing "#41785 #46756 removing one of two columns that map to the same field but differ by join alias"
    (let [query  (-> (lib/query meta/metadata-provider (meta/table-metadata :products))
                     (lib/join (-> (lib/join-clause (meta/table-metadata :products)
                                                    [(lib/= (meta/field-metadata :products :id)
                                                            (meta/field-metadata :products :id))])
                                   (lib/with-join-alias "Products_2")
                                   (lib/with-join-fields :all))))
          ean-2  (m/find-first #(and (= (:id %) (meta/id :products :ean))
                                     (= "Products_2" (:lib/join-alias %)))
                               (lib/returned-columns query))
          query' (lib/remove-field query -1 ean-2)]
      (is (some? ean-2))
      (is (= (dec (count (lib/returned-columns query)))
             (count (lib/returned-columns query'))))
      (is (some (comp #{"Ean"} :display-name) (lib/returned-columns query'))))))

(deftest ^:parallel remove-join-drops-orphaned-field-refs-test
  (testing "#17514 removing a join drops references to its columns, leaving a valid query"
    (let [base    (lib.tu/query-with-join)
          cat-col (m/find-first (comp #{"Cat"} :lib/join-alias) (lib/returned-columns base))
          query   (lib/order-by base cat-col)
          removed (lib/remove-clause query (first (lib/joins query)))]
      (is (empty? (lib/joins removed)))
      (is (not-any? (comp #{"Cat"} :lib/join-alias) (lib/returned-columns removed)))
      (is (empty? (lib/order-bys removed))))))

(deftest ^:parallel remove-expression-used-in-breakout-cascades-test
  (testing "#32625 #31635 removing an expression removes a dependent breakout but keeps the aggregation"
    (let [query  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                     (lib/expression "promo" (lib/case [[(lib/> (meta/field-metadata :orders :discount) 0) 1]] 0))
                     (as-> q (lib/breakout q (lib/expression-ref q "promo")))
                     (lib/aggregate (lib/distinct (meta/field-metadata :orders :product-id))))
          query' (lib/remove-clause query (first (lib/expressions query)))]
      (is (empty? (lib/expressions query')))
      (is (empty? (lib/breakouts query')))
      (is (= 1 (count (lib/aggregations query')))))))

(deftest ^:parallel remove-clause-referencing-missing-field-test
  (testing "#33835 an aggregation/breakout on a field absent from the metadata provider can still be removed"
    ;; The query's own metadata provider deliberately omits Orders.total, but the aggregation/breakout is
    ;; built (via lib) over Orders.total from the full metadata provider, so the ref points at a field the
    ;; query itself cannot resolve.
    (let [mp    (lib.tu/mock-metadata-provider
                 {:database meta/database
                  :tables   [(meta/table-metadata :orders)]
                  :fields   (mapv #(meta/field-metadata :orders %) [:id :tax :quantity])})
          total (meta/field-metadata :orders :total)]
      (testing "aggregation"
        (let [query (lib/aggregate (lib/query mp (meta/table-metadata :orders)) (lib/avg total))]
          (is (= 1 (count (lib/aggregations query))))
          (is (empty? (lib/aggregations (lib/remove-clause query (first (lib/aggregations query))))))))
      (testing "binned breakout"
        (let [query (lib/breakout (lib/query mp (meta/table-metadata :orders))
                                  (lib/with-binning total {:strategy :num-bins :num-bins 10}))]
          (is (= 1 (count (lib/breakouts query))))
          (is (empty? (lib/breakouts (lib/remove-clause query (first (lib/breakouts query)))))))))))

(deftest ^:parallel remove-first-of-three-sums-keeps-downstream-filter-ref-test
  (testing "#48752 removing the first of three same-op aggregations keeps a downstream filter pointing at the right one"
    (let [q            (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                           (lib/aggregate (lib/sum (meta/field-metadata :orders :total)))
                           (lib/aggregate (lib/sum (meta/field-metadata :orders :subtotal)))
                           (lib/aggregate (lib/sum (meta/field-metadata :orders :tax)))
                           (lib/breakout (meta/field-metadata :orders :user-id))
                           lib/append-stage)
          subtotal-col (m/find-first (comp #{"Sum of Subtotal"} :display-name) (lib/filterable-columns q))
          q            (lib/filter q (lib/>= subtotal-col 10))
          q'           (lib/remove-clause q 0 (first (lib/aggregations q 0)))
          filter-col   (->> (lib/filters q' 1)
                            first
                            (lib.fe-util/number-filter-parts q' 1)
                            :column)]
      (is (= "Sum of Subtotal" (:display-name (lib/display-info q' 1 filter-col)))))))
