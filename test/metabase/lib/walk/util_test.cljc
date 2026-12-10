(ns metabase.lib.walk.util-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.query :as lib.query]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.macros :as lib.tu.macros]
   [metabase.lib.walk.util :as lib.walk.util]
   [metabase.util.malli :as mu]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(deftest ^:parallel all-source-table-ids-test
  (testing (str "make sure that `all-table-ids` can properly find all Tables in the query, even in cases where a map "
                "has a `:source-table` and some of its children also have a `:source-table`")
    (is (= (lib.tu.macros/$ids nil
             #{$$checkins $$venues $$users $$categories})
           (lib.walk.util/all-source-table-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :joins        [{:source-table $$venues
                                :alias        "V"
                                :condition    [:=
                                               $checkins.venue-id
                                               &V.venues.id]}
                               {:source-query {:source-table $$users
                                               :joins        [{:source-table $$categories
                                                               :alias        "Cat"
                                                               :condition    [:=
                                                                              $users.id
                                                                              &Cat.categories.id]}]}
                                :alias        "U"
                                :condition    [:=
                                               $checkins.user-id
                                               &U.users.id]}]})))))))

(deftest ^:parallel all-field-ids-test
  (mu/disable-enforcement
    (is (= #{1 2}
           (lib/all-field-ids
            {:lib/type :mbql/query
             :database 1
             :stages   [{:lib/type     :mbql.stage/mbql
                         :fields       [[:field {} 1]
                                        [:field {} 2]
                                        [:field {} "wow"]]
                         :source-table 1}]})))))

(deftest ^:parallel all-source-card-ids-legacy-native-query-template-tags-test
  (let [query {:database 1
               :type     :native
               :native   {:query         "SELECT *;"
                          :template-tags {"tag_1" {:type    :card
                                                   :card-id 100}
                                          "tag_2" {:type    :card
                                                   :card-id 200}}}}]
    (mu/disable-enforcement
      (is (= #{100 200}
             (lib/all-source-card-ids (lib/query meta/metadata-provider query)))))))

(deftest ^:parallel all-source-card-ids-legacy-query-source-card-test
  (let [query {:database 1
               :type     :query
               :query    {:source-query {:source-table "card__1000"}}}]
    (is (= #{1000}
           (lib/all-source-card-ids (lib/query meta/metadata-provider query))))))

(deftest ^:parallel all-source-card-ids-mbql5-native-query-template-tags-test
  (let [query (lib/query meta/metadata-provider {:lib/type      :mbql.stage/native
                                                 :native        "SELECT *;"
                                                 :template-tags {"tag_1" {:name         "tag_1"
                                                                          :display-name "Tag 1"
                                                                          :type         :card
                                                                          :card-id      100}
                                                                 "tag_2" {:name         "tag_2"
                                                                          :display-name "Tag 2"
                                                                          :type         :card
                                                                          :card-id      200}}})]
    (is (= #{100 200}
           (lib/all-source-card-ids (lib/query meta/metadata-provider query))))))

(deftest ^:parallel all-source-card-ids-source-card-test
  (let [mp      (lib.tu/metadata-provider-with-cards-for-queries
                 meta/metadata-provider
                 [(lib/query meta/metadata-provider (lib.metadata/table meta/metadata-provider (meta/id :venues)))])
        query-with-source-card (lib/query mp (lib.metadata/card mp 1))]
    (is (= #{1}
           (lib/all-source-card-ids query-with-source-card)))))

(deftest ^:parallel all-template-tag-table-ids-test
  (let [query (lib.query/query-with-stages
               meta/metadata-provider
               [{:lib/type      :mbql.stage/native
                 :native        "SELECT * FROM {{orders}}"
                 :template-tags {"orders" {:name         "orders"
                                           :display-name "Orders"
                                           :type         :table
                                           :table-id     (meta/id :orders)}}}])]
    (is (= #{(meta/id :orders)}
           (lib.walk.util/all-template-tag-table-ids query)))))

(deftest ^:parallel all-implicitly-joined-field-ids-test
  (testing "Returns field IDs from implicitly joined tables (fields with :source-field but no :join-alias)"
    (is (= (lib.tu.macros/$ids nil #{%venues.name %users.name})
           (lib/all-implicitly-joined-field-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :fields [[:field $venues.name {:source-field %checkins.venue-id}]
                         [:field $users.name {:source-field %checkins.user-id}]]})))))))

