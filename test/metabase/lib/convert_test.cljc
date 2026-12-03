(ns metabase.lib.convert-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.lib.convert/->legacy-native-query {:namespaces [metabase.lib.convert-test]}}}}}}
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [are deftest is testing]]
   [metabase.legacy-mbql.normalize :as mbql.normalize]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.options :as lib.options]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.util.malli.registry :as mr]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(deftest ^:parallel ->mbql5-test
  (is (=? {:lib/type :mbql/query
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 1}
                      {:lib/type    :mbql.stage/mbql
                       :fields      [[:field {:lib/uuid string?} 2]
                                     [:field {:lib/uuid string?, :temporal-unit :month} 3]]
                       :aggregation [[:count {:lib/uuid string?}]]}]
           :database 1}
          (lib.convert/->mbql5
           {:database 1
            :type     :query
            :query    {:source-query {:source-table 1}
                       :fields       [[:field 2 nil]
                                      [:field 3 {:temporal-unit :month}]]
                       :aggregation  [[:count]]}})))
  (testing ":field clause"
    (are [clause expected] (=? expected
                               (lib.convert/->mbql5 clause))
      [:field 2 nil]                     [:field {:lib/uuid string?} 2]
      [:field 3 {:temporal-unit :month}] [:field {:lib/uuid string?, :temporal-unit :month} 3])))

(deftest ^:parallel ->mbql5-idempotency-test
  (is (=? {:lib/type :mbql/query
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 1}
                      {:lib/type    :mbql.stage/mbql
                       :fields      [[:field {:lib/uuid string?} 2]
                                     [:field {:lib/uuid string?, :temporal-unit :month} 3]]
                       :aggregation [[:count {:lib/uuid string?}]]}]
           :database 1}
          (lib.convert/->mbql5
           (lib.convert/->mbql5
            {:database 1
             :type     :query
             :query    {:source-query {:source-table 1}
                        :fields       [[:field 2 nil]
                                       [:field 3 {:temporal-unit :month}]]
                        :aggregation  [[:count]]}})))))

(deftest ^:parallel ->mbql5-idempotency-test-2
  (testing ":field clause"
    (are [clause expected] (=? expected
                               (lib.convert/->mbql5 (lib.convert/->mbql5 clause)))
      [:field 2 nil]                     [:field {:lib/uuid string?} 2]
      [:field 3 {:temporal-unit :month}] [:field {:lib/uuid string?, :temporal-unit :month} 3])))

(deftest ^:parallel ->mbql5-idempotency-test-3
  (testing "Calling ->mbql5 on something already MBQL 5 should no-op instead of adding duplicate options maps"
    (let [clause [[:=
                   {:lib/uuid "1cb124b0-757f-4717-b8ee-9cf12a7c3f62"}
                   [:field
                    {:lib/uuid "a2eb96a0-420b-4465-817d-f3c9f789eff4"}
                    (meta/id :users :id)]
                   [:field
                    {:base-type  :type/Integer
                     :join-alias "checkins_by_user"
                     :lib/uuid   "b23a769d-774a-4eb5-8fb8-1f6a33c9a8d5"}
                    "USER_ID"]]]]
      (is (= clause
             (lib.convert/->mbql5 clause))))))

(deftest ^:parallel ->mbql5-joins-test
  (is (=? {:lib/type :mbql/query
           :database (meta/id)
           :stages   [{:lib/type    :mbql.stage/mbql
                       :fields      [[:field
                                      {:lib/uuid string?, :join-alias "CATEGORIES__via__CATEGORY_ID"}
                                      (meta/id :categories :name)]]
                       :joins       [{:lib/type    :mbql/join
                                      :alias       "CATEGORIES__via__CATEGORY_ID"
                                      :conditions  [[:=
                                                     {:lib/uuid string?}
                                                     [:field
                                                      {:lib/uuid string?}
                                                      (meta/id :venues :category-id)]
                                                     [:field
                                                      {:lib/uuid string?, :join-alias "CATEGORIES__via__CATEGORY_ID"}
                                                      (meta/id :categories :id)]]]
                                      :strategy    :left-join
                                      :fk-field-id (meta/id :venues :category-id)
                                      :stages      [{:lib/type     :mbql.stage/mbql
                                                     :source-table (meta/id :venues)}]}]}]}
          (lib.convert/->mbql5
           {:database (meta/id)
            :type     :query
            :query    {:source-table (meta/id :categories)
                       :fields [[:field (meta/id :categories :name) {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]
                       :joins  [{:alias        "CATEGORIES__via__CATEGORY_ID"
                                 :source-table (meta/id :venues)
                                 :condition    [:=
                                                [:field (meta/id :venues :category-id) nil]
                                                [:field (meta/id :categories :id) {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]
                                 :strategy     :left-join
                                 :fk-field-id  (meta/id :venues :category-id)}]}}))))

(deftest ^:parallel ->mbql5-native-query-test
  (testing "template tag dimensions are converted"
    (let [original  {:type     :native
                     :native
                     {:query "SELECT count(*) AS count FROM PUBLIC.PEOPLE WHERE true [[AND {{NAME}}]]"
                      :template-tags
                      {"NAME"
                       {:name         "NAME"
                        :display-name "Name"
                        :type         :dimension
                        :field-id     866
                        :widget-type  :string/=
                        :default      nil}}}
                     :database 76}
          converted (lib.convert/->mbql5 original)]
      (is (=? {:stages [{:template-tags [{:field-id 866}]}]}
              converted))
      (is (mr/validate :metabase.lib.schema/query converted)))))

(deftest ^:parallel ->mbql5-joins-default-alias-test
  (let [original {:database (meta/id)
                  :type     :query
                  :query    {:source-table (meta/id :categories)
                             :joins        [{:source-table (meta/id :venues)
                                             :condition    [:=
                                                            [:field (meta/id :venues :category-id) nil]
                                                            [:field (meta/id :categories :id) nil]]
                                             :strategy     :left-join}
                                            {:source-table (meta/id :checkins)
                                             :condition    [:=
                                                            [:field (meta/id :venues :id) nil]
                                                            [:field (meta/id :checkins :venue-id) nil]]
                                             :strategy     :left-join}]}}]
    (is (=? {:lib/type :mbql/query
             :database (meta/id)
             :stages   [{:lib/type :mbql.stage/mbql
                         :joins    [{:lib/type    :mbql/join
                                     :alias       "__join"
                                     :conditions  [[:=
                                                    {:lib/uuid string?}
                                                    [:field
                                                     {:lib/uuid string?}
                                                     (meta/id :venues :category-id)]
                                                    [:field
                                                     {:lib/uuid string?}
                                                     (meta/id :categories :id)]]]
                                     :strategy    :left-join
                                     :stages      [{:lib/type     :mbql.stage/mbql
                                                    :source-table (meta/id :venues)}]}
                                    {:lib/type    :mbql/join
                                     :alias       "__join_2"
                                     :conditions  [[:=
                                                    {:lib/uuid string?}
                                                    [:field
                                                     {:lib/uuid string?}
                                                     (meta/id :venues :id)]
                                                    [:field
                                                     {:lib/uuid string?}
                                                     (meta/id :checkins :venue-id)]]]
                                     :strategy    :left-join
                                     :stages      [{:lib/type     :mbql.stage/mbql
                                                    :source-table (meta/id :checkins)}]}]}]}
            (lib.convert/->mbql5 original)))))

(deftest ^:parallel ->mbql5-join-fields-test
  (testing "#29898"
    (is (=? {:lib/type :mbql/query
             :stages   [{:lib/type     :mbql.stage/mbql
                         :joins        [{:alias       "Cat"
                                         :fields      [[:field {:lib/uuid string?, :join-alias "Cat"} 1]]
                                         :conditions  [[:=
                                                        {:lib/uuid string?}
                                                        [:field {:lib/uuid string?} 2]
                                                        [:field {:lib/uuid string?} 2]]]
                                         :lib/type    :mbql/join
                                         :stages      [{:lib/type     :mbql.stage/mbql
                                                        :source-table 3}]}]
                         :limit        1
                         :source-table 4}]
             :database 5}
            (lib.convert/->mbql5
             {:database 5
              :type     :query
              :query    {:joins        [{:source-table 3
                                         :alias        "Cat"
                                         :condition    [:= [:field 2 nil] [:field 2 nil]]
                                         :fields       [[:field 1 {:join-alias "Cat"}]]}]
                         :limit        1
                         :source-table 4}})))))

(deftest ^:parallel aggregation-options-test
  (is (=? {:lib/type :mbql/query
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 1
                       :aggregation  [[:sum
                                       {:lib/uuid string?, :display-name "Revenue"}
                                       [:field {:lib/uuid string?} 1]]]}]}
          (lib.convert/->mbql5 {:type  :query
                                :database 5
                                :query {:source-table 1
                                        :aggregation  [[:aggregation-options
                                                        [:sum [:field 1 nil]]
                                                        {:display-name "Revenue"}]]}}))))

(deftest ^:parallel multi-argument-string-comparison-test
  (doseq [tag [:contains :starts-with :ends-with :does-not-contain]]
    (testing (str tag)
      (testing "with two arguments (legacy style)"
        (testing "->mbql5"
          (is (=? [tag {:lib/uuid string?} [:field {} 12] "ABC"]
                  (lib.convert/->mbql5 [tag [:field 12 nil] "ABC"])))
          (is (=? [tag {:lib/uuid string?, :case-sensitive false} [:field {} 12] "ABC"]
                  (lib.convert/->mbql5 [tag [:field 12 nil] "ABC" {:case-sensitive false}])))))
      (testing "with multiple arguments (MBQL 5 style)"
        (testing "->mbql5"
          (is (=? [tag {:lib/uuid string?} [:field {} 12] "ABC" "HJK" "XYZ"]
                  (lib.convert/->mbql5 [tag {} [:field 12 nil] "ABC" "HJK" "XYZ"])))
          (is (=? [tag {:lib/uuid string?, :case-sensitive false}
                   [:field {} 12] "ABC" "HJK" "XYZ"]
                  (lib.convert/->mbql5 [tag {:case-sensitive false}
                                        [:field 12 nil] "ABC" "HJK" "XYZ"]))))))))

(deftest ^:parallel source-card-test
  (let [original {:database 1
                  :type     :query
                  :query    {:source-table "card__100"}}]
    (is (=? {:lib/type :mbql/query
             :database 1
             :stages   [{:lib/type    :mbql.stage/mbql
                         :source-card 100}]}
            (lib.convert/->mbql5 original)))))

(deftest ^:parallel ->mbql5-miscellaneous-clauses-test
  ;; Miscellaneous clauses that have caused test failures in the past, captured here for quick feedback.
  (are [legacy expected] (=? expected (lib.convert/->mbql5 legacy))
    [:value nil {:base_type :type/Number}]
    [:value {:base-type :type/Number, :effective-type :type/Number} nil]

    [:value "TX" nil]
    [:value {:effective-type :type/Text} "TX"]

    [:expression "expr" {:display-name "Iambic Diameter"}]
    [:expression {:display-name "Iambic Diameter"} "expr"]

    ;; (#29950)
    [:starts-with [:field 133751 nil] "CHE" {:case-sensitive true}]
    [:starts-with {:case-sensitive true} [:field {} 133751] "CHE"]

    ;; (#41958)
    [:starts-with {} [:field 133751 nil] "ABC" "HJK" "XYZ"]
    [:starts-with {} [:field {} 133751] "ABC" "HJK" "XYZ"]

    [:ends-with {} [:field 133751 nil] "ABC" "HJK" "XYZ"]
    [:ends-with {} [:field {} 133751] "ABC" "HJK" "XYZ"]

    [:contains {} [:field 133751 nil] "ABC" "HJK" "XYZ"]
    [:contains {} [:field {} 133751] "ABC" "HJK" "XYZ"]

    [:does-not-contain {} [:field 133751 nil] "ABC" "HJK" "XYZ"]
    [:does-not-contain {} [:field {} 133751] "ABC" "HJK" "XYZ"]

    [:starts-with {:case-sensitive false} [:field 133751 nil] "ABC" "HJK" "XYZ"]
    [:starts-with {:case-sensitive false} [:field {} 133751] "ABC" "HJK" "XYZ"]

    [:ends-with {:case-sensitive false} [:field 133751 nil] "ABC" "HJK" "XYZ"]
    [:ends-with {:case-sensitive false} [:field {} 133751] "ABC" "HJK" "XYZ"]

    [:contains {:case-sensitive false} [:field 133751 nil] "ABC" "HJK" "XYZ"]
    [:contains {:case-sensitive false} [:field {} 133751] "ABC" "HJK" "XYZ"]

    [:does-not-contain {:case-sensitive false} [:field 133751 nil] "ABC" "HJK" "XYZ"]
    [:does-not-contain {:case-sensitive false} [:field {} 133751] "ABC" "HJK" "XYZ"]

    ;; (#29938)
    {"First int"  [:case [[[:= [:field 133751 nil] 1] 1]]    {:default 0}]
     "First bool" [:case [[[:= [:field 133751 nil] 1] true]] {:default false}]}
    {"First int"  [:case {} [[[:= {} [:field {} 133751] 1] 1]]    0]
     "First bool" [:case {} [[[:= {} [:field {} 133751] 1] true]] false]}

    [:case [[[:< [:field 1 nil] 10] [:value nil {:base_type :type/Number}]] [[:> [:field 2 nil] 2] 10]]]
    [:case {} [[[:< {} [:field {} 1] 10] [:value {:base-type :type/Number, :effective-type :type/Number} nil]]
               [[:> {} [:field {} 2] 2] 10]]]))

(deftest ^:parallel ->mbql5-miscellaneous-queries-test
  ;; Miscellaneous queries that have caused test failures in the past, captured here for quick feedback.
  (are [legacy expected] (=? expected (lib.convert/->mbql5 legacy))
    {:database 67
     :query {:filter [:= [:field
                          809
                          {:metabase.query-processor.util.add-alias-info/source-alias "RATING"
                           :metabase.query-processor.util.add-alias-info/source-table 224}] 1]
             :source-table 224}
     :type :query}
    {:lib/type :mbql/query
     :database 67
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 224
                 :filters      [[:=
                                 {}
                                 [:field
                                  {:metabase.query-processor.util.add-alias-info/source-alias "RATING"
                                   :metabase.query-processor.util.add-alias-info/source-table 224}
                                  809]
                                 1]]}]}

    {:database 67
     :query {:filter [:and
                      [:= [:field
                           809
                           {:metabase.query-processor.util.add-alias-info/source-alias "RATING"
                            :metabase.query-processor.util.add-alias-info/source-table 224}] 1]
                      [:= [:field
                           809
                           {:metabase.query-processor.util.add-alias-info/source-alias "RATING"
                            :metabase.query-processor.util.add-alias-info/source-table 224}] 1]]
             :source-table 224}
     :type :query}
    {:lib/type :mbql/query
     :database 67
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 224
                 :filters      [[:=
                                 {}
                                 [:field
                                  {:metabase.query-processor.util.add-alias-info/source-alias "RATING"
                                   :metabase.query-processor.util.add-alias-info/source-table 224}
                                  809]
                                 1]
                                [:=
                                 {}
                                 [:field
                                  {:metabase.query-processor.util.add-alias-info/source-alias "RATING"
                                   :metabase.query-processor.util.add-alias-info/source-table 224}
                                  809]
                                 1]]}]}

    {:database 23001
     :type     :query
     :query    {:source-table 224
                :fields [[:field 23101 {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]
                :joins  [{:alias        "CATEGORIES__via__CATEGORY_ID"
                          :source-table 23040
                          :condition    [:=
                                         [:field 23402 nil]
                                         [:field 23100 {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]
                          :strategy     :left-join
                          :fk-field-id  23402}]}}
    {:lib/type :mbql/query
     :database 23001
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 224
                 :fields       [[:field {:join-alias "CATEGORIES__via__CATEGORY_ID"} 23101]]
                 :joins        [{:lib/type    :mbql/join
                                 :alias       "CATEGORIES__via__CATEGORY_ID"
                                 :stages      [{:lib/type :mbql.stage/mbql, :source-table 23040}]
                                 :conditions  [[:=
                                                {}
                                                [:field {} 23402]
                                                [:field {:join-alias "CATEGORIES__via__CATEGORY_ID"} 23100]]]
                                 :strategy    :left-join
                                 :fk-field-id 23402}]}]}

    {:database 1
     :type     :query
     :query    {:source-table 224
                :order-by [[:asc [:field 1 nil]]]}}
    {:lib/type :mbql/query
     :database 1
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 224
                 :order-by     [[:asc {} [:field {} 1]]]}]}

    {:database 5
     :type     :query
     :query    {:joins        [{:source-table 3
                                :alias        "Cat"
                                :condition    [:= [:field 2 nil] [:field 2 nil]]
                                :fields       [[:field 1 {:join-alias "Cat"}]]}]
                :limit        1
                :source-table 4}}
    {:lib/type :mbql/query
     :database 5
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 4
                 :limit        1
                 :joins        [{:lib/type   :mbql/join
                                 :alias      "Cat"
                                 :stages     [{:lib/type :mbql.stage/mbql, :source-table 3}]
                                 :conditions [[:= {} [:field {} 2] [:field {} 2]]]
                                 :fields     [[:field {:join-alias "Cat"} 1]]}]}]}))

