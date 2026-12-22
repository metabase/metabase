(ns metabase.lib-be.schema-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.util.json :as json]))

(defn- normalize-external
  "`x` normalized by `schema` in [[lib-be.schema/external-registry]]."
  [schema x]
  (lib/normalize [:schema {:registry lib-be.schema/external-registry} [:ref schema]] x))

(deftest ^:parallel normalize-external-query-options-test
  (testing "the options of a clause of an exported query get no :lib/uuid, and keep the one they have"
    (let [field [:field {:base-type :type/Integer} ["Test database" "PUBLIC" "ORDERS" "ID"]]
          query {:lib/type :mbql/query
                 :database "Test database"
                 :stages   [{:lib/type     :mbql.stage/mbql
                             :source-table ["Test database" "PUBLIC" "ORDERS"]
                             :expressions  [[:+ {:lib/expression-name "Next"} field 1]]
                             :aggregation  [[:sum {:lib/uuid "eef18794-7d5f-409c-8017-00d306f9aec3"} field]]
                             :filters      [[:= {}
                                             [:expression {:base-type :type/Integer} "Next"]
                                             [:value {:effective-type :type/Integer} 1]]]
                             :order-by     [[:asc {} [:aggregation {} "eef18794-7d5f-409c-8017-00d306f9aec3"]]]}]}]
      (is (= query (normalize-external ::lib-be.schema/maybe-legacy-query query))))))

(deftest ^:parallel normalize-external-visualization-settings-test
  (testing "the portable references in exported visualization settings are kept"
    (let [field    ["field" ["Test database" "PUBLIC" "ORDERS" "ID"] nil]
          settings {:click_behavior  {:type "link", :linkType "question", :targetId "CardAAAAAAAAAAAAAAAAA"}
                    :link            {:entity {:id ["Test database" "PUBLIC" "ORDERS"], :model "table"}}
                    :scalar.segments [{:min 0, :max {:type "card", :id "CardAAAAAAAAAAAAAAAAA", :column "count"}}]
                    :column_settings {(json/encode ["ref" field])
                                      {:column_title   "Id"
                                       :click_behavior {:type "link", :linkType "dashboard", :targetId "DashboardAAAAAAAAAAAA"}}}}]
      (is (= settings (normalize-external ::lib.schema.visualization/visualization-settings settings))))))

(deftest ^:parallel normalize-external-legacy-query-test
  (testing "the portable references of an exported legacy query are kept"
    (let [query {:type     :query
                 :database "Test database"
                 :query    {:source-table "CardAAAAAAAAAAAAAAAAA"
                            :filter       [:= [:field ["Test database" "PUBLIC" "ORDERS" "ID"] nil] 1]
                            :joins        [{:alias        "Products"
                                            :source-table ["Test database" "PUBLIC" "PRODUCTS"]
                                            :condition    [:= 1 1]}]}}]
      (is (= query (normalize-external ::lib-be.schema/maybe-legacy-query query))))))

(deftest ^:parallel normalize-external-legacy-aggregations-test
  (testing "the clauses in an aggregation of a legacy query keep their portable references"
    (let [field [:field ["db" "PUBLIC" "T" "C"] nil]]
      (doseq [aggregation [[:sum field]
                           [:+ [:sum field] 1]
                           [:offset {:name "x"} [:sum field] -1]
                           [:aggregation-options [:share [:= field 1]] {:name "x"}]]
              :let        [query {:database "db", :type :query, :query {:source-table ["db" "PUBLIC" "T"], :aggregation [aggregation]}}]]
        (is (= query
               (lib/normalize [:schema {:registry lib-be.schema/external-registry} [:ref ::lib-be.schema/maybe-legacy-query]]
                              (json/decode (json/encode query) keyword)
                              {:throw? true})))))))

(deftest ^:parallel normalize-external-action-click-behavior-test
  (testing "the table and the dashcard of an exported click behavior are kept"
    (let [settings {:click_behavior {:type                   "action"
                                     :tableId                ["Test database" "PUBLIC" "ORDERS"]
                                     :objectDetailDashCardId "DashcardAAAAAAAAAAAAA"}}]
      (is (= settings (normalize-external ::lib.schema.visualization/visualization-settings settings))))))

(deftest ^:parallel normalize-external-parameter-mapping-test
  (testing "the entity id of the card of an exported parameter mapping is kept"
    (let [mapping {:parameter_id "abc"
                   :card_id      "CardAAAAAAAAAAAAAAAAA"
                   :target       [:dimension [:field ["Test database" "PUBLIC" "ORDERS" "ID"] nil]]}]
      (is (= mapping (normalize-external ::parameters.schema/parameter-mapping mapping))))))