(deftest ^:parallel all-implicitly-joined-field-ids-test-2
  (testing "Ignores explicit joins (fields with both :source-field and :join-alias)"
    (is (= #{}
           (lib/all-implicitly-joined-field-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :fields [[:field $venues.name {:source-field %checkins.venue-id
                                               :join-alias "V"}]]
                :joins [{:source-table $$venues
                         :alias "V"
                         :condition [:= $checkins.venue-id &V.venues.id]}]})))))))

(deftest ^:parallel all-implicitly-joined-field-ids-test-3
  (testing "Works with breakouts and aggregations"
    (is (= (lib.tu.macros/$ids nil #{%venues.name})
           (lib/all-implicitly-joined-field-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :breakout [[:field $venues.name {:source-field %checkins.venue-id}]]
                :aggregation [[:count]]})))))))

(deftest ^:parallel all-implicitly-joined-field-ids-test-4
  (testing "Works with filters"
    (is (= (lib.tu.macros/$ids nil #{%venues.name})
           (lib/all-implicitly-joined-field-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :filter [:= [:field $venues.name {:source-field %checkins.venue-id}] "Bird's Nest"]})))))))

(deftest ^:parallel all-implicitly-joined-field-ids-test-5
  (testing "Works with aggregations"
    (is (= (lib.tu.macros/$ids nil #{%venues.price})
           (lib/all-implicitly-joined-field-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :aggregation [[:sum [:field $venues.price {:source-field %checkins.venue-id}]]]})))))))

(deftest ^:parallel all-implicitly-joined-field-ids-test-6
  (testing "Works with order-by"
    (is (= (lib.tu.macros/$ids nil #{%venues.name})
           (lib/all-implicitly-joined-field-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :order-by [[:asc [:field $venues.name {:source-field %checkins.venue-id}]]]})))))))

(deftest ^:parallel all-implicitly-joined-field-ids-test-7
  (testing "Works in join conditions"
    (is (= (lib.tu.macros/$ids nil #{%categories.name})
           (lib/all-implicitly-joined-field-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$venues
                :joins [{:source-table $$users
                         :alias "U"
                         :condition [:= [:field $categories.name {:source-field %venues.category-id}] &U.users.name]}]})))))))

(deftest ^:parallel all-implicitly-joined-field-ids-test-8
  (testing "Ignores string field names (should only collect integer field IDs) - GHY-3085"
    (mu/disable-enforcement
      (is (= #{}
             (lib.walk.util/all-implicitly-joined-field-ids
              [:field {:source-field 1} "CITY"]))))))

(deftest ^:parallel all-implicitly-joined-table-ids-test
  (testing "Returns table IDs from implicit joins by resolving FK relationships"
    (is (= (lib.tu.macros/$ids nil #{$$venues $$users})
           (lib/all-implicitly-joined-table-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :fields [[:field $venues.name {:source-field %checkins.venue-id}]
                         [:field $users.name {:source-field %checkins.user-id}]]})))))))

(deftest ^:parallel all-implicitly-joined-table-ids-test-2
  (testing "Returns empty set when no implicit joins"
    (is (= nil
           (lib/all-implicitly-joined-table-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :fields [$checkins.id $checkins.date]})))))))

(deftest ^:parallel all-implicitly-joined-table-ids-test-3
  (testing "Ignores explicit joins"
    (is (= nil
           (lib/all-implicitly-joined-table-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :fields [[:field $venues.name {:source-field %checkins.venue-id
                                               :join-alias "V"}]]
                :joins [{:source-table $$venues
                         :alias "V"
                         :condition [:= $checkins.venue-id &V.venues.id]}]})))))))

(deftest ^:parallel all-implicitly-joined-table-ids-test-4
  (testing "Works with breakouts"
    (is (= (lib.tu.macros/$ids nil #{$$venues})
           (lib/all-implicitly-joined-table-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :breakout [[:field $venues.name {:source-field %checkins.venue-id}]]
                :aggregation [[:count]]})))))))

(deftest ^:parallel all-implicitly-joined-table-ids-test-5
  (testing "Works with filters"
    (is (= (lib.tu.macros/$ids nil #{$$venues})
           (lib/all-implicitly-joined-table-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :filter [:= [:field $venues.name {:source-field %checkins.venue-id}] "Bird's Nest"]})))))))

(deftest ^:parallel all-implicitly-joined-table-ids-test-6
  (testing "Works with aggregations"
    (is (= (lib.tu.macros/$ids nil #{$$venues})
           (lib/all-implicitly-joined-table-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :aggregation [[:sum [:field $venues.price {:source-field %checkins.venue-id}]]]})))))))

