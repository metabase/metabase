(ns metabase-enterprise.remote-sync.http-actions-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.resolve :as http-actions.resolve]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; an HTTP action syncs only with the service it names, which a push refuses to leave behind, and lives in a data app's
;; collection
(use-fixtures :each (fn [thunk] (actions-rest.tu/with-crm-service (actions-rest.tu/with-app (thunk)))))

(defn- action-path!
  "The path of the file of the HTTP action of [[actions-rest.tu/request-discount-yaml]] at the tip of `main` of the
  repository of `url`."
  [url]
  (remote-sync.tu/entity-path! url "main" (actions-rest.tu/request-discount-entity)))

(deftest remote-sync-change-list-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (let [id (:id (actions-rest.tu/load-request-discount!))]
          (testing "a new HTTP action is a change"
            (is (=? [{:status "create"}]
                    (filter (comp #{[:model/Action "2cfpNUk0Pb5sItOz4jVAg"]} :key)
                            (remote-sync.tu/local-changes! url nil)))))
          (testing "the change list shows it with no model, in its app's collection"
            (let [items (filter (comp #{["action" id]} (juxt :model :id))
                                (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")))
                  {:keys [model collection]} (:data (first items))]
              (is (=? [{:id id :name "requestDiscount" :sync_status "create" :data {:id id :type "http_action"}}]
                      items))
              (is (nil? model))
              (is (=? {:id (:resource_collection_id actions-rest.tu/*app*)} collection))
              (is (= "data-apps" (some-> collection :namespace name))))))))))

(deftest removed-file-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (let [id            (:id (actions-rest.tu/load-request-discount!))
              {v1 :version} (remote-sync.tu/push! url nil)
              path          (action-path! url)]
          (testing "a push writes the HTTP action to a file in its app's collection directory"
            (is (some-> path (str/starts-with? "collections/data_apps/"))))
          (remote-sync.tu/commit! url "main" {path nil})
          (testing "a pull of a branch that removed an HTTP action's file deletes the action, as another instance does"
            (is (=? {:status :success :outcome {:kind "pulled" :count 1}} (remote-sync.tu/pull! url v1)))
            (is (not (t2/exists? :model/Action :id id)))))))))

(deftest removed-service-file-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (let [id            (:id (actions-rest.tu/load-request-discount!))
              {v1 :version} (remote-sync.tu/push! url nil)
              service-path  (remote-sync.tu/entity-path! url "main" {:entity_id actions-rest.tu/crm-service-eid})]
          (remote-sync.tu/commit! url "main" {service-path nil})
          (testing "a pull of a branch that removed a service's file while its actions stay deletes the service"
            (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
            (is (not (t2/exists? :model/HttpService :entity_id actions-rest.tu/crm-service-eid))))
          (testing "and leaves its actions, which answer that their service is missing"
            (is (=? {:status-code 400 :error-code "not-configured" :missing-service true}
                    (try
                      (http-actions.resolve/resolve-action (t2/select-one :model/Action :id id))
                      (catch clojure.lang.ExceptionInfo e
                        (ex-data e)))))))))))

(deftest service-round-trip-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action]
        (actions-rest.tu/load-request-discount!)
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              service-path  (remote-sync.tu/entity-path! url "main" {:entity_id actions-rest.tu/crm-service-eid})
              content       (some->> service-path (remote-sync.tu/read-file! url "main"))]
          (testing "a push writes the service of an HTTP action to its file in the services folder"
            (is (= "services/crm.yaml" service-path)))
          (testing "a pull of a change to the file changes the service"
            (remote-sync.tu/commit! url "main" {service-path (str/replace content "name: CRM" "name: CRM\ndescription: Changed elsewhere")})
            (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
            (is (= "Changed elsewhere"
                   (t2/select-one-fn :description :model/HttpService :entity_id actions-rest.tu/crm-service-eid)))))))))
