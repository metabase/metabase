(ns metabase.serialization.problems-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.problems :as serialization.problems]
   [metabase.util.malli.registry :as mr]))

(deftest ^:parallel explanation-errors-test
  (let [schema [:map
                [:display :keyword]
                [:type [:enum :question :model]]
                [:stages [:sequential [:map [:n (into [:enum] (range 11))]]]]]]
    (testing "each failing place is a YAML key path, named as YAML holds its values"
      (is (= [{:key-path ["display"] :message "should be a string"}
              {:key-path ["type"] :message "should be one of: question, model"}
              {:key-path ["stages" 1 "n"] :message "should be one of the 11 values this key accepts"}]
             (serialization.problems/explanation-errors
              (mr/explain schema {:display 42 :type :card :stages [{:n 1} {:n 12}]})))))))
