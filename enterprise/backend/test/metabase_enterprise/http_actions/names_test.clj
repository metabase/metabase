(ns ^:synchronized metabase-enterprise.http-actions.names-test
  "The names of services, unique ignoring case, are checked when a write, or a whole pull, commits, so these tests
  commit what they write. HTTP actions may share a name."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.collections.core :as collections]
   [metabase.collections.test-utils :as collections.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:data-apps}
                        (http-actions.tu/with-committed-crm-service
                          ;; an action without a model syncs only while the Library syncs, which a test transaction
                          ;; around a temporary Library would keep from committing
                          (mt/with-model-cleanup [:model/Collection]
                            (when-not (collections/library-collection)
                              (collections/create-library-collection!))
                            (collections.tu/with-library-synced
                              (thunk)))))))

(def ^:private action-path
  "The path of the file of the HTTP action of [[http-actions.tu/request-discount-yaml]]."
  "collections/data_actions/requestdiscount.yaml")

(deftest pull-gives-a-deleted-service-name-to-a-new-one-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (http-actions.tu/load-request-discount!)
      (let [{v1 :version} (remote-sync.tu/push! url nil)
            service-path  (remote-sync.tu/entity-path! url "main" {:entity_id http-actions.tu/crm-service-eid})
            new-eid       "NewCrmServiceEid00001"
            replace-eid   #(str/replace % http-actions.tu/crm-service-eid new-eid)]
        ;; the new service takes the file and the name of the one deleted, and the action moves to it
        (remote-sync.tu/commit! url "main" {service-path (replace-eid (remote-sync.tu/read-file! url "main" service-path))
                                            action-path  (replace-eid (remote-sync.tu/read-file! url "main" action-path))})
        (testing "a pull of a branch that deleted a service and gave its name to a new one makes that change"
          (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
          (is (= {new-eid "CRM"}
                 (t2/select-fn->fn :entity_id :name :model/HttpService
                                   :entity_id [:in [http-actions.tu/crm-service-eid new-eid]]))))))))

(deftest pull-of-two-http-actions-with-one-name-test
  (testing "an import of two HTTP actions with one name, in two folders, stores both"
    (mt/with-model-cleanup [:model/Action :model/Collection]
      (let [folders (t2/insert-returning-instances! :model/Collection [{:namespace "data-actions" :name "A"}
                                                                       {:namespace "data-actions" :name "B"}])
            entity  #(assoc (http-actions.tu/request-discount-entity)
                            :name "getDeal" :entity_id (u/generate-nano-id) :collection_id (:entity_id %))]
        (serialization/load :model/Action (mapv entity folders))
        (is (= 2 (t2/count :model/Action :name "getDeal")))))))

(deftest pull-of-two-services-with-one-name-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (http-actions.tu/load-request-discount!)
      (let [{v1 :version} (remote-sync.tu/push! url nil)
            service-path  (remote-sync.tu/entity-path! url "main" {:entity_id http-actions.tu/crm-service-eid})
            copy-eid      "CopyOfCrmServiceEid01"]
        (remote-sync.tu/commit! url "main" {"services/crm_copy.yaml"
                                            (-> (remote-sync.tu/read-file! url "main" service-path)
                                                (str/replace http-actions.tu/crm-service-eid copy-eid)
                                                (str/replace "name: CRM" "name: crm"))})
        (testing "a pull that would leave two services with one name, ignoring case, is refused and changes nothing"
          (is (=? {:message "A service named crm already exists."}
                  (http-actions.tu/thrown #(remote-sync.tu/pull! url v1))))
          (is (not (t2/exists? :model/HttpService :entity_id copy-eid))))))))
