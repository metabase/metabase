(ns metabase-enterprise.remote-sync.http-actions-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.resolve :as http-actions.resolve]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.actions.models :as actions.models]
   [metabase.collections.test-utils :as collections.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; an HTTP action syncs only with the service it names, which a push refuses to leave behind, and, as an action without
;; a model, only while the Library syncs
(use-fixtures :each (fn [thunk] (http-actions.tu/with-crm-service (collections.tu/with-library-synced (thunk)))))

(defn- action-path!
  "The path of the file of the HTTP action of [[http-actions.tu/request-discount-yaml]] at the tip of `main` of the
  repository of `url`."
  [url]
  (remote-sync.tu/entity-path! url "main" (http-actions.tu/request-discount-entity)))

(deftest remote-sync-change-list-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (let [id (:id (http-actions.tu/load-request-discount!))]
          (testing "a new HTTP action is a change"
            (is (=? [{:status "create"}]
                    (filter (comp #{[:model/Action "2cfpNUk0Pb5sItOz4jVAg"]} :key)
                            (remote-sync.tu/local-changes! url nil)))))
          (testing "the change list shows it with no model, in the data actions root"
            (let [items (filter (comp #{["action" id]} (juxt :model :id))
                                (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")))
                  {:keys [model collection]} (:data (first items))]
              (is (=? [{:id id :name "requestDiscount" :sync_status "create" :data {:id id :type "http_action"}}]
                      items))
              (is (nil? model))
              (is (=? {:id "root"} collection))
              (is (= "data-actions" (some-> collection :namespace name))))))))))

(deftest archived-not-synced-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (let [id            (:id (http-actions.tu/load-request-discount!))
              {v1 :version} (remote-sync.tu/push! url nil)
              path          (action-path! url)]
          (testing "a push writes the HTTP action to its file"
            (is (contains? (remote-sync.tu/files! url "main") path)))
          (actions.models/update-actions! [{:id id :archived true}] {:writer :import})
          (let [{v2 :version :as result} (remote-sync.tu/push! url v1)]
            (testing "the push after it is archived removes its file"
              (is (=? {:status :success :outcome {:kind "pushed"}} result))
              (is (not (contains? (remote-sync.tu/files! url "main") path))))
            (actions.models/update-actions! [{:id id :archived false}] {:writer :import})
            (testing "the push after it is restored writes its file back"
              (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
              (is (contains? (remote-sync.tu/files! url "main") path)))))))))

(deftest removed-file-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (let [id            (:id (http-actions.tu/load-request-discount!))
              {v1 :version} (remote-sync.tu/push! url nil)
              path          (action-path! url)]
          (testing "a push writes the HTTP action to a file in the data actions directory"
            (is (some-> path (str/starts-with? "collections/data_actions/"))))
          (remote-sync.tu/commit! url "main" {path nil})
          (testing "a pull of a branch that removed an HTTP action's file deletes the action, as another instance does"
            (is (=? {:status :success :outcome {:kind "pulled" :count 1}} (remote-sync.tu/pull! url v1)))
            (is (not (t2/exists? :model/Action :id id)))))))))

(deftest removed-service-file-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (let [id            (:id (http-actions.tu/load-request-discount!))
              {v1 :version} (remote-sync.tu/push! url nil)
              service-path  (remote-sync.tu/entity-path! url "main" {:entity_id http-actions.tu/crm-service-eid})]
          (remote-sync.tu/commit! url "main" {service-path nil})
          (testing "a pull of a branch that removed a service's file while its actions stay deletes the service"
            (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
            (is (not (t2/exists? :model/HttpService :entity_id http-actions.tu/crm-service-eid))))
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
        (http-actions.tu/load-request-discount!)
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              service-path  (remote-sync.tu/entity-path! url "main" {:entity_id http-actions.tu/crm-service-eid})
              content       (some->> service-path (remote-sync.tu/read-file! url "main"))]
          (testing "a push writes the service of an HTTP action to its file in the services folder"
            (is (= "services/crm.yaml" service-path)))
          (testing "a pull of a change to the file changes the service"
            (remote-sync.tu/commit! url "main" {service-path (str/replace content "name: CRM" "name: CRM\ndescription: Changed elsewhere")})
            (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
            (is (= "Changed elsewhere"
                   (t2/select-one-fn :description :model/HttpService :entity_id http-actions.tu/crm-service-eid)))))))))
