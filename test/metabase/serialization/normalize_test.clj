(ns metabase.serialization.normalize-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private serialized-parent
  {:serdes/meta [{:model "Collection"}] :entity_id (u/generate-nano-id) :name "Normalized parent"})

(def ^:private serialized-child
  {:serdes/meta [{:model "Collection"}]
   :entity_id   (u/generate-nano-id)
   :name        "Normalized child"
   :parent_id   (:entity_id serialized-parent)})

(def ^:private serialized-orphan
  {:serdes/meta [{:model "Collection"}] :entity_id (u/generate-nano-id) :name "orphan" :parent_id (u/generate-nano-id)})

(defn- normalize-all [entities]
  (serialization/normalize-all (map serialization/key-of entities)
                               (partial mapv (into {} (map (juxt serialization/key-of identity)) entities))))

(deftest normalize-all-test
  (let [result (normalize-all [serialized-child serialized-parent])]
    (testing "returns the entities an export writes once the entities are imported, with the columns the import derives"
      (is (=? {:entities [[["collections" "main" "normalized_parent"]
                           {:entity_id (:entity_id serialized-parent) :slug "normalized_parent"}]
                          [["collections" "main" "normalized_parent" "normalized_child"]
                           {:entity_id (:entity_id serialized-child)
                            :slug      "normalized_child"
                            :parent_id (:entity_id serialized-parent)}]]
               :errors   []}
              (update result :entities #(sort-by (comp count first) %)))))
    (testing "imports nothing"
      (is (not (t2/exists? :model/Collection
                           :entity_id [:in (map :entity_id [serialized-parent serialized-child])]))))))

(deftest normalize-all-load-error-test
  (testing "returns the load error of each entity that fails to load, and the others exported"
    (let [result (normalize-all [serialized-orphan serialized-parent])]
      (is (=? {:entities [[["collections" "main" "normalized_parent"] {:entity_id (:entity_id serialized-parent)}]]
               :errors   [#(and (serialization/load-error? %)
                                (= {:model :model/Collection :id (:entity_id serialized-orphan)}
                                   (select-keys (ex-data %) [:model :id])))]}
              result)))))
