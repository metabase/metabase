(ns metabase.test.util.schema-registry-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.test.util.schema-registry :as test.schema-registry]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(deftest ^:synchronized refusing-redefinition-test
  (let [register! (#'test.schema-registry/refusing-redefinition mr/redefine!)
        k         (keyword (str `registered) (str (gensym)))]
    (register! k :int)
    (testing "another definition is refused, and the first one stays"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is already registered with another definition"
                            (register! k :string)))
      (is (= :int (mr/registered-schema k))))
    (testing "the same definition is fine"
      (is (nil? (register! k :int))))
    (testing "mr/redefine! replaces it"
      (mr/redefine! k :string)
      (is (= :string (mr/registered-schema k))))))
