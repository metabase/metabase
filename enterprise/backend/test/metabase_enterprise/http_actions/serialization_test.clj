(ns metabase-enterprise.http-actions.serialization-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(use-fixtures :each (fn [thunk] (http-actions.tu/with-crm-service (thunk))))

(defn- import!
  "Imports the Action `entity` into the app DB, returning its row."
  [entity]
  (t2/select-one :model/Action :id (:id (first (serialization/load :model/Action [entity])))))

(defn- export
  "The entity the row of `model` whose column `k` is `v` exports to."
  [model k v]
  (u/rfirst (serialization/export model (t2/select model k v))))

(deftest export-test
  (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
    (let [entity       (http-actions.tu/request-discount-entity)
          {:keys [id]} (import! entity)
          _            (t2/update! :model/Action :id id {:creator_id           (mt/user->id :crowberto)
                                                         :cache_invalidated_at (t/offset-date-time)})
          exported     (export :model/Action :id id)]
      (testing "an HTTP action at the data actions root exports its name, description, entity id, type and definition,
               and nothing else, not its creator or when its cache was cleared"
        (is (= #{:name :description :entity_id :type :http_action :serdes/meta} (set (keys exported))))
        (is (= (:http_action entity) (:http_action exported))))
      (testing "an HTTP action at the data actions root is stored in the data_actions folder"
        (is (= [[{:label "collections"} {:label "data_actions"} {:label (:name entity) :key (:entity_id entity)}]]
               (serialization/batch-storage-paths [exported])))))))

(deftest export-in-folder-test
  (mt/with-temp [:model/Collection {folder-id :id folder-eid :entity_id} {:namespace "data-actions" :name "Discounts"}]
    (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
      (let [entity       (assoc (http-actions.tu/request-discount-entity) :collection_id folder-eid)
            {:keys [id]} (import! entity)
            exported     (export :model/Action :id id)]
        (testing "an HTTP action in a data actions folder exports its folder"
          (is (= folder-eid (:collection_id exported)))
          (is (= folder-id (t2/select-one-fn :collection_id :model/Action :id id))))
        (testing "and is stored in its folder's directory"
          (is (= [[{:label "collections"} {:label "data_actions"} {:label "Discounts" :key folder-eid}
                   {:label (:name entity) :key (:entity_id entity)}]]
                 (serialization/batch-storage-paths [exported]))))))))

(deftest cache-invalidated-at-not-serialized-test
  (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
    (let [{:keys [id]} (import! (http-actions.tu/request-discount-entity))
          cleared      (t/offset-date-time "2026-12-01T10:00:00Z")]
      (t2/update! :model/Action :id id {:cache_invalidated_at cleared})
      (testing "an import leaves the time the action's cache was cleared as it was"
        (import! (http-actions.tu/request-discount-entity))
        (is (= (t/instant cleared) (t/instant (t2/select-one-fn :cache_invalidated_at :model/Action :id id))))))))

(deftest creator-import-test
  ;; Read before the cleanup starts: test users created inside it would be deleted with it.
  (let [rasta-id (mt/user->id :rasta)]
    (mt/with-model-cleanup [:model/Action :model/User :model/HttpRequestSecret :model/HttpRequestVariable]
      (testing "the creator in an HTTP action file is ignored: no user is looked up or created, and the action has none"
        (let [{:keys [id]} (import! (assoc (http-actions.tu/request-discount-entity)
                                           :creator_id "nobody@example.com"))]
          (is (nil? (t2/select-one-fn :creator_id :model/Action :id id)))
          (is (not (t2/exists? :model/User :email "nobody@example.com")))))
      (testing "the file of another type of action imports its creator"
        (let [{:keys [id]} (import! {:serdes/meta [{:model "Action"}]
                                     :name        "Table action"
                                     :type        "implicit"
                                     :entity_id   "kkkkkkkkkkkkkkkkkkkkk"
                                     :creator_id  "rasta@metabase.com"
                                     :implicit    [{:kind "row/create" :table_id [(:name (mt/db)) "PUBLIC" "VENUES"]}]})]
          (is (= rasta-id (t2/select-one-fn :creator_id :model/Action :id id))))))))

(deftest import-without-feature-test
  (testing "without the data apps feature, an HTTP action imports and exports as it is"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (let [entity       (http-actions.tu/request-discount-entity)
              {:keys [id]} (import! entity)]
          (is (=? {:name        (:name entity)
                   :type        :http_action
                   :entity_id   (:entity_id entity)
                   :http_action (:http_action entity)}
                  (t2/select-one :model/Action :id id)))
          (is (= (dissoc entity :serdes/meta)
                 (dissoc (yaml/parse-string (yaml/generate-string (export :model/Action :id id))) :serdes/meta))))))))

(deftest import-round-trip-test
  (doseq [[description f]
          [["the fixture" identity]
           ["failure conditions"
            #(assoc-in % [:http_action :response :failure_when]
                       [{:path "ok" :equals false} {:path "a" :equals {:b 1}} {:path "data" :absent true} {:path "errors"}])]
           ["a graphql body, its query as written"
            #(assoc-in % [:http_action :request :body]
                       {:type      "graphql"
                        :query     "query Deal($id: ID!) {\n  # don't \\{{ escape\n  deal(id: $id) {note(d: \"{{ x\")}}}"
                        :variables {:id "{{params.deal_id}}" :opts {:full true}}})]]]
    (testing (str description ": importing what an HTTP action exports, through its YAML text, leaves it as it is")
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (let [entity                    (f (http-actions.tu/request-discount-entity))
              {:keys [id] :as imported} (import! entity)
              exported                  (export :model/Action :id id)]
          (is (= (:http_action entity)
                 (:http_action (serialization/parse-entity-yaml (serialization/entity-yaml exported)))))
          (is (= imported (import! exported))))))))

