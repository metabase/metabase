(ns metabase.serialization.lint-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.schema :as serialization.schema]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

(defn- eid [c]
  (apply str (repeat 21 c)))

(defn- lint
  "The ex-data of the errors [[serialization/lint-all]] finds in `entities`, a map from key to entity, or to the error of
  reading it."
  [entities]
  (map ex-data
       (serialization/lint-all (keys entities)
                               (partial mapv (fn [k]
                                               (let [entity (entities k)]
                                                 (if (instance? Exception entity)
                                                   (throw entity)
                                                   entity)))))))

(def ^:private collection
  {:serdes/meta [{:model "Collection"}] :entity_id (eid \a) :name "coll" :slug "coll"})

(def ^:private card
  {:serdes/meta            [{:model "Card"}]
   :entity_id              (eid \b)
   :name                   "card"
   :display                :table
   :type                   :question
   :creator_id             "user@example.com"
   :visualization_settings {}
   :dataset_query          {:lib/type "mbql/query"
                            :database "db"
                            :stages   [{:lib/type "mbql.stage/mbql" :source-table ["db" "PUBLIC" "ORDERS"]}]}})

(defn- key-model [entity]
  (serialization/model-of entity))

(deftest lint-valid-entities-test
  (testing "returns no error for entities that match the schemas of their models"
    (is (= [] (lint {[:model/Collection (eid \a)] collection
                     [:model/Card (eid \b)]       card})))))

(deftest lint-unreadable-entity-test
  (testing "returns the error of an entity that fails to read"
    (is (=? [{:type ::serialization.schema/unreadable-entity-error-type :file "broken.yaml"}]
            (lint {[:model/Collection (eid \a)] collection
                   [:model/Collection (eid \c)] (serialization/unreadable-entity "broken.yaml" (ex-info "broken" {}))}))))
  (testing "any other error of reading throws"
    (is (thrown-with-msg? Exception #"disk" (lint {[:model/Collection (eid \a)] (ex-info "disk" {})})))))

(deftest lint-invalid-entity-test
  (testing "returns the error of an entity that does not match the schema of its model"
    (are [entity error] (=? [{:type  ::serialization.schema/invalid-entity-error-type
                              :model (key-model entity)
                              :error error}]
                            (lint {[(key-model entity) (:entity_id entity)] entity}))
      (assoc collection :name 42)                          {:name some?}
      (assoc collection :descriptoin "typo")               {:descriptoin some?}
      (assoc collection :entity_id (eid \!))               {:entity_id some?}
      (assoc collection :entity_id "short")                {:entity_id some?}
      (assoc card :collection_id "short")                  {:collection_id some?}
      (assoc-in card [:dataset_query :stages] [{:lib/type "nonsense"}]) some?
      (assoc-in card [:dataset_query :stages 0 :source-card] "short")   some?)))
