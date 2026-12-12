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

(use-fixtures :each (fn [thunk] (http-actions.tu/with-crm-service (http-actions.tu/with-app (thunk)))))

(defn- import!
  "Imports the Action `entity` into the app DB, in the collection of [[http-actions.tu/*app*]] when it names none,
  returning its row."
  [entity]
  (let [entity (cond-> entity (not (contains? entity :collection_id)) http-actions.tu/in-app-collection)]
    (t2/select-one :model/Action :id (:id (first (serialization/load :model/Action [entity]))))))

(defn- export
  "The entity the Action with `id` exports to."
  [id]
  (u/rfirst (serialization/export :model/Action (t2/select :model/Action :id id))))

(deftest export-test
  (mt/with-model-cleanup [:model/Action]
    (let [entity         (http-actions.tu/request-discount-entity)
          exported       (export (:id (import! entity)))
          app-collection (t2/select-one :model/Collection :id (:resource_collection_id http-actions.tu/*app*))]
      (testing "an HTTP action exports its name, description, entity id, type, collection and definition, and nothing
               else"
        (is (= #{:name :description :entity_id :type :collection_id :http_action :serdes/meta} (set (keys exported))))
        (is (= (:http_action entity) (:http_action exported))))
      (testing "it is stored in its app's collection"
        (is (= [[{:label "collections"} {:label "data_apps"}
                 {:label (:name app-collection) :key (:entity_id app-collection)}
                 {:label (:name entity) :key (:entity_id entity)}]]
               (serialization/batch-storage-paths [exported])))))))

(deftest creator-not-exported-test
  (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
    (let [{:keys [id]} (import! (http-actions.tu/request-discount-entity))]
      (t2/update! :model/Action :id id {:creator_id (mt/user->id :crowberto)})
      (testing "an HTTP action created by a user exports without its creator"
        (is (not (contains? (export id) :creator_id)))))))

(deftest cache-invalidated-at-not-serialized-test
  (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
    (let [{:keys [id]} (import! (http-actions.tu/request-discount-entity))
          cleared      (t/offset-date-time "2026-12-01T10:00:00Z")
          cleared-at   #(some-> (t2/select-one-fn :cache_invalidated_at :model/Action :id id) t/instant)]
      (t2/update! :model/Action :id id {:cache_invalidated_at cleared})
      (testing "an HTTP action whose cache was cleared exports without the time"
        (is (not (contains? (export id) :cache_invalidated_at))))
      (testing "an import leaves the time as it was"
        (import! (http-actions.tu/request-discount-entity))
        (is (= (t/instant cleared) (cleared-at)))))))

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
  (testing "without the data apps feature, an HTTP action imports and exports as it is, and the API refuses it"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Action]
        (let [entity       (http-actions.tu/in-app-collection (http-actions.tu/request-discount-entity))
              {:keys [id]} (import! entity)]
          (is (=? {:name        (:name entity)
                   :type        :http_action
                   :entity_id   (:entity_id entity)
                   :http_action (:http_action entity)}
                  (t2/select-one :model/Action :id id)))
          (is (= (dissoc entity :serdes/meta)
                 (dissoc (yaml/parse-string (yaml/generate-string (export id))) :serdes/meta)))
          (mt/assert-has-premium-feature-error
           "HTTP actions"
           (mt/user-http-request :crowberto :get 402 (str "action/" id))))))))

(deftest import-round-trip-test
  (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
    (let [{:keys [id] :as imported} (import! (http-actions.tu/request-discount-entity))
          exported                  (export id)]
      (testing "importing what an HTTP action exports leaves it as it is"
        (is (= imported (import! exported)))
        (is (= exported (export id))))))
  (testing "failure conditions round-trip"
    (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
      (let [conditions   [{:path "ok" :equals false}
                          {:path "a" :equals {:b 1}}
                          {:path "data" :absent true}
                          {:path "errors"}]
            {:keys [id]} (import! (assoc-in (http-actions.tu/request-discount-entity)
                                            [:http_action :response :failure_when] conditions))
            exported     (export id)]
        (is (= conditions (get-in exported [:http_action :response :failure_when])))
        (is (= exported (export (:id (import! exported))))))))
  (testing "a graphql body round-trips, its query as written, through the YAML text too"
    (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
      (let [body         {:type      "graphql"
                          :query     "query Deal($id: ID!) {\n  # don't \\{{ escape\n  deal(id: $id) {note(d: \"{{ x\")}}}"
                          :variables {:id "{{params.deal_id}}" :opts {:full true}}}
            {:keys [id]} (import! (assoc-in (http-actions.tu/request-discount-entity) [:http_action :request :body]
                                            body))
            exported     (export id)]
        (is (= body (get-in exported [:http_action :request :body])))
        (is (= body (get-in (serialization/parse-entity-yaml (serialization/entity-yaml exported))
                            [:http_action :request :body])))
        (is (= exported (export (:id (import! exported)))))))))

(defn- export-service
  "The entity the HttpService with the entity id `entity-id` exports to."
  [entity-id]
  (u/rfirst (serialization/export :model/HttpService (t2/select :model/HttpService :entity_id entity-id))))

(deftest service-export-test
  (let [exported (export-service http-actions.tu/crm-service-eid)]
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
        (let [exported (export-service "roundtripservicehttp1")]
          (serialization/load :model/HttpService [exported])
          (is (= exported (export-service "roundtripservicehttp1"))))))))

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