(deftest ^:parallel ->mbql5-miscellaneous-native-queries-test
  (are [legacy expected] (=? expected (lib.convert/->mbql5 legacy))
    {:database 310
     :query {:middleware {:disable-remaps? true}
             :source-card-id 1301
             :source-query {:native "SELECT id, name, category_id, latitude, longitude, price FROM venues ORDER BY id ASC LIMIT 2"}}
     :type :query}
    {:lib/type :mbql/query
     :database 310
     :stages   [{:lib/type :mbql.stage/native
                 :native   "SELECT id, name, category_id, latitude, longitude, price FROM venues ORDER BY id ASC LIMIT 2"}
                {:lib/type       :mbql.stage/mbql
                 :middleware     {:disable-remaps? true}
                 :source-card-id 1301}]}

    {:type :native
     :native
     {:query
      "SELECT \"PUBLIC\".\"VENUES\".\"ID\" AS \"ID\", \"PUBLIC\".\"VENUES\".\"NAME\" AS \"NAME\", \"PUBLIC\".\"VENUES\".\"CATEGORY_ID\" AS \"CATEGORY_ID\", \"PUBLIC\".\"VENUES\".\"LATITUDE\" AS \"LATITUDE\", \"PUBLIC\".\"VENUES\".\"LONGITUDE\" AS \"LONGITUDE\", \"PUBLIC\".\"VENUES\".\"PRICE\" AS \"PRICE\" FROM \"PUBLIC\".\"VENUES\" LIMIT 1048575"
      :params nil}
     :database 2360}
    {:lib/type :mbql/query
     :database 2360
     :stages   [{:lib/type :mbql.stage/native
                 :native
                 "SELECT \"PUBLIC\".\"VENUES\".\"ID\" AS \"ID\", \"PUBLIC\".\"VENUES\".\"NAME\" AS \"NAME\", \"PUBLIC\".\"VENUES\".\"CATEGORY_ID\" AS \"CATEGORY_ID\", \"PUBLIC\".\"VENUES\".\"LATITUDE\" AS \"LATITUDE\", \"PUBLIC\".\"VENUES\".\"LONGITUDE\" AS \"LONGITUDE\", \"PUBLIC\".\"VENUES\".\"PRICE\" AS \"PRICE\" FROM \"PUBLIC\".\"VENUES\" LIMIT 1048575"
                 :params   nil}]}

    {:database 1
     :native {:query "select 111 as my_number, 'foo' as my_string"}
     :parameters [{:target [:dimension [:field 16 {:source-field 5}]]
                   :type :category
                   :value [:param-value]}]
     :type :native}
    {:lib/type   :mbql/query
     :database   1
     :stages     [{:lib/type :mbql.stage/native
                   :native   "select 111 as my_number, 'foo' as my_string"}]
     :parameters [{:target [:dimension [:field 16 {:source-field 5}]]
                   :type   :category
                   :value  [:param-value]}]}

    {:type :native
     :native
     {:query "SELECT count(*) AS count FROM PUBLIC.PEOPLE WHERE true [[AND {{NAME}}]]"
      :template-tags
      {"NAME"
       {:name "NAME"
        :display-name "Name"
        :type :dimension
        :field-id  866
        :widget-type :string/=
        :default nil}}}
     :database 76}
    {:lib/type :mbql/query
     :database 76
     :stages   [{:lib/type      :mbql.stage/native
                 :native        "SELECT count(*) AS count FROM PUBLIC.PEOPLE WHERE true [[AND {{NAME}}]]"
                 :template-tags [{:name         "NAME"
                                  :display-name "Name"
                                  :type         :dimension
                                  :field-id     866
                                  :widget-type  :string/=
                                  :default      nil}]}]}))

