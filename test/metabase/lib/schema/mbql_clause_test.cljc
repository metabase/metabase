(ns metabase.lib.schema.mbql-clause-test
  (:require
   [clojure.test :refer [are deftest is testing]]
   [malli.core :as mc]
   [metabase.lib.schema.expression :as expression]
   [metabase.lib.schema.filter]
   [metabase.lib.schema.literal]
   [metabase.lib.schema.mbql-clause :as mbql-clause]
   [metabase.util.malli.registry :as mr]))

(comment metabase.lib.schema.filter/keep-me
         metabase.lib.schema.literal/keep-me)

(deftest ^:parallel schema-test
  (is (mr/validate
       ::mbql-clause/clause
       [:contains {:lib/uuid "1527d17e-a2f0-4e5f-a92b-65d1db90c094"} "x" "y"]))
  (testing "1 should not be allowed as a <string> arg"
    (binding [expression/*suppress-expression-type-check?* false]
      (is (not (mr/validate
                ::mbql-clause/clause
                [:contains {:lib/uuid "1527d17e-a2f0-4e5f-a92b-65d1db90c094"} "x" 1]))))))

(deftest ^:parallel resolve-schema-test
  (testing "Schema should be registered"
    (is (mbql-clause/resolve-schema :contains)))
  (testing "Schema should be valid"
    (is (mc/schema (mbql-clause/resolve-schema :contains)))))

(deftest ^:synchronized namespaced-clause-test
  (let [clause-schema (mr/registered-schema ::mbql-clause/clause)
        options       {:lib/uuid "1527d17e-a2f0-4e5f-a92b-65d1db90c094"}]
    (mbql-clause/define-mbql-clause ::namespaced :- :type/Text
      [:tuple [:= ::namespaced] :map :string])
    (testing "defining a clause with a namespaced tag doesn't change the schema of all clauses"
      (is (identical? clause-schema (mr/registered-schema ::mbql-clause/clause))))
    (testing "the clause is valid by its own schema, also inside another clause"
      (are [valid? clause] (= valid? (mr/validate ::mbql-clause/clause clause))
        true  [::namespaced options "x"]
        true  [:contains options "x" [::namespaced options "y"]]
        false [::namespaced options 1]
        false [:contains options "x" [::namespaced options 1]]
        false [::unknown options "x"]))))
