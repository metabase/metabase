(ns metabase-enterprise.dependencies.dependency-types-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.dependencies.dependency-types :as deps.dependency-types]
   [metabase.dependencies.core :as dependencies]))

(deftest ^:parallel dependency-types-are-spec-types-test
  (testing "the entity types the API takes are those the dependencies specs declare"
    (is (= deps.dependency-types/dependency-types (dependencies/entity-types)))))

(deftest ^:parallel dependency-types-fit-the-dependency-columns-test
  (testing "every entity type fits dependency.from_entity_type and to_entity_type, which are varchar(20) (v57)"
    (is (= #{} (into #{} (filter #(< 20 (count (name %)))) deps.dependency-types/dependency-types)))))