(deftest ^:parallel ->mbql5-miscellaneous-queries-test-2
  (are [legacy expected] (=? expected (lib.convert/->mbql5 legacy))
    {:database 1
     :type     :query
     :query    {:source-table 224
                :expressions {"a" [:value 1 {:base_type :type/Integer}]}}}
    {:lib/type :mbql/query
     :database 1
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 224
                 :expressions  [[:value
                                 {:base-type :type/Integer, :effective-type :type/Integer, :lib/expression-name "a"}
                                 1]]}]}

    ;; card__<id> source table syntax.
    {:database 1
     :type     :query
     :query    {:source-table "card__1"}}
    {:lib/type :mbql/query
     :database 1
     :stages   [{:lib/type    :mbql.stage/mbql
                 :source-card 1}]}

    ;; #32055
    {:type :query
     :database 5
     :query {:source-table 5822
             :expressions {"Additional Information Capture" [:coalesce
                                                             [:field 519195 nil]
                                                             [:field 519196 nil]
                                                             [:field 519194 nil]
                                                             [:field 519193 nil]
                                                             "None"]
                           "Additional Info Present" [:case
                                                      [[[:= [:expression "Additional Information Capture"] "None"]
                                                        "No"]]
                                                      {:default "Yes"}]}
             :filter [:= [:field 518086 nil] "active"]
             :aggregation [[:aggregation-options
                            [:share [:= [:expression "Additional Info Present"] "Yes"]]
                            {:name "Additional Information", :display-name "Additional Information"}]]}}
    {:lib/type :mbql/query
     :database 5
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 5822
                 :expressions  [[:coalesce
                                 {:lib/expression-name "Additional Information Capture"}
                                 [:field {} 519195]
                                 [:field {} 519196]
                                 [:field {} 519194]
                                 [:field {} 519193]
                                 "None"]
                                [:case
                                 {:lib/expression-name "Additional Info Present"}
                                 [[[:= {} [:expression {} "Additional Information Capture"] "None"]
                                   "No"]]
                                 "Yes"]]
                 :filters      [[:= {} [:field {} 518086] "active"]]
                 :aggregation  [[:share
                                 {:name "Additional Information", :display-name "Additional Information"}
                                 [:= {} [:expression {} "Additional Info Present"] "Yes"]]]}]}))

(deftest ^:parallel ->mbql5-literal-expression-test
  ;; Some cases of literal expressions are already covered in [[->mbql5-miscellaneous-clauses-test]], above.
  (are [legacy expected] (=? expected (lib.convert/->mbql5 legacy))
    [:value false {:base_type :type/Boolean}]
    [:value {:base-type :type/Boolean, :effective-type :type/Boolean} false]

    [:value true nil]
    [:value {:effective-type :type/Boolean} true]

    [:value false nil]
    [:value {:effective-type :type/Boolean} false]

    [:value "123" {:base_type :type/Text}]
    [:value {:base-type :type/Text, :effective-type :type/Text} "123"]

    [:value "" nil]
    [:value {:effective-type :type/Text} ""]

    [:value "foo" nil]
    [:value {:effective-type :type/Text} "foo"]

    [:value 12345 {:base_type :type/Integer}]
    [:value {:base-type :type/Integer, :effective-type :type/Integer} 12345]

    [:value -1 nil]
    [:value {:effective-type :type/Integer} -1]

    [:value 0 nil]
    [:value {:effective-type :type/Integer} 0]

    [:value 1 nil]
    [:value {:effective-type :type/Integer} 1]

    [:value 1e10 {:base_type :type/Float}]
    [:value {:base-type :type/Float, :effective-type :type/Float} 1e10]

    [:value 1.23 nil]
    [:value {:effective-type :type/Float} 1.23]

    {:database 123
     :query {:middleware {:disable-remaps? true}
             :source-card-id 1301
             :source-query {:source-table 224
                            :expressions {"a" [:value 1 nil]
                                          "b" [:value false nil]}}
             :expressions {"c" [:value "cee" nil]
                           "d" [:value 1.23 nil]}}
     :type :query}
    {:lib/type :mbql/query
     :database 123
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 224
                 :expressions  [[:value {:effective-type :type/Integer, :lib/expression-name "a"} 1]
                                [:value {:effective-type :type/Boolean, :lib/expression-name "b"} false]]}
                {:lib/type       :mbql.stage/mbql
                 :middleware     {:disable-remaps? true}
                 :source-card-id 1301
                 :expressions    [[:value {:effective-type :type/Text, :lib/expression-name "c"} "cee"]
                                  [:value {:effective-type :type/Float, :lib/expression-name "d"} 1.23]]}]}

    {:database 1
     :type     :query
     :query    {:source-table 224
                :expressions {"a" [:value 1 nil]
                              "b" [:value 0 nil]
                              "c" [:value true nil]
                              "d" [:value false nil]
                              "e" [:value 2.71828 nil]
                              "f" [:value "foo" nil]
                              "g" [:value "" nil]}}}
    {:lib/type :mbql/query
     :database 1
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 224
                 :expressions  [[:value {:effective-type :type/Integer, :lib/expression-name "a"} 1]
                                [:value {:effective-type :type/Integer, :lib/expression-name "b"} 0]
                                [:value {:effective-type :type/Boolean, :lib/expression-name "c"} true]
                                [:value {:effective-type :type/Boolean, :lib/expression-name "d"} false]
                                [:value {:effective-type :type/Float, :lib/expression-name "e"} 2.71828]
                                [:value {:effective-type :type/Text, :lib/expression-name "f"} "foo"]
                                [:value {:effective-type :type/Text, :lib/expression-name "g"} ""]]}]}

    {:type :query
     :database 5
     :query {:source-table 5822
             :expressions {"literal expression" [:value false nil]
                           "coalesce"           [:coalesce
                                                 [:expression "literal expression"]
                                                 [:field 519196 nil]
                                                 "None"]
                           "case expression 1"  [:case
                                                 [[[:= [:expression "literal expression"] false]
                                                   "No"]]
                                                 {:default "Yes"}]
                           "case expression 2"  [:case
                                                 [[[:expression "literal expression"]
                                                   "No"]]
                                                 {:default "Yes"}]}
             :filter [:= [:field 518086 nil] [:expression "literal expression"]]
             :aggregation [[:aggregation-options
                            [:share [:= [:expression "literal expression"] true]]
                            {:name "Additional Information", :display-name "Additional Information"}]]}}
    {:lib/type :mbql/query
     :database 5
     :stages   [{:lib/type     :mbql.stage/mbql
                 :source-table 5822
                 :expressions  [[:value {:effective-type :type/Boolean, :lib/expression-name "literal expression"} false]
                                [:coalesce
                                 {:lib/expression-name "coalesce"}
                                 [:expression {} "literal expression"]
                                 [:field {} 519196]
                                 "None"]
                                [:case
                                 {:lib/expression-name "case expression 1"}
                                 [[[:= {} [:expression {} "literal expression"] false]
                                   "No"]]
                                 "Yes"]
                                [:case
                                 {:lib/expression-name "case expression 2"}
                                 [[[:expression {} "literal expression"]
                                   "No"]]
                                 "Yes"]]
                 :filters      [[:= {} [:field {} 518086] [:expression {} "literal expression"]]]
                 :aggregation  [[:share
                                 {:name "Additional Information", :display-name "Additional Information"}
                                 [:= {} [:expression {} "literal expression"] true]]]}]}))

(deftest ^:parallel ->mbql5-literal-expression-test-2
  (are [literal effective-type] (=? {:lib/type :mbql/query
                                     :database 1
                                     :stages   [{:lib/type     :mbql.stage/mbql
                                                 :source-table 224
                                                 :expressions  [[:value
                                                                 {:effective-type effective-type, :lib/expression-name "a"}
                                                                 literal]]}]}
                                    (lib.convert/->mbql5 {:database 1
                                                          :type     :query
                                                          :query    {:source-table 224
                                                                     :expressions {"a" [:value literal nil]}}}))
    true                   :type/Boolean
    false                  :type/Boolean
    0                      :type/Integer
    10                     :type/Integer
    -10                    :type/Integer
    10.15                  :type/Float
    "abc"                  :type/Text
    "2020-10-20"           :type/Text
    "2020-10-20T10:20:00"  :type/Text
    "2020-10-20T10:20:00Z" :type/Text
    "10:20:00"             :type/Text))

(deftest ^:parallel ->mbql5-raw-int-literals-test
  (testing "raw integer literals in comparisons and aggregation arguments stay literals in MBQL 5"
    (let [legacy {:database (meta/id)
                  :type     :query
                  :query    {:source-table (meta/id :venues)
                             :joins        [{:source-table (meta/id :categories)
                                             :alias        "Categories"
                                             :condition    [:= 1 1]}]
                             :filter       [:and [:= 1 1] [:< 4 5] [:between 5 1 10]]
                             :aggregation  [[:count-where [:= 2 2]]
                                            [:sum 3]]}}]
      (is (=? {:filters     [[:= {} 1 1] [:< {} 4 5] [:between {} 5 1 10]]
               :aggregation [[:count-where {} [:= {} 2 2]]
                             [:sum {} 3]]
               :joins       [{:conditions [[:= {} 1 1]]}]}
              (-> legacy lib.convert/->mbql5 :stages first))))))

(deftest ^:parallel ->mbql5-filter-expression-test
  (are [expressions filter-expression expected-stage]
       (=? {:lib/type :mbql/query
            :database 1
            :stages   [(merge {:lib/type :mbql.stage/mbql, :source-table 224}
                              expected-stage)]}
           (lib.convert/->mbql5 {:database 1
                                 :type     :query
                                 :query    (merge {:source-table 224
                                                   :filter       filter-expression}
                                                  (when (seq expressions)
                                                    {:expressions expressions}))}))
    {} [:value true nil]
    {:filters [[:value {:effective-type :type/Boolean} true]]}

    {} [:value false nil]
    {:filters [[:value {:effective-type :type/Boolean} false]]}

    {} [:value true {:base_type :type/Boolean}]
    {:filters [[:value {:base-type :type/Boolean, :effective-type :type/Boolean} true]]}

    {} [:value false {:base_type :type/Boolean}]
    {:filters [[:value {:base-type :type/Boolean, :effective-type :type/Boolean} false]]}

    {} [:field 1 {:base-type :type/Boolean}]
    {:filters [[:field {:base-type :type/Boolean} 1]]}

    {"true"  [:value true nil]}
    [:expression "true"]
    {:expressions [[:value {:effective-type :type/Boolean, :lib/expression-name "true"} true]]
     :filters     [[:expression {} "true"]]}

    {"false" [:value false nil]}
    [:expression "false"]
    {:expressions [[:value {:effective-type :type/Boolean, :lib/expression-name "false"} false]]
     :filters     [[:expression {} "false"]]}

    {"eq"  [:= "a" "b"]}
    [:expression "eq"]
    {:expressions [[:= {:lib/expression-name "eq"} "a" "b"]]
     :filters     [[:expression {} "eq"]]}

    {"and"  [:and [:field 1 nil] [:field 2 nil]]}
    [:expression "and"]
    {:expressions [[:and {:lib/expression-name "and"} [:field {} 1] [:field {} 2]]]
     :filters     [[:expression {} "and"]]}))

