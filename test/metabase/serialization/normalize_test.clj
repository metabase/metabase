(ns metabase.serialization.normalize-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(defn- eid [c]
  (apply str (repeat 21 c)))

(defn- read-batch
  "A fn of a batch of keys that returns those of `entities`."
  [entities]
  (partial mapv (into {} (map (juxt serialization/key-of identity)) entities)))

(defn- normalize-all [entities]
  (serialization/normalize-all (map serialization/key-of entities) (read-batch entities)))

(deftest normalize-all-test
  (let [parent {:serdes/meta [{:model "Collection"}] :entity_id (eid \p) :name "Normalized parent"}
        child  {:serdes/meta [{:model "Collection"}] :entity_id (eid \q) :name "Normalized child" :parent_id (eid \p)}
        orphan {:serdes/meta [{:model "Collection"}] :entity_id (eid \o) :name "orphan" :parent_id (eid \x)}
        result (normalize-all [child orphan parent])]
    (testing "returns the entities an export writes once the entities are imported, with the columns the import derives"
      (is (=? [[["collections" "main" "normalized_parent"]
                {:entity_id (eid \p) :slug "normalized_parent"}]
               [["collections" "main" "normalized_parent" "normalized_child"]
                {:entity_id (eid \q) :slug "normalized_child" :parent_id (eid \p)}]]
              (:entities result))))
    (testing "returns the error of each entity that fails to load"
      (is (=? [{:model :model/Collection :id (eid \o)}]
              (map ex-data (:errors result))))
      (is (every? serialization/load-error? (:errors result))))
    (testing "imports nothing"
      (is (not (t2/exists? :model/Collection :entity_id [:in [(eid \p) (eid \q) (eid \o)]]))))))
