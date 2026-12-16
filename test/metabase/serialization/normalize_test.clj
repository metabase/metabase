(ns metabase.serialization.normalize-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

(defn- normalize-all
  "What [[serialization/normalize-all]] returns for `entities`, each by its key."
  [entities]
  (into [] (serialization/normalize-all (map serialization/key-of entities)
                                        (partial mapv (into {} (map (juxt serialization/key-of identity)) entities)))))

(defn- normalize
  "`entity` as [[normalize-all]] returns it."
  [entity]
  (second (first (normalize-all [entity]))))

(def ^:private card
  "A hand-written Card file, with an undeclared key, a nil and a default."
  {:serdes/meta            [{:model "Card"}]
   :entity_id              "CardAAAAAAAAAAAAAAAAA"
   :name                   "Test card"
   :type                   "question"
   :display                "table"
   :creator_id             "user@example.com"
   :database_id            "Test database"
   :visualization_settings {}
   :archived               false
   :description            nil
   :undeclared             "dropped"
   :dataset_query          {:lib/type "mbql/query"
                            :database "Test database"
                            :stages   [{:lib/type     "mbql.stage/mbql"
                                        :source-table ["Test database" "PUBLIC" "ORDERS"]
                                        :aggregation  [["count" {}]]
                                        :undeclared   "dropped"}]}})

(deftest normalize-all-test
  (testing "the undeclared keys, nils and defaults are left out, the schema defaults filled in and the query normalized"
    (is (= {:serdes/meta            [{:model "Card"}]
            :entity_id              "CardAAAAAAAAAAAAAAAAA"
            :name                   "Test card"
            :type                   :question
            :display                :table
            :creator_id             "user@example.com"
            :database_id            "Test database"
            :visualization_settings {}
            :parameters             []
            :parameter_mappings     []
            :dataset_query          {:lib/type :mbql/query
                                     :database "Test database"
                                     :stages   [{:lib/type     :mbql.stage/mbql
                                                 :source-table ["Test database" "PUBLIC" "ORDERS"]
                                                 :aggregation  [[:count {}]]}]}}
           (normalize card))))
  (testing "a legacy query is normalized too, and stays legacy"
    (is (= {:type     :query
            :database "Test database"
            :query    {:source-table ["Test database" "PUBLIC" "ORDERS"]
                       :aggregation  [[:count]]
                       :joins        [{:alias        "Question"
                                       :source-table "CardBBBBBBBBBBBBBBBBB"
                                       :condition    [:= 1 1]}]}}
           (:dataset_query (normalize (assoc card :dataset_query
                                             {:type       "query"
                                              :database   "Test database"
                                              :undeclared "dropped"
                                              :query      {:source-table ["Test database" "PUBLIC" "ORDERS"]
                                                           :aggregation  [["count"]]
                                                           :joins        [{:alias        "Question"
                                                                           :source-table "CardBBBBBBBBBBBBBBBBB"
                                                                           :condition    ["=" 1 1]}]}})))))))

(deftest normalize-all-children-test
  (testing "the undeclared keys of children and of maps nested in them are dropped"
    (is (= {:serdes/meta [{:model "Dashboard"}]
            :entity_id   "DashboardAAAAAAAAAAAA"
            :name        "Test dashboard"
            :creator_id  "user@example.com"
            :width       "fixed"
            :parameters  []
            :dashcards   [{:entity_id              "DashcardAAAAAAAAAAAAA"
                           :card_id                "CardAAAAAAAAAAAAAAAAA"
                           :row                    0
                           :col                    0
                           :size_x                 4
                           :size_y                 4
                           :inline_parameters      []
                           :visualization_settings {}
                           :parameter_mappings     [{:parameter_id "abc"
                                                     :card_id      "CardAAAAAAAAAAAAAAAAA"
                                                     :target       [:dimension
                                                                    [:field ["Test database" "PUBLIC" "ORDERS" "ID"] nil]]}]}]}
           (normalize
            {:serdes/meta [{:model "Dashboard"}]
             :entity_id   "DashboardAAAAAAAAAAAA"
             :name        "Test dashboard"
             :creator_id  "user@example.com"
             :undeclared  "dropped"
             :dashcards   [{:entity_id          "DashcardAAAAAAAAAAAAA"
                            :card_id            "CardAAAAAAAAAAAAAAAAA"
                            :row                0
                            :col                0
                            :size_x             4
                            :size_y             4
                            :undeclared         "dropped"
                            :parameter_mappings [{:parameter_id "abc"
                                                  :card_id      "CardAAAAAAAAAAAAAAAAA"
                                                  :target       ["dimension"
                                                                 ["field" ["Test database" "PUBLIC" "ORDERS" "ID"] nil]]
                                                  :undeclared   "dropped"}]}]})))))

(deftest normalize-all-keys-test
  (testing "each entity comes with its key, in the order of the keys"
    (let [collection {:serdes/meta [{:model "Collection"}] :entity_id "CollectionAAAAAAAAAAA" :name "coll" :slug "coll"}
          other      (assoc collection :entity_id "CollectionBBBBBBBBBBB")]
      (is (=? [[[:model/Collection "CollectionBBBBBBBBBBB"] {:entity_id "CollectionBBBBBBBBBBB"}]
               [[:model/Collection "CollectionAAAAAAAAAAA"] {:entity_id "CollectionAAAAAAAAAAA"}]]
              (normalize-all [other collection]))))))

(deftest normalize-all-schema-error-test
  (testing "an entity that does not match the schema of its model throws a schema error"
    (is (serialization/schema-error? (is (thrown? Exception (normalize (assoc card :name 42))))))))