(deftest ^:parallel ->mbql5-segments-test
  (is (=? {:lib/type :mbql/query
           :database 282
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 661
                       :filters      [[:segment {} 42]
                                      [:= {} [:field {} 1972] "Run Query"]
                                      [:time-interval {} [:field {} 1974] -30 :day]
                                      [:!= {} [:field {} 1973] "(not set)" "url"]]
                       :breakout     [[:field {} 1973]]}]}
          (lib.convert/->mbql5
           {:database 282
            :type :query
            :query {:source-table 661
                    :filter [:and
                             [:segment 42]
                             [:= [:field 1972 nil] "Run Query"]
                             [:time-interval [:field 1974 nil] -30 :day]
                             [:!= [:field 1973 nil] "(not set)" "url"]]
                    :breakout [[:field 1973 nil]]}}))))

(deftest ^:parallel ->mbql5-aggregation-options-test
  (testing ":aggregation-options on a non-aggregate expression with an inner aggregate"
    (is (=? {:lib/type :mbql/query
             :database 194
             :stages   [{:lib/type     :mbql.stage/mbql
                         :source-table 517
                         :aggregation  [[:- {:name "Sum-41"} [:sum {} [:field {} 1677]] 41]]
                         :breakout     [[:field {} 1677]]}]}
            (lib.convert/->mbql5
             {:database 194
              :query {:aggregation [[:aggregation-options
                                     [:- [:sum [:field 1677 nil]] 41]
                                     {:name "Sum-41"}]]
                      :breakout [[:field 1677 nil]]
                      :source-table 517}
              :type :query}))))
  (testing ":aggregation-options nested, not at the top level under :aggregation"
    (is (=? {:lib/type :mbql/query
             :database 194
             :stages   [{:lib/type     :mbql.stage/mbql
                         :source-table 517
                         :aggregation  [[:- {} [:sum {:name "Sum-41"} [:field {} 1677]] 41]]
                         :breakout     [[:field {} 1677]]}]}
            (lib.convert/->mbql5
             {:database 194
              :query {:aggregation [[:- [:aggregation-options
                                         [:sum [:field 1677 nil]]
                                         {:name "Sum-41"}] 41]]
                      :breakout [[:field 1677 nil]]
                      :source-table 517}
              :type :query}))))
  (is (=? {:lib/type :mbql/query
           :database 67
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 224
                       :aggregation  [[:avg
                                       {:name "avg"
                                        :metabase.query-processor.util.add-alias-info/desired-alias "avg"
                                        :metabase.query-processor.util.add-alias-info/source-table 224
                                        :metabase.query-processor.util.add-alias-info/source-alias "avg"}
                                       [:field
                                        {:metabase.query-processor.util.add-alias-info/source-alias "RATING"
                                         :metabase.query-processor.util.add-alias-info/source-table 224}
                                        809]]]}]}
          (lib.convert/->mbql5
           {:database 67
            :query {:aggregation [[:aggregation-options
                                   [:avg
                                    [:field
                                     809
                                     {:metabase.query-processor.util.add-alias-info/source-alias "RATING"
                                      :metabase.query-processor.util.add-alias-info/source-table 224}]]
                                   {:name "avg"
                                    :metabase.query-processor.util.add-alias-info/desired-alias "avg"
                                    :metabase.query-processor.util.add-alias-info/source-table 224
                                    :metabase.query-processor.util.add-alias-info/source-alias "avg"}]]
                    :source-table 224}
            :type :query}))))

(deftest ^:parallel ->mbql5-aggregation-references-test
  (let [converted (lib.convert/->mbql5
                   {:database 1
                    :type     :query
                    :query    {:source-table 2
                               :aggregation  [[:count]]
                               :breakout     [[:field 14 {:temporal-unit :month}]]
                               :order-by     [[:asc [:aggregation 0]]]}})
        [ag]      (get-in converted [:stages 0 :aggregation])]
    (is (=? {:lib/type :mbql/query
             :database 1
             :stages   [{:lib/type     :mbql.stage/mbql
                         :source-table 2
                         :aggregation  [[:count {:lib/uuid string?}]]
                         :breakout     [[:field {:temporal-unit :month} 14]]
                         ;; the ref points at the aggregation by its UUID
                         :order-by     [[:asc {} [:aggregation {} (lib.options/uuid ag)]]]}]}
            converted))))

(deftest ^:parallel ->mbql5-aggregation-with-case-test
  (is (=? {:lib/type :mbql/query
           :database 2762
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 33674
                       :aggregation  [[:sum {} [:case {} [[[:< {} [:field {} 139657] 2] [:field {} 139657]]] 0]]]
                       :breakout     [[:field {} 139658]]
                       :limit        4}]}
          (lib.convert/->mbql5
           {:database 2762
            :type     :query
            :query    {:aggregation  [[:sum [:case [[[:< [:field 139657 nil] 2] [:field 139657 nil]]] {:default 0}]]]
                       :breakout     [[:field 139658 nil]]
                       :limit        4
                       :source-table 33674}}))))

(deftest ^:parallel ->mbql5-aggregation-with-if-test
  (is (=? {:lib/type :mbql/query
           :database 2762
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 33674
                       :aggregation  [[:sum {} [:if {} [[[:< {} [:field {} 139657] 2] [:field {} 139657]]] 0]]]
                       :breakout     [[:field {} 139658]]
                       :limit        4}]}
          (lib.convert/->mbql5
           {:database 2762
            :type     :query
            :query    {:aggregation  [[:sum [:if [[[:< [:field 139657 nil] 2] [:field 139657 nil]]] {:default 0}]]]
                       :breakout     [[:field 139658 nil]]
                       :limit        4
                       :source-table 33674}}))))

(deftest ^:parallel ->mbql5-in-test
  (is (=? {:lib/type :mbql/query
           :database 2762
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 33674
                       :expressions  [[:case {:lib/expression-name "a"} [[[:in {} [:field {} 1] 1 2] "A"]] "B"]]
                       :filters      [[:not-in {} [:field {} 2] 3 4]]
                       :aggregation  [[:sum-where
                                       {}
                                       [:field {} 3]
                                       [:in {} [:field {} 4] 5 6]]]
                       :limit        4}]}
          (lib.convert/->mbql5
           {:database 2762
            :type     :query
            :query    {:expressions  {"a" [:case [[[:in [:field 1 nil] 1 2], "A"]] {:default "B"}]}
                       :filter       [:not-in [:field 2 nil] 3 4]
                       :aggregation  [[:sum-where
                                       [:field 3 nil]
                                       [:in [:field 4 nil] 5 6]]]
                       :limit        4
                       :source-table 33674}}))))

(deftest ^:parallel ->mbql5-aggregation-with-metric-test
  (is (=? {:lib/type :mbql/query
           :database 1
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 1
                       :aggregation  [[:+ {} [:metric {} 82] 1]]}]}
          (lib.convert/->mbql5
           {:database 1
            :query    {:aggregation  [[:+ [:metric 82] 1]]
                       :source-table 1}
            :type     :query}))))

;; TODO (Tamas 2026-01-05): Remove this test once FE tests switch to using MBQL5
(deftest ^:parallel ->mbql5-aggregation-with-measure-test
  (is (=? {:lib/type :mbql/query
           :database 1
           :stages   [{:lib/type     :mbql.stage/mbql
                       :source-table 1
                       :aggregation  [[:+ {} [:measure {} 82] 1]]}]}
          (lib.convert/->mbql5
           {:database 1
            :query    {:aggregation  [[:+ [:measure 82] 1]]
                       :source-table 1}
            :type     :query}))))

