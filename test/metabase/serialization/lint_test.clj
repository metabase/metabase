(ns metabase.serialization.lint-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.schema :as serialization.schema]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]))

(use-fixtures :once (fixtures/initialize :db))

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

(def ^:private serialized-collection
  {:serdes/meta [{:model "Collection"}] :entity_id (u/generate-nano-id) :name "coll" :slug "coll"})

(def ^:private serialized-card
  {:serdes/meta            [{:model "Card"}]
   :entity_id              (u/generate-nano-id)
   :name                   "card"
   :display                :table
   :type                   :question
   :creator_id             "user@example.com"
   :visualization_settings {}
   :dataset_query          {:lib/type "mbql/query"
                            :database "db"
                            :stages   [{:lib/type "mbql.stage/mbql" :source-table ["db" "PUBLIC" "ORDERS"]}]}})

(defn- lint-entities
  "The [[lint]] of `entities`, each by its key."
  [entities]
  (lint (into {} (map (juxt serialization/key-of identity)) entities)))

(deftest lint-valid-entities-test
  (testing "returns no error for entities that match the schemas of their models"
    (is (= [] (lint-entities [serialized-collection serialized-card])))))

(deftest lint-read-error-test
  (testing "returns the error of an entity that fails to read"
    (is (=? [{:type ::serialization.schema/read-error-type :file "broken.yaml"}]
            (lint {(serialization/key-of serialized-collection) serialized-collection
                   [:model/Collection (u/generate-nano-id)]     (serialization/read-error "broken" "broken.yaml")}))))
  (testing "any other error of reading throws"
    (is (thrown-with-msg? Exception #"disk" (lint {(serialization/key-of serialized-collection) (ex-info "disk" {})})))))

(deftest lint-schema-error-test
  (testing "returns the error of an entity that does not match the schema of its model"
    (are [entity error] (=? [{:type  ::serialization.schema/schema-error-type
                              :model (serialization/model-of entity)
                              :error error}]
                            (lint {[(serialization/model-of entity) (:entity_id entity)] entity}))
      (assoc serialized-collection :name 42)                                       {:name some?}
      (assoc serialized-collection :descriptoin "typo")                            {:descriptoin some?}
      (assoc serialized-collection :entity_id (apply str (repeat 21 \!)))          {:entity_id some?}
      (assoc serialized-collection :entity_id "short")                             {:entity_id some?}
      (assoc serialized-card :collection_id "short")                               {:collection_id some?}
      (assoc-in serialized-card [:dataset_query :stages] [{:lib/type "nonsense"}]) some?
      (assoc-in serialized-card [:dataset_query :stages 0 :source-card] "short")   some?)))
