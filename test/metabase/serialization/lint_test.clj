(ns metabase.serialization.lint-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.schema :as serialization.schema]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]))

(use-fixtures :once (fixtures/initialize :db))

(defn- lint-all
  "What [[serialization/lint-all]] returns for `entities`, a map from key to entity, or to the error of reading it, with
  the ex-data of each error in its place."
  [entities]
  (update-vals (serialization/lint-all (keys entities)
                                       (partial mapv (fn [k]
                                                       (let [entity (entities k)]
                                                         (if (instance? Exception entity)
                                                           (throw entity)
                                                           entity)))))
               (partial mapv (fn [[k e]] [k (ex-data e)]))))

(defn- lint
  "The ex-data of the errors, without the warnings, that [[lint-all]] finds in `entities`."
  [entities]
  (map second (:errors (lint-all entities))))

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

(def ^:private serialized-dashboard
  {:serdes/meta [{:model "Dashboard"}]
   :entity_id   (u/generate-nano-id)
   :name        "dashboard"
   :creator_id  "user@example.com"})

(defn- lint-entities
  "The [[lint]] of `entities`, each by its key."
  [entities]
  (lint (into {} (map (juxt serialization/key-of identity)) entities)))

(deftest lint-valid-entities-test
  (testing "returns no error for entities that match the schemas of their models"
    (is (= [] (lint-entities [serialized-collection serialized-card]))))
  (testing "ignores keys that import drops"
    (is (= [] (lint-entities [(assoc serialized-collection :created_at "2020-01-01T00:00:00Z" :descriptoin "typo")])))))