(deftest ^:parallel ->mbql5-unclean-stage-test
  (binding [lib.convert/*clean-query* false]
    (is (=? {:lib/type :mbql/query
             :database 7
             :stages   [{:lib/type     :mbql.stage/mbql
                         :source-table 43
                         :joins        [{:lib/type   :mbql/join
                                         :alias      "__join"
                                         :strategy   :left-join
                                         :conditions [[:= {} [:field {} 388] 1]]
                                         :stages     [{:lib/type :mbql.stage/mbql, :source-table 44}]}]
                         :fields       [[:field {} 390]
                                        [:field {} 391]
                                        [:field {} 388]
                                        [:field {} 392]
                                        [:field {} 393]
                                        [:field {} 389]]}]}
            (lib.convert/->mbql5
             {:database 7
              :type :query
              :query {:joins [{:alias "__join"
                               :strategy :left-join
                               :condition [:= [:field 388 nil] 1]
                               :source-table 44}]
                      :source-table 43
                      :fields [[:field 390 nil]
                               [:field 391 nil]
                               [:field 388 nil]
                               [:field 392 nil]
                               [:field 393 nil]
                               [:field 389 nil]]}})))))

(def ^:private unclean-legacy-query-with-source-cards
  "A legacy query with the keys the QP adds while preprocessing a query whose stages and joins come from Cards."
  {:database 7
   :qp/source-card-id 1
   :info {:card-id 1}
   :type :query
   :query {:limit 2
           :fields [[:field 350 {:base-type :type/Text :join-alias "Card 2 - Category"}]
                    [:field "count" {:base-type :type/Integer}]
                    [:field 351 {:join-alias "Card 2 - Category"}]]
           :joins [{:fields [[:field 350 {:join-alias "Card 2 - Category"}]]
                    :source-metadata [{:semantic_type :type/Category
                                       :table_id 45
                                       :name "CATEGORY"
                                       :effective_type :type/Text
                                       :id 350
                                       :display_name "Category"
                                       :fingerprint {:global {:distinct-count 4
                                                              :nil% 0}
                                                     :type {:type/Text {:percent-json 0
                                                                        :percent-url 0
                                                                        :percent-email 0
                                                                        :percent-state 0
                                                                        :average-length 6.375}}}
                                       :base_type :type/Text}]
                    :alias "Card 2 - Category"
                    :strategy :left-join
                    :source-query/model? false
                    :qp/stage-had-source-card 2
                    :condition [:=
                                [:field "Products__CATEGORY" {:base-type :type/Text}]
                                [:field 350 {:base-type :type/Text, :join-alias "Card 2 - Category"}]]
                    :source-query {:source-table 45
                                   :breakout [[:field 350 {:base-type :type/Text}]]
                                   :qp/stage-is-from-source-card 2
                                   :order-by [[:asc [:field 350 {:base-type :type/Text}]]]}}]
           :source-query {:qp/stage-had-source-card 1
                          :source-query/model? false
                          :fields [[:field 350 {:base-type :type/Text, :join-alias "Products"}]
                                   [:field "count" {:base-type :type/Integer}]]
                          :source-query {:source-table 42
                                         :breakout [[:field 350 {:base-type :type/Text, :join-alias "Products"}]]
                                         :aggregation [[:count]]
                                         :qp/stage-is-from-source-card 1
                                         :order-by [[:asc [:field 350 {:base-type :type/Text, :join-alias "Products"}]]]
                                         :joins [{:alias "Products"
                                                  :strategy :left-join
                                                  :condition [:=
                                                              [:field 382 {:base-type :type/Integer}]
                                                              [:field 351 {:base-type :type/BigInteger
                                                                           :join-alias "Products"}]]
                                                  :source-table 45}
                                                 {:alias "People - User"
                                                  :strategy :left-join
                                                  :condition [:=
                                                              [:field 381 {:base-type :type/Integer}]
                                                              [:field 370 {:base-type :type/BigInteger
                                                                           :join-alias "People - User"}]]
                                                  :source-table 40}]}
                          :source-metadata [{:semantic_type :type/Category
                                             :table_id 45
                                             :name "CATEGORY"
                                             :effective_type :type/Text
                                             :id 350
                                             :display_name "Products → Category"
                                             :fingerprint {:global {:distinct-count 4, :nil% 0}
                                                           :type {:type/Text {:percent-json 0
                                                                              :percent-url 0
                                                                              :percent-email 0
                                                                              :percent-state 0
                                                                              :average-length 6.375}}}
                                             :base_type :type/Text}
                                            {:name "count"
                                             :display_name "Count"
                                             :base_type :type/Integer
                                             :semantic_type :type/Quantity}]}
           :source-metadata [{:semantic_type :type/Category
                              :table_id 45
                              :name "CATEGORY"
                              :effective_type :type/Text
                              :id 350
                              :display_name "Products → Category"
                              :fingerprint {:global {:distinct-count 4, :nil% 0}
                                            :type {:type/Text {:percent-json 0
                                                               :percent-url 0
                                                               :percent-email 0
                                                               :percent-state 0
                                                               :average-length 6.375}}}
                              :base_type :type/Text}
                             {:name "count"
                              :display_name "Count"
                              :base_type :type/Integer
                              :semantic_type :type/Quantity}]}})

(deftest ^:parallel ->mbql5-unclean-stage-test-2
  (binding [lib.convert/*clean-query* false]
    (let [category-col {:lib/type       :metadata/column
                        :semantic-type  :type/Category
                        :table-id       45
                        :name           "CATEGORY"
                        :effective-type :type/Text
                        :id             350
                        :display-name   "Products → Category"
                        :fingerprint    {:global {:distinct-count 4, :nil% 0}}
                        :base-type      :type/Text}
          count-col    {:lib/type      :metadata/column
                        :name          "count"
                        :display-name  "Count"
                        :base-type     :type/Integer
                        :semantic-type :type/Quantity}]
      (is (=? {:lib/type          :mbql/query
               :database          7
               :qp/source-card-id 1
               :info              {:card-id 1}
               :stages
               [{:lib/type                     :mbql.stage/mbql
                 :source-table                 42
                 :qp/stage-is-from-source-card 1
                 :joins                        [{:lib/type   :mbql/join
                                                 :alias      "Products"
                                                 :strategy   :left-join
                                                 :conditions [[:=
                                                               {}
                                                               [:field {:base-type :type/Integer} 382]
                                                               [:field {:base-type :type/BigInteger, :join-alias "Products"} 351]]]
                                                 :stages     [{:lib/type :mbql.stage/mbql, :source-table 45}]}
                                                {:lib/type   :mbql/join
                                                 :alias      "People - User"
                                                 :strategy   :left-join
                                                 :conditions [[:=
                                                               {}
                                                               [:field {:base-type :type/Integer} 381]
                                                               [:field {:base-type :type/BigInteger, :join-alias "People - User"} 370]]]
                                                 :stages     [{:lib/type :mbql.stage/mbql, :source-table 40}]}]
                 :aggregation                  [[:count {}]]
                 :breakout                     [[:field {:base-type :type/Text, :join-alias "Products"} 350]]
                 :order-by                     [[:asc {} [:field {:base-type :type/Text, :join-alias "Products"} 350]]]
                 ;; the `:source-metadata` of the next stage
                 :lib/stage-metadata           {:lib/type :metadata/results
                                                :columns  [category-col count-col]}}
                {:lib/type                 :mbql.stage/mbql
                 :qp/stage-had-source-card 1
                 :source-query/model?      false
                 :fields                   [[:field {:base-type :type/Text, :join-alias "Products"} 350]
                                            [:field {:base-type :type/Integer} "count"]]
                 :lib/stage-metadata       {:lib/type :metadata/results
                                            :columns  [category-col count-col]}}
                {:lib/type :mbql.stage/mbql
                 :limit    2
                 :fields   [[:field {:base-type :type/Text, :join-alias "Card 2 - Category"} 350]
                            [:field {:base-type :type/Integer} "count"]
                            [:field {:join-alias "Card 2 - Category"} 351]]
                 :joins    [{:lib/type                 :mbql/join
                             :alias                    "Card 2 - Category"
                             :strategy                 :left-join
                             :source-query/model?      false
                             :qp/stage-had-source-card 2
                             :fields                   [[:field {:join-alias "Card 2 - Category"} 350]]
                             :conditions               [[:=
                                                         {}
                                                         [:field {:base-type :type/Text} "Products__CATEGORY"]
                                                         [:field {:base-type :type/Text, :join-alias "Card 2 - Category"} 350]]]
                             ;; a join's `:source-metadata` goes on its last stage
                             :source-metadata          (symbol "nil #_\"key is not present.\"")
                             :stages                   [{:lib/type                     :mbql.stage/mbql
                                                         :source-table                 45
                                                         :qp/stage-is-from-source-card 2
                                                         :breakout                     [[:field {:base-type :type/Text} 350]]
                                                         :order-by                     [[:asc {} [:field {:base-type :type/Text} 350]]]
                                                         :lib/stage-metadata           {:lib/type :metadata/results
                                                                                        :columns  [(assoc category-col :display-name "Category")]}}]}]}]}
              (lib.convert/->mbql5 unclean-legacy-query-with-source-cards))))))

(deftest ^:parallel ->mbql5-options-test
  (testing "Converting legacy MBQL clauses with options (#30280)"
    (is (=? [:does-not-contain {:case-sensitive false} [:field {} 23] "invite"]
            (lib.convert/->mbql5 [:does-not-contain [:field 23 nil] "invite" {:case-sensitive false}])))))

(deftest ^:parallel ->mbql5-case-expression-with-default-value-test
  (testing "Conversion of case expression with default value (#30280)"
    (let [aggregation-options-clause
          [:aggregation-options
           [:distinct [:case [[[:> [:field 11 nil] 0] [:field 14 nil]]]
                       {:default [:field 13 nil]}]]
           {:name "CE"
            :display-name "CE"}]
          expected-mbql5-aggregation-options-clause
          [:distinct {:name "CE"
                      :display-name "CE"
                      :lib/uuid string?}
           [:case
            {:lib/uuid string?}
            [[[:> {:lib/uuid string?}
               [:field {:lib/uuid string?} 11] 0]
              [:field {:lib/uuid string?} 14]]]
            [:field {:lib/uuid string?} 13]]]]
      (is (=? expected-mbql5-aggregation-options-clause
              (lib.convert/->mbql5 aggregation-options-clause)))
      (testing "inside a query"
        (is (=? {:lib/type   :mbql/query
                 :database   1
                 :stages     [{:lib/type     :mbql.stage/mbql
                               :source-table 2
                               :aggregation  [expected-mbql5-aggregation-options-clause]
                               :breakout     [[:field {:temporal-unit :month} 15]]}
                              {:lib/type    :mbql.stage/mbql
                               :expressions [[:+ {:lib/expression-name "CC"} 1 1]]
                               :limit       10}]
                 ;; empty :parameters are dropped
                 :parameters (symbol "nil #_\"key is not present.\"")}
                (lib.convert/->mbql5
                 {:database 1
                  :type :query
                  :query {:expressions       {"CC" [:+ 1 1]}
                          :limit 10
                          :source-query {:source-table 2
                                         :aggregation [aggregation-options-clause]
                                         :breakout [[:field 15 {:temporal-unit :month}]]}}
                  :parameters []})))))))

(deftest ^:parallel ->mbql5-preserve-metadata-test
  (testing "Converting to MBQL 5 should not affect embedded metadata"
    (let [query {:database 2445
                 :type     :query
                 :query    {:limit        5
                            :source-query {:source-table 1}
                            :source-metadata
                            [{:semantic_type   :type/PK
                              :table_id        32598
                              :name            "id"
                              :effective_type  :type/Integer
                              :id              134528
                              :visibility_type :normal
                              :display_name    "ID"
                              :base_type       :type/Integer}]}

                 :metabase-enterprise.sandbox.query-processor.middleware.sandboxing/original-metadata
                 [{:base_type                    :type/Text
                   :semantic_type                :type/Category
                   :table_id                     32600
                   :name                         "category"
                   :source                       :breakout
                   :effective_type               :type/Text
                   :id                           134551
                   :lib/join-alias               "products__via__product_id"
                   :visibility_type              :normal
                   :display_name                 "Product → Category"
                   :field_ref                    [:field 134551 {:source-field 134534}]
                   :fk_field_id                  134534
                   :fingerprint                  {:global {:distinct-count 4, :nil% 0.0}
                                                  :type   {:type/Text {:percent-json   0.0
                                                                       :percent-url    0.0
                                                                       :percent-email  0.0
                                                                       :percent-state  0.0
                                                                       :average-length 6.375}}}}]}
          original-metadata-key :metabase-enterprise.sandbox.query-processor.middleware.sandboxing/original-metadata
          converted             (lib.convert/->mbql5 query)]
      (testing ":source-metadata becomes the :lib/stage-metadata of the stage it describes"
        (is (=? {:lib/type :mbql/query
                 :database 2445
                 :stages   [{:lib/type           :mbql.stage/mbql
                             :source-table       1
                             :lib/stage-metadata {:lib/type :metadata/results
                                                  :columns  [{:lib/type        :metadata/column
                                                              :semantic-type   :type/PK
                                                              :table-id        32598
                                                              :name            "id"
                                                              :effective-type  :type/Integer
                                                              :id              134528
                                                              :visibility-type :normal
                                                              :display-name    "ID"
                                                              :base-type       :type/Integer}]}}
                            {:lib/type        :mbql.stage/mbql
                             :limit           5
                             :source-metadata (symbol "nil #_\"key is not present.\"")}]}
                converted)))
      (testing "metadata under a key that is not part of the query is left exactly as it is"
        (is (= (get query original-metadata-key)
               (get converted original-metadata-key)))))))

(deftest ^:parallel value-test
  (testing "For some crazy person reason legacy `:value` has `snake_case` options."
    (let [original [:value
                    3
                    {:base_type     :type/Integer
                     :semantic_type :type/Quantity
                     :database_type "INTEGER"
                     :name          "QUANTITY"
                     :unit          :quarter}]
          mbql5    (lib.convert/->mbql5 original)]
      (testing "Normalize keys when converting to mbql5. Add `:effective-type`."
        (is (=? [:value
                 {:lib/uuid       string?
                  :effective-type :type/Integer
                  :base-type      :type/Integer
                  :semantic-type  :type/Quantity
                  :database-type  "INTEGER"
                  :name           "QUANTITY"
                  :unit           :quarter}
                 3]
                mbql5)))))
  (testing "Type is filled in properly when missing"
    (is (=? [:value {:effective-type :type/Text} "TX"]
            (lib.convert/->mbql5 [:value "TX" nil])))))

(deftest ^:parallel clean-test
  ;; These nearly-empty queries should be handled correctly - iframe-based embedding yields queries like
  ;; `{:type :native}` and nothing more.
  (are [query expected] (=? expected (lib.convert/->mbql5 query))
    {:type :query, :database 1} {:lib/type :mbql/query, :database 1, :stages [{:lib/type :mbql.stage/mbql}]}
    {:type :query}              {:lib/type :mbql/query, :stages [{:lib/type :mbql.stage/mbql}]})
  (is (nil? (-> {:database 1
                 :type :query
                 :query {:source-table 224
                         :order-by [[:asc [:xfield 1 nil]]]}}
                lib.convert/->mbql5
                lib/order-bys)))
  (is (nil? (-> {:database 1
                 :type :query
                 :query {:source-table 224
                         :filter [:and [:= [:xfield 1 nil]]]}}
                lib.convert/->mbql5
                lib/filters)))
  (is (nil? (-> {:database 5
                 :type :query
                 :query {:joins [{:source-table 3
                                  ;; Invalid condition makes the join invalid
                                  :condition [:= [:field 2 nil] [:xfield 2 nil]]}]
                         :source-table 4}}
                lib.convert/->mbql5
                lib/joins)))
  (is (nil? (-> {:database 5
                 :type :query
                 :query {:joins [{:source-table 3
                                  :condition [:= [:field 2 nil] [:field 2 nil]]
                                  ;; Invalid field, the join is still valid
                                  :fields [[:xfield 2 nil]]}]
                         :source-table 4}}
                lib.convert/->mbql5
                (get-in [:stages 0 :joins 0 :fields]))))
  (testing "references to missing expressions are removed (#32625)"
    (let [query {:database 2762
                 :type     :query
                 :query    {:aggregation [[:sum [:case [[[:< [:field 139657 nil] 2] [:field 139657 nil]]] {:default 0}]]]
                            :expressions {"custom" [:+ 1 1]}
                            :breakout    [[:expression "expr1" nil] [:expression "expr2" nil]]
                            :order-by    [[:expression "expr2" nil]]
                            :limit       4
                            :source-table 33674}}
          converted (lib.convert/->mbql5 query)]
      (is (empty? (get-in converted [:stages 0 :breakout])))
      (is (empty? (get-in converted [:stages 0 :group-by]))))))

(deftest ^:parallel remove-namespaced-lib-keys-from-legacy-refs-test
  (testing "namespaced lib keys should be removed when converting to legacy (#33012)"
    (testing `lib.convert/disqualify
      (is (= {:join-alias    "O"
              :temporal-unit :year}
             (#'lib.convert/disqualify
              {:join-alias                                 "O"
               :temporal-unit                              :year
               :lib/original-effective-type :type/DateTimeWithLocalTZ}))))
    (testing `lib.convert/->legacy-MBQL-ref
      (let [field-ref (-> (meta/field-metadata :orders :created-at)
                          (lib/with-join-alias "O")
                          lib/ref
                          (lib/with-temporal-bucket :year))]
        (testing "sanity check: the MBQL 5 ref should have namespaced keys (:lib/original-effective-type)"
          (is (=? [:field
                   {:join-alias                  "O"
                    :temporal-unit               :year
                    :lib/original-effective-type :type/DateTimeWithLocalTZ}
                   (meta/id :orders :created-at)]
                  field-ref)))
        (is (=? [:field
                 (meta/id :orders :created-at)
                 {:base-type                   :type/DateTimeWithLocalTZ
                  :join-alias                  "O"
                  :temporal-unit               :year
                  :lib/original-effective-type (symbol "nil #_\"key is not present.\"")}]
                (lib.convert/->legacy-MBQL-ref field-ref)))))))

(deftest ^:parallel legacy-ref->mbql5-field-test
  (are [legacy-ref] (=? [:field {:lib/uuid string?} (meta/id :venues :name)]
                        (lib.convert/legacy-ref->mbql5 (lib.tu/venues-query) legacy-ref))
    [:field (meta/id :venues :name) nil]
    [:field (meta/id :venues :name) {}]
    ;; should work with refs that need normalization
    ["field" (meta/id :venues :name) nil]
    ["field" (meta/id :venues :name)]
    #?@(:cljs
        [#js ["field" (meta/id :venues :name) nil]
         #js ["field" (meta/id :venues :name) #js {}]]))
  #?(:cljs
     (is (=? [:field {:base-type :type/Integer, :lib/uuid string?} (meta/id :venues :name)]
             (lib.convert/legacy-ref->mbql5
              (lib.tu/venues-query)
              #js ["field" (meta/id :venues :name) #js {"base-type" "type/Integer"}])))))

(deftest ^:parallel legacy-ref->mbql5-expression-test
  (are [legacy-ref] (=? [:expression {:lib/uuid string?} "expr"]
                        (lib.convert/legacy-ref->mbql5 (lib.tu/query-with-expression) legacy-ref))
    [:expression "expr"]
    ["expression" "expr"]
    ["expression" "expr" nil]
    ["expression" "expr" {}]
    #?@(:cljs
        [#js ["expression" "expr"]
         #js ["expression" "expr" #js {}]])))

(deftest ^:parallel legacy-ref->mbql5-aggregation-test
  (let [query (-> (lib.tu/venues-query)
                  (lib/aggregate (lib/count)))
        [ag]  (lib/aggregations query)]
    (are [legacy-ref] (=? [:aggregation {:lib/uuid string?} (lib.options/uuid ag)]
                          (lib.convert/legacy-ref->mbql5 query legacy-ref))
      [:aggregation 0]
      ["aggregation" 0]
      ["aggregation" 0 nil]
      ["aggregation" 0 {}]
      #?@(:cljs
          [#js ["aggregation" 0]
           #js ["aggregation" 0 #js {}]]))))

(deftest ^:parallel convert-aggregation-reference-test
  (testing "An :aggregation ref with options keeps them when converting from legacy to MBQL 5"
    ;; the alias options are spelled out in full, the way `metabase.query-processor.util.add-alias-info` writes them:
    ;; ref options are a closed schema in both MBQL versions, so an undeclared key would be dropped in the conversion
    ;; and this test would be measuring the stripping rather than the conversion.
    (let [query {:database 2
                 :type     :query
                 :query    {:aggregation  [[:aggregation-options
                                            [:sum [:field 100 {:metabase.query-processor.util.add-alias-info/source-table 12
                                                               :metabase.query-processor.util.add-alias-info/source-alias "TOTAL"}]]
                                            {:name "sum"}]]
                            :order-by     [[:asc [:aggregation 0 {:metabase.query-processor.util.add-alias-info/desired-alias "sum"}]]
                                           [:asc
                                            [:field 99 {:metabase.query-processor.util.add-alias-info/source-table  12
                                                        :metabase.query-processor.util.add-alias-info/source-alias  "PRODUCT_ID"
                                                        :metabase.query-processor.util.add-alias-info/desired-alias "PRODUCT_ID"}]]]
                            :source-table 12}}
          converted (lib.convert/->mbql5 query)
          [ag]      (get-in converted [:stages 0 :aggregation])]
      (is (=? {:lib/type :mbql/query
               :database 2
               :stages   [{:lib/type     :mbql.stage/mbql
                           :source-table 12
                           :aggregation  [[:sum
                                           {:name "sum"}
                                           [:field
                                            {:metabase.query-processor.util.add-alias-info/source-table 12
                                             :metabase.query-processor.util.add-alias-info/source-alias "TOTAL"}
                                            100]]]
                           ;; the ref points at the aggregation by its UUID
                           :order-by     [[:asc
                                           {}
                                           [:aggregation
                                            {:metabase.query-processor.util.add-alias-info/desired-alias "sum"}
                                            (lib.options/uuid ag)]]
                                          [:asc
                                           {}
                                           [:field
                                            {:metabase.query-processor.util.add-alias-info/source-table  12
                                             :metabase.query-processor.util.add-alias-info/source-alias  "PRODUCT_ID"
                                             :metabase.query-processor.util.add-alias-info/desired-alias "PRODUCT_ID"}
                                            99]]]}]}
              converted)))))

(deftest ^:parallel parameters-dimension-clause-test
  (testing "Don't convert :template-tag clauses... YET"
    (let [mbql5 (lib.convert/->mbql5 {:database 1
                                      :type     :native
                                      :native   {:parameters [{:target [:dimension [:template-tag "x"]]}]}})]
      (is (=? {:stages [{:parameters [{:target [:dimension [:template-tag "x"]]}]}]}
              mbql5)))))

(deftest ^:parallel parameters-field-target-test
  (testing "Don't convert :field clauses inside :parameters... YET"
    (let [mbql5 (lib.convert/->mbql5 {:database 1
                                      :type     :native
                                      :native   {:parameters [{:target [:field 1 nil]}]}})]
      (is (=? {:stages [{:parameters [{:target [:field 1 nil]}]}]}
              mbql5)))))

(deftest ^:parallel time-interval-nil-options-test
  (testing "We should convert :time-interval clauses with nil options correctly"
    (are [x] (=? [:time-interval
                  {:lib/uuid string?}
                  [:field {:lib/uuid string?} 1]
                  -5
                  :year]
                 (lib/->mbql5 x))
      [:time-interval [:field 1 nil] -5 :year nil]
      [:time-interval [:field 1 nil] -5 :year {}])))

(deftest ^:parallel convert-with-broken-expression-types-test
  (testing "be flexible when converting from legacy, metadata type overrides are sometimes dropped (#41122)"
    (let [legacy {:database (meta/id)
                  :type     :query
                  :query    {:filter [:between [:+
                                                [:field 40 {:base-type :type/Integer}]
                                                [:interval 1 :year]]
                                      [:relative-datetime -2 :month]
                                      [:relative-datetime 0 :month]]}}]
      (is (=? {:stages [{:filters [[:between {} [:+ {}
                                                 [:field {:base-type :type/Integer} 40]
                                                 [:interval {} 1 :year]]
                                    [:relative-datetime {} -2 :month]
                                    [:relative-datetime {} 0 :month]]]}]}
              (lib.convert/->mbql5 legacy))))))

(deftest ^:parallel ->mbql5-joins-metadata-test
  (testing "when converting a join, preserve metadata correctly"
    (let [legacy {:database (meta/id)
                  :type     :query
                  :query    {:source-table (meta/id :categories)
                             :fields       [[:field (meta/id :categories :name) {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]
                             :joins        [{:alias           "CATEGORIES__via__CATEGORY_ID"
                                             :source-table    (meta/id :venues)
                                             :condition       [:=
                                                               [:field (meta/id :venues :category-id) nil]
                                                               [:field (meta/id :categories :id) {:join-alias "CATEGORIES__via__CATEGORY_ID"}]]
                                             :strategy        :left-join
                                             :fk-field-id     (meta/id :venues :category-id)
                                             :source-metadata [{:name "ID", :display_name "ID", :base_type :type/Integer}]}]}}]
      (testing "legacy => MBQL 5"
        (is (=? {:stages [{:joins [{:lib/type           :mbql/join
                                    :stages             [{:lib/stage-metadata {:lib/type :metadata/results
                                                                               :columns  [{:lib/type     :metadata/column
                                                                                           :name         "ID"
                                                                                           :display-name "ID"}]}}]
                                    :lib/stage-metadata (symbol "nil #_\"key is not present.\"")
                                    :source-metadata    (symbol "nil #_\"key is not present.\"")}]}]}
                (-> legacy lib.convert/->mbql5)))))))

(deftest ^:parallel ->mbql5-datetime-test
  (is (=? [:datetime {:mode :unix-seconds
                      :lib/uuid string?} 10]
          (lib.convert/->mbql5 [:datetime 10 {:mode :unix-seconds}])))
  (is (=? [:datetime {:mode :iso
                      :lib/uuid string?} ""]
          (lib.convert/->mbql5 [:datetime "" {:mode :iso}])))
  (is (=? [:datetime {:lib/uuid string?} ""]
          (lib.convert/->mbql5 [:datetime "" {}])))
  (is (=? [:datetime {:lib/uuid string?} ""]
          (lib.convert/->mbql5 [:datetime ""]))))

(deftest ^:parallel ->mbql5-relative-datetime-test
  (testing "Convert legacy relative-datetime with string unit to MBQL 5 with keyword unit"
    (is (=? [:relative-datetime {:lib/uuid string?} -1 :quarter]
            (lib.convert/->mbql5 [:relative-datetime -1 "quarter"])))
    (is (=? [:relative-datetime {:lib/uuid string?} -1 :month]
            (lib.convert/->mbql5 [:relative-datetime -1 "month"])))
    (is (=? [:relative-datetime {:lib/uuid string?} 0 :day]
            (lib.convert/->mbql5 [:relative-datetime 0 "day"]))))
  (testing "Convert legacy relative-datetime with keyword unit to MBQL 5"
    (is (=? [:relative-datetime {:lib/uuid string?} -1 :quarter]
            (lib.convert/->mbql5 [:relative-datetime -1 :quarter]))))
  (testing "Convert legacy relative-datetime without unit to MBQL 5"
    (is (=? [:relative-datetime {:lib/uuid string?} -1]
            (lib.convert/->mbql5 [:relative-datetime -1]))))
  (testing "Convert legacy relative-datetime with :current amount"
    (is (=? [:relative-datetime {:lib/uuid string?} :current :month]
            (lib.convert/->mbql5 [:relative-datetime :current "month"])))
    (is (=? [:relative-datetime {:lib/uuid string?} :current]
            (lib.convert/->mbql5 [:relative-datetime :current])))))

(deftest ^:parallel ->mbql5-aggregation-reference-test
  (testing "an aggregation that refers to another aggregation"
    (let [converted (lib.convert/->mbql5
                     {:database (meta/id)
                      :type     :query
                      :query    {:source-table (meta/id :orders)
                                 :aggregation  [[:sum [:field (meta/id :orders :total) {:base-type :type/Float}]]
                                                [:aggregation-options
                                                 [:* 2 [:aggregation 0 {:base-type :type/Float}]]
                                                 {:name "2*sum", :display-name "2*sum"}]]}})
          [sum]     (get-in converted [:stages 0 :aggregation])]
      (is (=? {:lib/type :mbql/query
               :database (meta/id)
               :stages   [{:lib/type     :mbql.stage/mbql
                           :source-table (meta/id :orders)
                           :aggregation  [[:sum {:lib/uuid string?} [:field {:base-type :type/Float} (meta/id :orders :total)]]
                                          ;; the ref points at the first aggregation by its UUID
                                          [:*
                                           {:name "2*sum", :display-name "2*sum"}
                                           2
                                           [:aggregation {:base-type :type/Float} (lib.options/uuid sum)]]]}]}
              converted)))))

(deftest ^:parallel do-not-do-nasty-stuff-to-parameters-test
  (let [query {:database 33001
               :type     :query
               :query    {:source-query {:source-table 33030
                                         :expressions  {"date-column"   [:field 33302 nil]
                                                        "number-column" [:field 33300 nil]}
                                         :parameters   [{:type   :date/range
                                                         :value  "2019-09-29~2023-09-29"
                                                         :target [:dimension [:expression "date-column"]]}
                                                        {:type   :category
                                                         :value  1
                                                         :target [:dimension [:expression "number-column"]]}]}}}]
    (is (=? {:lib/type :mbql/query
             :stages   [{:lib/type    :mbql.stage/mbql
                         :expressions [[:field
                                        {:lib/uuid            string?
                                         :lib/expression-name "date-column"}
                                        pos-int?]
                                       [:field
                                        {:lib/uuid            string?
                                         :lib/expression-name "number-column"}
                                        pos-int?]]
                         :parameters  [{:type :date/range, :value "2019-09-29~2023-09-29", :target [:dimension [:expression "date-column"]]}
                                       {:type :category, :value 1, :target [:dimension [:expression "number-column"]]}]}
                        {:lib/type :mbql.stage/mbql}]}
            (lib/->mbql5 query)))))

;;; TODO (Cam 8/8/25) -- mentioned in `->mbql5` for `:mbql/join` but we don't even actually ever attach `:parameters`
;;; to a join's top-level IRL, so this not something we ACTUALLY need to support.
(deftest ^:parallel join-parameters-test
  (let [query {:database 33001
               :type     :query
               :query    {:source-query {:source-table 33040}
                          :aggregation  [[:count]]
                          :joins        [{:source-table 33010
                                          :alias        "c"
                                          :condition    [:=
                                                         [:field 33402 nil]
                                                         [:field 33100 {:join-alias "c"}]]
                                          :parameters   [{:type   :category
                                                          :target [:field 33101 nil]
                                                          :value  "BBQ"}]}]}}]
    (is (=? {:stages   [{:source-table 33040}
                        {:joins [{:alias      "c"
                                  :parameters (symbol "nil #_\"key is not present.\"")
                                  :conditions [[:=
                                                {}
                                                [:field {} 33402]
                                                [:field {:join-alias "c"} 33100]]]
                                  :lib/type   :mbql/join
                                  :stages     [{:lib/type     :mbql.stage/mbql
                                                :source-table 33010
                                                :parameters   [{:type   :category
                                                                :target [:field 33101 nil]
                                                                :value  "BBQ"}]}]}]}]
             :database 33001}
            (lib/->mbql5 query)))))

(deftest ^:parallel join-parameters-test-2
  (testing "If join has top-level :parameters and its source query has :parameters, splice them together"
    (let [query {:database 33001
                 :type     :query
                 :query    {:aggregation  [[:count]]
                            :joins        [{:source-query {:source-table 33010
                                                           :parameters   [{:name "id", :type :category, :target [:field 33100 nil], :value 5}]}
                                            :alias        "c"
                                            :condition    [:= [:field 33402 nil] [:field 33100 {:join-alias "c"}]]
                                            :parameters   [{:type "category", :target [:field 33101 nil], :value "BBQ"}]}]
                            :source-table 33040}}]
      (is (=? {:stages [{:joins [{:alias      "c"
                                  :stages     [{:parameters [{:name "id", :type :category, :target [:field 33100 nil], :value 5}
                                                             {:type :category, :target [:field 33101 nil], :value "BBQ"}]}]
                                  :parameters (symbol "nil #_\"key is not present.\"")}]}]}
              (lib/->mbql5 query))))))

(deftest ^:parallel ->mbql5-metadata-test
  (testing "Do not convert lib keys to snake_case when converting metadata"
    (let [columns          (-> (lib/query meta/metadata-provider (meta/table-metadata :categories))
                               lib/append-stage
                               lib/returned-columns)
          test-cases       [{:mbql-5-path  [:stages 0 :lib/stage-metadata :columns]
                             :mbql-4-path  [:query :source-metadata]
                             :mbql-4-shape :legacy}
                            {:mbql-5-path  [:info :metadata/model-metadata]
                             :mbql-4-path  [:info :metadata/model-metadata]
                             :mbql-4-shape :lib}
                            {:mbql-5-path  [:info :pivot/result-metadata]
                             :mbql-4-path  [:info :pivot/result-metadata]
                             :mbql-4-shape :lib}]
          expected-columns [{:name                     "ID"
                             :base-type                :type/BigInteger
                             :lib/desired-column-alias "ID"}
                            {:name                     "NAME"
                             :base-type                :type/Text
                             :lib/desired-column-alias "NAME"
                             :fingerprint              {:global {}
                                                        :type   {:type/Text {}}}}]]
      (doseq [{:keys [mbql-5-path mbql-4-path mbql-4-shape]} test-cases]
        (testing (pr-str mbql-4-path)
          (let [query (-> {:database 1, :type :query, :query {:source-query {}}}
                          (assoc-in mbql-4-path (case mbql-4-shape
                                                  :lib    columns
                                                  :legacy (mapv lib/lib-metadata-column->legacy-metadata-column columns))))]
            (is (=? (assoc-in {:stages [{} {}]} mbql-5-path expected-columns)
                    (lib.convert/->mbql5 query)))))))))

(deftest ^:parallel ->mbql5-join-with-fields-in-last-stage-test
  (testing "converting a join whose :source-query has :fields should not introduce extra stages (QUE-1603)"
    (is (=? {:lib/type :mbql/query
             :stages   [{:lib/type     :mbql.stage/mbql
                         :source-table 1
                         :joins        [{:lib/type   :mbql/join
                                         :alias      "J"
                                         :stages     [{:lib/type     :mbql.stage/mbql
                                                       :source-table 2
                                                       :fields       [[:field {} 1]
                                                                      [:field {} 2]]}]
                                         :fields     [[:field {:join-alias "J"} 1]]
                                         :conditions [[:= {} "a" "b"]]}]}]}
            (lib.convert/->mbql5
             {:type  :query
              :query {:source-table 1
                      :joins        [{:alias        "J"
                                      :source-query {:source-table 2
                                                     :fields       [[:field 1 nil]
                                                                    [:field 2 nil]]}
                                      :fields       [[:field 1 {:join-alias "J"}]]
                                      :condition    [:= "a" "b"]}]}})))
    (testing "even if the join does not have :fields"
      (is (=? {:lib/type :mbql/query
               :stages   [{:lib/type     :mbql.stage/mbql
                           :source-table 1
                           :joins        [{:lib/type   :mbql/join
                                           :alias      "J"
                                           :stages     [{:lib/type     :mbql.stage/mbql
                                                         :source-table 2
                                                         :fields       [[:field {} 1]
                                                                        [:field {} 2]]}]
                                           :fields     (symbol "nil #_\"key is not present.\"")
                                           :conditions [[:= {} "a" "b"]]}]}]}
              (lib.convert/->mbql5
               {:type  :query
                :query {:source-table 1
                        :joins        [{:alias        "J"
                                        :source-query {:source-table 2
                                                       :fields       [[:field 1 nil]
                                                                      [:field 2 nil]]}
                                        :condition    [:= "a" "b"]}]}}))))))

(deftest ^:parallel do-not-add-extra-stages-to-join-test
  (is (=? {:stages [{:source-table 45060
                     :joins        [{:alias  "PRODUCTS__via__PRODUCT_ID"
                                     :stages [{:source-table 45050
                                               :fields       [[:field {:base-type :type/BigInteger} 45500]
                                                              [:field {:base-type :type/Text} 45507]]}]}]}]}
          (lib.convert/->mbql5 {:database 45001
                                :type     :query
                                :query    {:source-table 45060
                                           :joins        [{:strategy     :left-join
                                                           :alias        "PRODUCTS__via__PRODUCT_ID"
                                                           :fk-field-id  45607
                                                           :condition    [:=
                                                                          [:field 45607 nil]
                                                                          [:field 45500 {:join-alias "PRODUCTS__via__PRODUCT_ID"}]]
                                                           :source-query {:source-table 45050
                                                                          :fields       [[:field 45500 {:base-type :type/BigInteger}]
                                                                                         [:field 45507 {:base-type :type/Text}]]}}]}}))))

(deftest ^:parallel ->legacy-MBQL-ref-test
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                  (lib/expression "Tax Rate" (lib// (meta/field-metadata :orders :tax)
                                                    (meta/field-metadata :orders :total)))
                  (lib/aggregate (lib/count))
                  (lib/aggregate (lib/sum (meta/field-metadata :orders :total))))]
    (testing "string-name :field ref keeps :base-type, even when the conversion to MBQL 5 added it"
      (is (= [:field "USER_ID" {:base-type :type/Integer, :join-alias "ord1"}]
             (lib.convert/->legacy-MBQL-ref [:field {:lib/uuid                           "47afe974-396c-4213-8736-859399ba5e7e"
                                                     :base-type                          :type/Integer
                                                     :join-alias                         "ord1"
                                                     :lib/transformation-added-base-type true}
                                             "USER_ID"]))))
    (testing ":field ID ref"
      (are [opts expected-legacy-opts] (= [:field 1 expected-legacy-opts]
                                          (lib.convert/->legacy-MBQL-ref
                                           [:field (assoc opts :lib/uuid "47afe974-396c-4213-8736-859399ba5e7e") 1]))
        ;; the options are always there, and are nil when the ref has none
        {}                                                        nil
        {:temporal-unit :month}                                   {:temporal-unit :month}
        ;; :effective-type is dropped when it is the same as :base-type, or when there is no :base-type
        {:effective-type :type/Integer}                           nil
        {:base-type :type/Integer, :effective-type :type/Integer} {:base-type :type/Integer}
        {:base-type :type/Text, :effective-type :type/Date}       {:base-type :type/Text, :effective-type :type/Date}
        ;; a :base-type that the conversion to MBQL 5 added is dropped again
        {:base-type :type/Integer, :lib/transformation-added-base-type true} nil))
    (testing ":expression ref"
      (is (= [:expression "Tax Rate" {:base-type :type/Float}]
             (lib.convert/->legacy-MBQL-ref (lib/expression-ref query "Tax Rate"))))
      (testing "has no options when the ref has none"
        (is (= [:expression "Tax Rate"]
               (lib.convert/->legacy-MBQL-ref [:expression {:lib/uuid "47afe974-396c-4213-8736-859399ba5e7e"} "Tax Rate"])))))
    (testing ":aggregation ref"
      (let [sum-ref (lib/aggregation-ref query 1)]
        (testing "becomes an index into the aggregation list inside with-aggregation-list"
          (is (= [:aggregation 1]
                 (lib.convert/with-aggregation-list (lib/aggregations query)
                   (lib.convert/->legacy-MBQL-ref sum-ref)))))
        (testing "keeps its options, apart from an :effective-type that has no :base-type"
          (is (= [:aggregation 1 {:display-name "Revenue"}]
                 (lib.convert/with-aggregation-list (lib/aggregations query)
                   (lib.convert/->legacy-MBQL-ref
                    (lib.options/update-options sum-ref assoc :display-name "Revenue", :effective-type :type/Float))))))
        (testing "cannot be converted outside of with-aggregation-list"
          (is (thrown-with-msg?
               #?(:clj Throwable :cljs :default)
               #"Unable to find key"
               (lib.convert/->legacy-MBQL-ref sum-ref))))))
    ;; only Clojure validates `mu/defn` input schemas
    #?(:clj
       (testing "other refs like :metric are rejected"
         (is (thrown-with-msg?
              Throwable
              #"Invalid input"
              (lib.convert/->legacy-MBQL-ref [:metric {:lib/uuid "47afe974-396c-4213-8736-859399ba5e7e"} 1])))))))

(deftest ^:parallel dimension->mbql5-test
  (is (=? [:dimension
           {:stage-number 0, :lib/uuid string?}
           [:field {:base-type :type/BigInteger, :lib/uuid string?} 49]]
          (lib.convert/->mbql5 [:dimension [:field 49 {:base-type :type/BigInteger}] {:stage-number 0}]))))

(deftest ^:parallel case-schema-aggregation-test
  (is (= [:aggregation-options
          [:case
           [[[:< [:aggregation 0 {:base-type :type/Float}] 0.591] "60%"]]]
          {:name "A", :display-name "B"}]
         (mbql.normalize/normalize :metabase.legacy-mbql.schema/aggregation-options
                                   ["aggregation-options"
                                    ["case"
                                     [[["<" ["aggregation" 0 {"base-type" "type/Float"}] 0.591] "60%"]]]
                                    {"name" "A", "display-name" "B"}]))))

(deftest ^:parallel legacy-query-from-inner-query-test
  (is (=? {:database 1
           :native   {:query         "SELECT * FROM table WHERE {{checkin_date}};"
                      :template-tags {}}
           :type     :native}
          (lib.convert/legacy-query-from-inner-query
           1
           {:native        "SELECT * FROM table WHERE {{checkin_date}};"
            :template-tags {"checkin_date" {:name         "checkin_date"
                                            :display-name "Checkin Date"
                                            :type         :dimension
                                            :widget-type  :date/all-options
                                            :field-id     2}}}))))

(deftest ^:parallel ->legacy-native-query-test
  (testing "A native-only MBQL 5 query is converted to the legacy MBQL native query shape"
    (is (= {:database (meta/id)
            :type     :native
            :native   {:query "SELECT * FROM venues WHERE id = ?", :params [1]}}
           (lib.convert/->legacy-native-query
            {:lib/type     :mbql/query
             :lib/metadata meta/metadata-provider
             :database     (meta/id)
             :stages       [{:lib/type :mbql.stage/native
                             :native   "SELECT * FROM venues WHERE id = ?"
                             :params   [1]}]})))))

(deftest ^:parallel ->legacy-native-query-keep-other-keys-test
  (testing "Other keys of the query and of its native stage are kept as they are, with nothing converted"
    (let [pipeline        [{"$match" {"price" {"$eq" 1}}}
                           {"$group" {"_id" nil, "count" {"$sum" 1}}}]
          original-stages [{:lib/type     :mbql.stage/mbql
                            :source-table (meta/id :venues)
                            :aggregation  [[:count {:lib/uuid "00000000-0000-0000-0000-000000000001"}]]
                            :filters      [[:=
                                            {:lib/uuid "00000000-0000-0000-0000-000000000002"}
                                            [:field {:lib/uuid "00000000-0000-0000-0000-000000000003"} (meta/id :venues :price)]
                                            1]]}]]
      (is (= {:database           (meta/id)
              :type               :native
              :native             {:query pipeline, :collection "venues", :projections ["count"], :mbql? true}
              :info               {:context :ad-hoc}
              :qp/original-stages original-stages}
             (lib.convert/->legacy-native-query
              {:lib/type           :mbql/query
               :lib/metadata       meta/metadata-provider
               :database           (meta/id)
               :stages             [{:lib/type    :mbql.stage/native
                                     :native      pipeline
                                     :collection  "venues"
                                     :projections ["count"]
                                     :mbql?       true}]
               :info               {:context :ad-hoc}
               :qp/original-stages original-stages}))))))

(deftest ^:parallel ->mbql5-offset-inside-case-inside-aggregation-test
  (testing "#42377 sum(case([Total] > 0, offset([Total], -1))) survives the conversion to MBQL 5"
    ;; assert the conversion happens without an "Error normalizing" exception and that the clause shape is
    ;; preserved.
    (let [legacy {:database 2762
                  :type     :query
                  :query    {:aggregation  [[:sum [:case [[[:> [:field 139657 nil] 0]
                                                           [:offset {} [:field 139657 nil] -1]]]]]]
                             :breakout     [[:field 139658 nil]]
                             :source-table 33674}}
          mbql5  (lib.convert/->mbql5 legacy)]
      (is (=? {:stages [{:aggregation [[:sum {}
                                        [:case {}
                                         [[[:> {} [:field {} 139657] 0]
                                           [:offset {:lib/uuid string?} [:field {} 139657] -1]]]]]]}]}
              mbql5)))))
