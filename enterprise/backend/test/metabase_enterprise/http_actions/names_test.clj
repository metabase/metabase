(ns ^:synchronized metabase-enterprise.http-actions.names-test
  "HTTP actions may share a name."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:data-apps}
                        (http-actions.tu/with-crm-service
                          (thunk)))))

(deftest pull-of-two-http-actions-with-one-name-test
  (testing "an import of two HTTP actions with one name, in two folders, stores both"
    (mt/with-model-cleanup [:model/Action :model/Collection]
      (let [folders (t2/insert-returning-instances! :model/Collection [{:namespace "data-actions" :name "A"}
                                                                       {:namespace "data-actions" :name "B"}])
            entity  #(assoc (http-actions.tu/request-discount-entity)
                            :name "getDeal" :entity_id (u/generate-nano-id) :collection_id (:entity_id %))]
        (serialization/load :model/Action (mapv entity folders))
        (is (= 2 (t2/count :model/Action :name "getDeal")))))))