(deftest service-export-test
  (let [exported (export :model/HttpService :entity_id http-actions.tu/crm-service-eid)]
    (testing "a service exports its name, entity id and definition, as git holds it"
      (is (= (yaml/parse-string @http-actions.tu/crm-service-yaml)
             (update (yaml/parse-string (yaml/generate-string exported)) :serdes/meta (partial mapv #(select-keys % [:model]))))))
    (testing "it is stored in the services folder by its name"
      (is (= [[{:label "services"} {:label "CRM" :key http-actions.tu/crm-service-eid}]]
             (serialization/batch-storage-paths [exported]))))))

(deftest service-import-round-trip-test
  (mt/with-model-cleanup [:model/HttpService]
    (let [entity (assoc (yaml/parse-string @http-actions.tu/crm-service-yaml)
                        :entity_id "roundtripservicehttp1" :name "Round trip" :creator_id "nobody@example.com")
          {:keys [id]} (first (serialization/load :model/HttpService [entity]))]
      (testing "an imported service has its definition, and a creator its file names is ignored"
        (is (=? (dissoc entity :serdes/meta :creator_id) (t2/select-one :model/HttpService :id id))))
      (testing "importing what it exports leaves it as it is"
        (let [exported (export :model/HttpService :entity_id "roundtripservicehttp1")]
          (serialization/load :model/HttpService [exported])
          (is (= exported (export :model/HttpService :entity_id "roundtripservicehttp1"))))))))

(deftest service-unknown-keys-import-test
  (mt/with-model-cleanup [:model/HttpService]
    (testing "an import drops the keys a service file holds that its definition doesn't declare, at any depth"
      (let [entity       (-> (yaml/parse-string @http-actions.tu/crm-service-yaml)
                             (assoc :entity_id "unknownkeysservice001" :name "Unknown keys" :colour "blue")
                             (assoc-in [:request :retries] 3)
                             (assoc-in [:secrets 0 :rotation] "monthly"))
            {:keys [id]} (first (serialization/load :model/HttpService [entity]))]
        (is (= (select-keys http-actions.tu/crm-service [:secrets :variables :request])
               (t2/select-one [:model/HttpService :secrets :variables :request] :id id)))))))