(deftest ^:parallel all-implicitly-joined-table-ids-test-7
  (testing "Works with order-by"
    (is (= (lib.tu.macros/$ids nil #{$$venues})
           (lib/all-implicitly-joined-table-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$checkins
                :order-by [[:asc [:field $venues.name {:source-field %checkins.venue-id}]]]})))))))

(deftest ^:parallel all-implicitly-joined-table-ids-test-8
  (testing "Works in join conditions"
    (is (= (lib.tu.macros/$ids nil #{$$categories})
           (lib/all-implicitly-joined-table-ids
            (lib/query
             meta/metadata-provider
             (lib.tu.macros/mbql-query nil
               {:source-table $$venues
                :joins [{:source-table $$users
                         :alias "U"
                         :condition [:= [:field $categories.name {:source-field %venues.category-id}] &U.users.name]}]})))))))

(deftest ^:parallel all-referenced-entity-ids-mbql-test
  (let [card-id        1
        metric-id      100
        segment-id     200
        measure-id     300
        products-query (lib/query meta/metadata-provider (meta/table-metadata :products))
        metric-query   (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                           (lib/aggregate (lib/sum (meta/field-metadata :orders :total))))
        measure-query  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                           (lib/aggregate (lib/sum (meta/field-metadata :orders :total))))
        segment-query  (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                           (lib/filter (lib/> (meta/field-metadata :orders :total) 100)))
        mp             (-> meta/metadata-provider
                           (lib.tu/metadata-provider-with-card-from-query card-id products-query)
                           (lib.tu/metadata-provider-with-card-from-query metric-id metric-query {:type :metric})
                           (lib.tu/mock-metadata-provider
                            {:segments [{:id         segment-id
                                         :name       "Big orders"
                                         :table-id   (meta/id :orders)
                                         :definition segment-query}]
                             :measures [{:id         measure-id
                                         :name       "Sum of totals"
                                         :table-id   (meta/id :orders)
                                         :definition measure-query}]}))
        query          (-> (lib/query mp (meta/table-metadata :orders))
                           (lib/join (lib.metadata/card mp card-id))
                           (lib/aggregate (lib.metadata/metric mp metric-id))
                           (lib/aggregate (lib.metadata/measure mp measure-id))
                           (lib/filter (lib.metadata/segment mp segment-id)))]
    (is (= {:table   #{(meta/id :orders)}
            :card    #{card-id metric-id}
            :metric  #{metric-id}
            :measure #{measure-id}
            :segment #{segment-id}
            :snippet #{}}
           (lib/all-referenced-entity-ids [query])))))

(deftest ^:parallel all-referenced-entity-ids-native-test
  (let [card-id    1
        snippet-id 2
        table-id   (meta/id :orders)
        card-tag   (str "#" card-id "-my-card")
        query      (lib.query/query-with-stages
                    meta/metadata-provider
                    [{:lib/type      :mbql.stage/native
                      :native        (str "SELECT * FROM {{" card-tag "}} INNER JOIN {{table}} ON 1 = 1 WHERE {{category}} AND {{snippet}}")
                      :template-tags {card-tag {:name         card-tag
                                                :display-name "My Card"
                                                :type         :card
                                                :card-id      card-id}
                                      "table"    {:name         "table"
                                                  :display-name "Orders"
                                                  :type         :table
                                                  :table-id     table-id}
                                      "category" {:name         "category"
                                                  :display-name "Category"
                                                  :type         :dimension
                                                  :field-id     (meta/id :products :category)
                                                  :widget-type  :string/=}
                                      "snippet"  {:name         "snippet"
                                                  :display-name "Snippet"
                                                  :type         :snippet
                                                  :snippet-name "my-snippet"
                                                  :snippet-id   snippet-id}}}])]
    (is (= {:table   #{(meta/id :products) table-id}
            :card    #{card-id}
            :metric  #{}
            :measure #{}
            :segment #{}
            :snippet #{snippet-id}}
           (lib/all-referenced-entity-ids [query])))))

(deftest ^:parallel all-referenced-entity-ids-implicitly-joinable-table-test
  (testing ":include-implicitly-joinable? adds the source Table's columns' FK-target Tables to :table"
    (let [query (lib/query meta/metadata-provider (meta/table-metadata :orders))]
      (is (= #{(meta/id :orders)}
             (:table (lib/all-referenced-entity-ids [query])))
          "without the option, only the source Table is referenced")
      (is (= #{(meta/id :orders) (meta/id :people) (meta/id :products)}
             (:table (lib/all-referenced-entity-ids [query] {:include-implicitly-joinable? true})))
          "with the option, the FK-target Tables of the source columns are included too"))))

(deftest ^:parallel all-referenced-entity-ids-implicitly-joinable-card-test
  (testing ":include-implicitly-joinable? adds a source Card's result-metadata columns' FK-target Tables to :table"
    (let [card-id 1
          mp      (lib.tu/metadata-provider-with-card-from-query
                   meta/metadata-provider card-id
                   (lib/query meta/metadata-provider (meta/table-metadata :orders)))
          query   (lib/query mp (lib.metadata/card mp card-id))]
      (is (= #{}
             (:table (lib/all-referenced-entity-ids [query])))
          "without the option, the Card source references no Tables")
      (is (= #{(meta/id :people) (meta/id :products)}
             (:table (lib/all-referenced-entity-ids [query] {:include-implicitly-joinable? true})))
          "with the option, the Card columns' FK-target Tables are included"))))

(deftest ^:parallel all-referenced-entity-ids-implicitly-joinable-result-metadata-fk-override-test
  (testing ":include-implicitly-joinable? follows an FK target set on a Card's result metadata even when the raw Field
            has no such FK"
    (let [products-query (lib/query meta/metadata-provider (meta/table-metadata :products))
          returned       (lib/returned-columns products-query)
          plain-mp       (lib.tu/metadata-provider-with-card-from-query meta/metadata-provider 1 products-query)
          override-mp    (lib.tu/metadata-provider-with-card-from-query
                          meta/metadata-provider 2 products-query
                          {:result-metadata (mapv (fn [col]
                                                    (cond-> col
                                                      (= (:id col) (meta/id :products :price))
                                                      (assoc :fk-target-field-id (meta/id :people :id))))
                                                  returned)})]
      (is (= #{}
             (:table (lib/all-referenced-entity-ids
                      [(lib/query plain-mp (lib.metadata/card plain-mp 1))]
                      {:include-implicitly-joinable? true})))
          "PRODUCTS columns have no raw FKs, so nothing is implicitly joinable")
      (is (= #{(meta/id :people)}
             (:table (lib/all-referenced-entity-ids
                      [(lib/query override-mp (lib.metadata/card override-mp 2))]
                      {:include-implicitly-joinable? true})))
          "the result-metadata FK-target override pulls in PEOPLE, which the raw PRODUCTS.PRICE Field does not reference"))))

(defn- snippet-tag [snippet-name snippet-id]
  {:name         (str "snippet: " snippet-name)
   :display-name (str "Snippet: " snippet-name)
   :type         :snippet
   :snippet-name snippet-name
   :snippet-id   snippet-id})

(defn- native-query-with-tags [mp tags]
  (lib.query/query-with-stages
   mp
   [{:lib/type      :mbql.stage/native
     :native        (str "SELECT * FROM " (str/join " " (map #(str "{{" % "}}") (keys tags))))
     :template-tags tags}]))

(deftest ^:parallel all-referenced-entity-ids-recursive-snippet-test
  (testing "follows snippet -> snippet and snippet -> card edges through the snippets' stored template tags"
    (let [card-id  5
          outer-id 10
          inner-id 11
          card-tag (str "#" card-id "-products")
          mp       (-> meta/metadata-provider
                       (lib.tu/metadata-provider-with-card-from-query
                        card-id
                        (lib/query meta/metadata-provider (meta/table-metadata :products)))
                       (lib.tu/mock-metadata-provider
                        {:native-query-snippets
                         [{:id            outer-id
                           :name          "outer"
                           :template-tags {"snippet: inner" (snippet-tag "inner" inner-id)}}
                          {:id            inner-id
                           :name          "inner"
                           :template-tags {card-tag {:name         card-tag
                                                     :display-name "Products"
                                                     :type         :card
                                                     :card-id      card-id}}}]}))
          query    (native-query-with-tags mp {"snippet: outer" (snippet-tag "outer" outer-id)})]
      (is (= {:table   #{(meta/id :products)}
              :card    #{card-id}
              :metric  #{}
              :measure #{}
              :segment #{}
              :snippet #{outer-id inner-id}}
             (lib/all-referenced-entity-ids-recursive query))))))

(deftest ^:parallel all-referenced-entity-ids-recursive-measure-segment-test
  (testing "follows measure -> segment (inside sum-where) and segment -> segment edges"
    (let [inner-segment-id 200
          outer-segment-id 201
          measure-id       300
          orders           (meta/table-metadata :orders)
          total            (meta/field-metadata :orders :total)
          mp1              (lib.tu/mock-metadata-provider
                            meta/metadata-provider
                            {:segments [{:id         inner-segment-id
                                         :name       "Big orders"
                                         :table-id   (meta/id :orders)
                                         :definition (-> (lib/query meta/metadata-provider orders)
                                                         (lib/filter (lib/> total 100)))}]})
          mp2              (lib.tu/mock-metadata-provider
                            mp1
                            {:segments [{:id         outer-segment-id
                                         :name       "Big orders, again"
                                         :table-id   (meta/id :orders)
                                         :definition (-> (lib/query mp1 orders)
                                                         (lib/filter (lib.metadata/segment mp1 inner-segment-id)))}]})
          mp               (lib.tu/mock-metadata-provider
                            mp2
                            {:measures [{:id         measure-id
                                         :name       "Sum of big totals"
                                         :table-id   (meta/id :orders)
                                         :definition (lib/aggregate
                                                      (lib/query mp2 orders)
                                                      (lib/sum-where total
                                                                     (lib.metadata/segment mp2 outer-segment-id)))}]})
          query            (-> (lib/query mp orders)
                               (lib/aggregate (lib.metadata/measure mp measure-id)))]
      (is (= {:table   #{(meta/id :orders)}
              :card    #{}
              :metric  #{}
              :measure #{measure-id}
              :segment #{outer-segment-id inner-segment-id}
              :snippet #{}}
             (lib/all-referenced-entity-ids-recursive query))))))

(deftest ^:parallel all-referenced-entity-ids-recursive-cycle-test
  (testing "a snippet cycle terminates"
    (let [mp    (lib.tu/mock-metadata-provider
                 meta/metadata-provider
                 {:native-query-snippets [{:id 20, :name "a", :template-tags {"snippet: b" (snippet-tag "b" 21)}}
                                          {:id 21, :name "b", :template-tags {"snippet: a" (snippet-tag "a" 20)}}]})
          query (native-query-with-tags mp {"snippet: a" (snippet-tag "a" 20)})]
      (is (= #{20 21}
             (:snippet (lib/all-referenced-entity-ids-recursive query))))))
  (testing "a Card cycle (legacy queries) terminates"
    (let [mp    (lib.tu/mock-metadata-provider
                 meta/metadata-provider
                 {:cards [{:id            1
                           :name          "a"
                           :database-id   (meta/id)
                           :dataset-query {:database (meta/id), :type :query, :query {:source-table "card__2"}}}
                          {:id            2
                           :name          "b"
                           :database-id   (meta/id)
                           :dataset-query {:database (meta/id), :type :query, :query {:source-table "card__1"}}}]})
          query (lib/query mp (lib.metadata/card mp 1))]
      (is (= #{1 2}
             (:card (lib/all-referenced-entity-ids-recursive query)))))))

(deftest ^:parallel all-referenced-entity-ids-recursive-unresolvable-test
  (testing "ids the metadata provider cannot resolve are kept in the result but not followed"
    (let [query (native-query-with-tags meta/metadata-provider {"snippet: ghost" (snippet-tag "ghost" 999)})]
      (is (= #{999}
             (:snippet (lib/all-referenced-entity-ids-recursive query)))))))

(defn- replace-card-ids-provider []
  (lib.tu/mock-metadata-provider
   meta/metadata-provider
   {:cards (for [[id card-name] [[1 "Venues"] [2 "Categories"] [3 "Venue count"] [4 "Untouched"]
                                 [10 "Venues, copied"] [20 "Categories copy"] [30 "Count copy"]]]
             {:id            id
              :name          card-name
              :type          (if (#{3 30} id) :metric :question)
              :database-id   (meta/id)
              :dataset-query (cond-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                               (#{3 30} id) (lib/aggregate (lib/count)))})}))

(deftest ^:parallel replace-card-ids-mbql-test
  (let [mp       (replace-card-ids-provider)
        query    (-> (lib/query mp (lib.metadata/card mp 1))
                     (lib/join (lib/join-clause (lib.metadata/card mp 2)
                                                [(lib/= (meta/field-metadata :venues :category-id)
                                                        (meta/field-metadata :categories :id))]))
                     (lib/aggregate (lib.metadata/metric mp 3))
                     lib/append-stage
                     (lib/join (lib/join-clause (lib.metadata/card mp 4)
                                                [(lib/= (meta/field-metadata :venues :id)
                                                        (meta/field-metadata :venues :id))])))
        replaced (lib/replace-card-ids query {1 10, 2 20, 3 30})]
    (testing "the source card of a stage, the source card of a join and the card of a metric are replaced"
      (is (=? {:stages [{:source-card 10
                         :joins       [{:stages [{:source-card 20}]}]
                         :aggregation [[:metric {} 30]]}
                        {:joins [{:stages [{:source-card 4}]}]}]}
              replaced)))
    (testing "every card the query reads is replaced, and a card the map leaves out is kept"
      (is (= #{4 10 20 30} (lib/all-source-card-ids replaced))))
    (testing "an empty map changes nothing"
      (is (= query (lib/replace-card-ids query {}))))))

(deftest ^:parallel replace-card-ids-native-test
  (let [mp       (replace-card-ids-provider)
        query    (lib/native-query mp (str "SELECT * FROM {{#1-venues}} v JOIN {{ #4 }} u ON v.ID = u.ID"
                                           " [[WHERE v.ID IN (SELECT ID FROM {{ #1 }}) AND v.NAME = {{  name}}]]"
                                           " -- {{#1}} in a comment"))
        tag-ids  (into {} (map (juxt :name :id)) (lib/template-tags query))
        replaced (lib/replace-card-ids query {1 10})]
    (testing "a card tag gets the new card's id in its SQL text, its name and its card id, and keeps its slug"
      (is (= (str "SELECT * FROM {{#10-venues}} v JOIN {{ #4 }} u ON v.ID = u.ID"
                  " [[WHERE v.ID IN (SELECT ID FROM {{ #10 }}) AND v.NAME = {{  name}}]]"
                  " -- {{#1}} in a comment")
             (lib/raw-native-query replaced)))
      (is (=? {"#10-venues" {:display-name "#10 Venues", :card-id 10, :id (tag-ids "#1-venues")}
               "#4"         {:card-id 4, :id (tag-ids "#4")}
               "#10"        {:display-name "#10", :card-id 10, :id (tag-ids "#1")}
               "name"       {:id (tag-ids "name")}}
              (into {} (map (juxt :name identity)) (lib/template-tags replaced)))))
    (testing "the tags are those the SQL text names"
      (is (= (set (map :name (lib/template-tags replaced)))
             (set (map :name (lib/template-tags (lib/with-native-query replaced (lib/raw-native-query replaced))))))))
    (testing "a stage with no card tag of the map is left as it is"
      (is (= query (lib/replace-card-ids query {2 20}))))
    (testing "the new card needs no metadata"
      (is (str/starts-with? (lib/raw-native-query (lib/replace-card-ids query {1 99})) "SELECT * FROM {{#99-venues}} v")))
    (testing "two tags that come to name one card under one name become one"
      (let [query (lib/native-query mp "SELECT * FROM {{#1}} a JOIN {{#2}} b ON a.ID = b.ID")]
        (is (= ["#10"] (map :name (lib/template-tags (lib/replace-card-ids query {1 10, 2 10})))))))))

(defn- with-tag-display-name
  [query tag-name display-name]
  (lib/with-template-tags query (mapv #(cond-> % (= tag-name (:name %)) (assoc :display-name display-name))
                                      (lib/template-tags query))))

(deftest ^:parallel replace-card-ids-native-round-trip-test
  (let [mp    (replace-card-ids-provider)
        query (-> (lib/native-query mp (str "SELECT *\n  FROM {{ #1-venues }} v\n  JOIN {{#2}} c ON v.CATEGORY_ID = c.ID"
                                            "\n [[ WHERE v.ID = {{ id }} ]] /* {{#1}} */ -- {{ #2 }}"))
                  (with-tag-display-name "#2" "Categories, by hand"))
        there (lib/replace-card-ids query {1 10, 2 20})
        back  (lib/replace-card-ids there {10 1, 20 2})]
    (testing "a card tag keeps a display name set by hand, and a default one follows the new name"
      (is (=? {"#10-venues" {:display-name "#10 Venues"}
               "#20"        {:display-name "Categories, by hand"}}
              (into {} (map (juxt :name identity)) (lib/template-tags there)))))
    (testing "replacing the ids and then replacing them back gives the query unchanged"
      (is (= query back)))
    (testing "and the same the other way round"
      (is (= there (lib/replace-card-ids back {1 10, 2 20}))))))
