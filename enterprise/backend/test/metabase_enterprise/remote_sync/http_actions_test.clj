(ns metabase-enterprise.remote-sync.http-actions-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.content :as content]
   [metabase-enterprise.remote-sync.tasks :as tasks]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private fixture-yaml
  "The text of `actions/request_discount.yaml` of the test backend, an HTTP action as git holds it."
  (delay (slurp (io/resource "http_actions/request_discount.yaml"))))

(def ^:private path
  "The path of the file of the HTTP action of [[fixture-yaml]]."
  "actions/requestdiscount.yaml")

(defn- create-action!
  "Creates the HTTP action of [[fixture-yaml]], returning its id."
  []
  (:id (first (serialization/load :model/Action [(yaml/parse-string @fixture-yaml)]))))

(deftest remote-sync-change-list-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action]
        (let [id (create-action!)]
          (testing "a new HTTP action is a change to its file in the top-level actions folder"
            (let [changes (filter (comp #{[:model/Action "2cfpNUk0Pb5sItOz4jVAg"]} :key)
                                  (remote-sync.tu/local-changes! url nil))]
              (is (=? [{:status "create"}] changes))
              (is (= [path] (serialization/entity-file-paths (serialization/file-namer)
                                                             (mapv (comp content/entity :doc) changes))))))
          (testing "the change list shows it with no model and no collection, so in the actions section"
            (let [items (filter (comp #{["action" id]} (juxt :model :id))
                                (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")))]
              (is (=? [{:id id :name "requestDiscount" :sync_status "create" :data {:id id :type "http_action"}}]
                      items))
              (is (= [nil nil] ((juxt :model :collection) (:data (first items))))))))))))

(deftest archived-not-synced-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action]
        (let [id            (create-action!)
              {v1 :version} (remote-sync.tu/push! url nil)]
          (testing "a push writes the HTTP action to its file"
            (is (contains? (remote-sync.tu/files! url "main") path)))
          (mt/user-http-request :crowberto :put 200 (str "action/" id) {:archived true})
          (let [{v2 :version :as result} (remote-sync.tu/push! url v1)]
            (testing "the push after it is archived removes its file"
              (is (=? {:status :success :outcome {:kind "pushed"}} result))
              (is (not (contains? (remote-sync.tu/files! url "main") path))))
            (mt/user-http-request :crowberto :put 200 (str "action/" id) {:archived false})
            (testing "the push after it is restored writes its file back"
              (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
              (is (contains? (remote-sync.tu/files! url "main") path)))))))))

(deftest removed-file-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action]
        (let [id            (create-action!)
              {v1 :version} (remote-sync.tu/push! url nil)]
          (remote-sync.tu/commit! url "main" {path nil})
          (testing "a pull of a branch that removed an HTTP action's file deletes the action, as another instance does"
            (is (=? {:status :success :outcome {:kind "pulled" :count 1}} (remote-sync.tu/pull! url v1)))
            (is (not (t2/exists? :model/Action :id id)))))))))

(deftest unknown-key-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Action]
        (remote-sync.tu/commit! url "main" {path (str/replace @fixture-yaml
                                                              "    sign_identity: true\n"
                                                              "    sign_identity: true\n    retries: 3\n")})
        (testing "a pull of an HTTP action file with a key its definition doesn't have fails, naming the file"
          (let [e (try (remote-sync.tu/pull! url nil) nil (catch Exception e e))]
            (is (some? e))
            (is (str/includes? (tasks/error-message e) path))
            (is (str/includes? (tasks/error-message e) "{:retries \"disallowed key\"}"))))
        (is (not (t2/exists? :model/Action :entity_id "2cfpNUk0Pb5sItOz4jVAg")))))))
