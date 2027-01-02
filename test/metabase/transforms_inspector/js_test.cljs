(ns metabase.transforms-inspector.js-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.transforms-inspector.js :as inspector.js]))

(defn- field-names [result]
  (mapv #(unchecked-get % "name") result))

(deftest ^:parallel interesting-fields-applies-type-rules-test
  (testing "Type values from JS are strings, and the type rules still apply to them (#90243)"
    (let [fields #js [#js {"id"            1
                           "name"          "status"
                           "base_type"     "type/Text"
                           "semantic_type" nil
                           "stats"         #js {"distinct_count" 5}}
                      #js {"id"            2
                           "name"          "created_at"
                           "base_type"     "type/DateTime"
                           "semantic_type" nil
                           "stats"         #js {"distinct_count" 500}}
                      #js {"id"            3
                           "name"          "customer"
                           "base_type"     "type/Integer"
                           "semantic_type" "type/FK"
                           "stats"         #js {"distinct_count" 50}}]
          result (inspector.js/interestingFields fields nil nil nil)]
      (testing "the temporal column (0.9) sorts before the categorical one (0.8), and the FK is dropped"
        (is (= ["created_at" "status"] (field-names result))))
      (testing "scores come from the type rules"
        (is (= [0.9 0.8]
               (mapv #(unchecked-get (unchecked-get % "interestingness") "score") result))))
      (testing "the type values go back to JS unchanged"
        (is (= "type/DateTime" (unchecked-get (first result) "base_type")))))))
