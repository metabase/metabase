(ns metabase-enterprise.data-testing.subject.transform-test
  "The `:transform` subject plan of a transform whose query does not compile."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.subject.transform]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.lib.core :as lib]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest uncompilable-transform-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms :transforms-testing}
      (let [plan-of (fn [source]
                      (mt/with-temp [:model/Transform {transform-id :id} (assoc (data-testing.test-util/id-transform :people)
                                                                                :source source)]
                        (data-testing.test-util/refusal
                         #(data-testing.subject/subject-plan :transform
                                                             (t2/select-one :model/Transform :id transform-id)
                                                             {:inputs [] :expectations []}))))]
        (testing "a query that reads a card that does not exist is refused as an uncompilable subject"
          (let [{:keys [error-type message]}
                (plan-of {:type  :query
                          :query (-> (lib/native-query (mt/metadata-provider) "SELECT id FROM {{#999999999}} AS c")
                                     (lib/with-template-tags {"#999999999" {:type         :card
                                                                            :name         "#999999999"
                                                                            :display-name "#999999999"
                                                                            :card-id      999999999}}))})]
            (is (= ::data-testing.errors/uncompilable-subject error-type))
            (is (re-find #"^The query under test could not be compiled to SQL: " message) message)))
        (testing "control: a transform whose query compiles is not refused"
          (is (nil? (plan-of (:source (data-testing.test-util/id-transform :people))))))))))