(deftest lint-read-error-test
  (testing "returns the error of an entity that fails to read"
    (is (=? [{:type ::serialization.schema/read-error :file "broken.yaml"}]
            (lint {(serialization/key-of serialized-collection) serialized-collection
                   [:model/Collection (u/generate-nano-id)]     (serialization/read-error "broken" "broken.yaml")}))))
  (testing "any other error of reading throws"
    (is (thrown-with-msg? Exception #"disk" (lint {(serialization/key-of serialized-collection) (ex-info "disk" {})})))))

(deftest lint-schema-error-test
  (testing "returns the error of an entity that does not match the schema of its model"
    (are [entity error] (=? [{:type  ::serialization.schema/schema-error
                              :model (serialization/model-of entity)
                              :error error}]
                            (lint {[(serialization/model-of entity) (:entity_id entity)] entity}))
      (assoc serialized-collection :name 42)                                       {:name some?}
      (assoc serialized-collection :entity_id (apply str (repeat 21 \!)))          {:entity_id some?}
      (assoc serialized-collection :entity_id "short")                             {:entity_id some?}
      (assoc serialized-card :collection_id "short")                               {:collection_id some?}
      (assoc-in serialized-card [:dataset_query :stages] [{:lib/type "nonsense"}]) some?
      (assoc serialized-dashboard :dashcards ["not a map"])                        {:dashcards some?}
      (assoc-in serialized-card [:dataset_query :stages 0 :source-card] "short")   some?)))

(deftest lint-missing-entity-test
  (let [card-id      (u/generate-nano-id)
        tab-id       (u/generate-nano-id)
        missing-id   (u/generate-nano-id)
        source-card  (assoc serialized-card :entity_id card-id)
        card         (assoc-in serialized-card [:dataset_query :stages 0]
                               {:lib/type "mbql.stage/mbql" :source-card card-id})
        dashboard    {:serdes/meta [{:model "Dashboard"}]
                      :entity_id   (u/generate-nano-id)
                      :name        "dashboard"
                      :creator_id  "user@example.com"
                      :tabs        [{:entity_id tab-id :name "tab" :position 0}]
                      :dashcards   []}
        link-to-tab  (assoc serialized-card :visualization_settings
                            {:click_behavior {:type     "link"
                                              :linkType "dashboard"
                                              :targetId (:entity_id dashboard)
                                              :tabId    tab-id}})
        not-found    (fn [model id] {:type ::serialization.schema/missing-entity :model model :id id})]
    (testing "returns no error for references to the other entities and their child entities"
      (is (= [] (lint-entities [source-card card])))
      (is (= [] (lint-entities [dashboard link-to-tab]))))
    (testing "returns an error for each entity id that none of the entities has, with the key of the entity naming it"
      (is (= [(not-found :model/Card card-id)] (lint-entities [card])))
      (is (= #{(not-found :model/Card card-id) (not-found :model/Collection missing-id)}
             (set (lint-entities [(assoc card :collection_id missing-id)]))))
      (is (= [(not-found :model/DashboardTab tab-id)] (lint-entities [(assoc dashboard :tabs []) link-to-tab])))
      (is (= [(serialization/key-of card)]
             (map first (:errors (lint-all {(serialization/key-of card) card}))))))
    (testing "an entity whose child entities are malformed has only a schema error"
      (doseq [tabs [42 [42]]]
        (is (=? [{:type ::serialization.schema/schema-error}]
                (lint-entities [(assoc dashboard :tabs tabs)])))))
    (testing "an entity that does not match its schema is found"
      (is (=? [{:type ::serialization.schema/schema-error}]
              (lint-entities [card (assoc source-card :name 42)]))))
    (testing "returns no error for entities that every instance has"
      (is (= [(not-found :model/TransformTag missing-id)]
             (lint-entities [{:serdes/meta [{:model "TransformJob"}]
                              :entity_id   (u/generate-nano-id)
                              :name        "job"
                              :schedule    "0 0 0 * * ? *"
                              :job_tags    [{:tag_id "wYLcUPbtF7jVPO0duGGHR" :position 0}
                                            {:tag_id missing-id :position 1}]}]))))))

(deftest lint-what-import-takes-test
  (testing "an entity that an import skips has no error"
    (is (= [] (lint-entities [{:serdes/meta [{:model "Action"}]
                               :entity_id   (u/generate-nano-id)
                               :name        "action"
                               :type        :http}]))))
  (testing "a timeline that no entity has is an error, since an import loads the card without it"
    (is (=? [{:type ::serialization.schema/missing-entity :model :model/Timeline}]
            (lint-entities [(assoc serialized-card :visualization_settings
                                   {:timeline.selected_timeline_ids [(u/generate-nano-id)]})]))))
  (testing "a field reference that names no field is a warning"
    (let [card (assoc serialized-card :visualization_settings
                      {:column_settings {"[\"ref\",[\"field\",[\"other\",\"PUBLIC\",\"T\"],null]]" {}}})]
      (is (contains? (into #{}
                           (map (comp (juxt :model :id) second))
                           (:warnings (lint-all {(serialization/key-of card) card})))
                     [:model/Field ["other" "PUBLIC" "T"]])))))

(deftest lint-circular-dependency-test
  (let [link-to (fn [id target-id]
                  (assoc serialized-card
                         :entity_id              id
                         :visualization_settings {:click_behavior {:type "link" :linkType "question" :targetId target-id}}))
        [a b c] (repeatedly 3 u/generate-nano-id)]
    (testing "every entity of a cycle that an import cannot break is an error, without the ones that depend on it"
      (is (= #{[:model/Card a] [:model/Card b]}
             (into #{} (map first) (:errors (lint-all (into {} (map (juxt serialization/key-of identity))
                                                            [(link-to a b) (link-to b a) (link-to c a)]))))))
      (is (=? [{:type ::serialization.schema/circular-dependency} {:type ::serialization.schema/circular-dependency}]
              (lint-entities [(link-to a b) (link-to b a)]))))
    (testing "a cycle that an import breaks is no error"
      (let [dashboard (assoc serialized-dashboard :dashcards [{:entity_id (u/generate-nano-id) :card_id a}])]
        (is (= [] (filter #(= ::serialization.schema/circular-dependency (:type %))
                          (lint-entities [(assoc serialized-card :entity_id a :dashboard_id (:entity_id dashboard))
                                          dashboard]))))))))

(deftest lint-data-model-test
  (testing "references to databases, tables and fields that no entity has are warnings"
    (let [card-key  (serialization/key-of serialized-card)
          database  {:serdes/meta [{:model "Database" :id "db"}] :name "db" :engine :h2}
          not-found (fn [model ref] [card-key {:type ::serialization.schema/missing-entity :model model :id ref}])]
      (is (= {:errors [] :warnings [(not-found :model/Database "db")]}
             (lint-all {card-key serialized-card})))
      (is (= [(not-found :model/Table ["db" "PUBLIC" "ORDERS"])]
             (:warnings (lint-all {card-key serialized-card, [:model/Database "db"] database})))))))
