(ns metabase-enterprise.http-actions.serialization-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(defn- fixture
  "The entity of the file `file-name` in the `actions/` folder of the test backend, an HTTP action as git holds it,
  `request_discount.yaml` by default."
  ([]
   (fixture "request_discount.yaml"))
  ([file-name]
   (yaml/parse-string (slurp (io/resource (str "http_actions/" file-name))))))

(def ^:private fixtures
  "The file name, definition key and entity id of an HTTP action of each type in the test backend."
  [["request_discount.yaml" :http_action "2cfpNUk0Pb5sItOz4jVAg"]
   ["file_bug_report.yaml" :http_action_provider "j6IrggZQ45BQ5XHii-ugP"]])

(defn- import!
  "Imports the Action `entity` into the app DB, returning its row."
  [entity]
  (t2/select-one :model/Action :id (:id (first (serialization/load :model/Action [entity])))))

(defn- export
  "The entity the Action with `id` exports to."
  [id]
  (u/rfirst (serialization/export :model/Action (t2/select :model/Action :id id))))

(deftest export-shape-test
  (mt/with-model-cleanup [:model/Action]
    (doseq [[file-name k] fixtures
            :let [entity   (fixture file-name)
                  exported (export (:id (import! entity)))]]
      (testing (str file-name ": an HTTP action exports its name, description, entity id, type and definition, and "
                    "nothing else")
        (is (= #{:name :description :entity_id :type k :serdes/meta} (set (keys exported))))
        (is (= (get entity k) (get exported k)))))))

(deftest creator-not-exported-test
  (mt/with-model-cleanup [:model/Action]
    (let [{:keys [id]} (import! (fixture))]
      (t2/update! :model/Action :id id {:creator_id (mt/user->id :crowberto)})
      (testing "an HTTP action created by a user exports without its creator"
        (is (not (contains? (export id) :creator_id))))
      (testing "an HTTP action file without a creator imports with none"
        (import! (fixture))
        (is (nil? (t2/select-one-fn :creator_id :model/Action :id id)))))))

(deftest cache-invalidated-at-not-serialized-test
  (mt/with-model-cleanup [:model/Action]
    (let [{:keys [id]} (import! (fixture))
          cleared      (t/offset-date-time "2026-12-01T10:00:00Z")
          cleared-at   #(some-> (t2/select-one-fn :cache_invalidated_at :model/Action :id id) t/instant)]
      (t2/update! :model/Action :id id {:cache_invalidated_at cleared})
      (testing "an HTTP action whose cache was cleared exports without the time"
        (is (not (contains? (export id) :cache_invalidated_at))))
      (testing "an import leaves the time as it was"
        (import! (fixture))
        (is (= (t/instant cleared) (cleared-at)))))))

(deftest creator-import-test
  ;; Read before the cleanup starts: test users created inside it would be deleted with it.
  (let [rasta-id (mt/user->id :rasta)]
    (mt/with-model-cleanup [:model/Action :model/User]
      (testing "the creator in an HTTP action file is ignored: no user is looked up or created, and the action has none"
        (let [{:keys [id]} (import! (assoc (fixture) :creator_id "nobody@example.com"))]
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

(deftest storage-path-test
  (mt/with-model-cleanup [:model/Action]
    (doseq [[file-name _ eid] fixtures
            :let [entity (fixture file-name)]]
      (testing (str file-name ": an HTTP action is stored in the top-level actions folder, named after its name")
        (is (= [[{:label "actions"} {:label (:name entity) :key eid}]]
               (serialization/batch-storage-paths [(export (:id (import! entity)))])))))))

(deftest import-without-feature-test
  (testing "without the data apps feature, an HTTP action imports and exports as it is, and the API refuses it"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Action]
        (doseq [[file-name k eid] fixtures
                :let [entity       (fixture file-name)
                      {:keys [id]} (import! entity)]]
          (testing file-name
            (is (=? {:name (:name entity) :type (keyword (:type entity)) :entity_id eid k (get entity k)}
                    (t2/select-one :model/Action :id id)))
            (is (= (dissoc entity :serdes/meta)
                   (dissoc (yaml/parse-string (yaml/generate-string (export id))) :serdes/meta)))
            (mt/assert-has-premium-feature-error
             "HTTP actions"
             (mt/user-http-request :crowberto :get 402 (str "action/" id)))))))))

(deftest import-round-trip-test
  (mt/with-model-cleanup [:model/Action]
    (let [{:keys [id] :as imported} (import! (fixture))
          exported                  (export id)]
      (testing "importing what an HTTP action exports leaves it as it is"
        (is (= imported (import! exported)))
        (is (= exported (export id))))))
  (testing "failure conditions round-trip"
    (mt/with-model-cleanup [:model/Action]
      (let [conditions   [{:path "ok" :equals false}
                          {:path "a" :equals {:b 1}}
                          {:path "data" :absent true}
                          {:path "errors"}]
            {:keys [id]} (import! (assoc-in (fixture) [:http_action :response :failure_when] conditions))
            exported     (export id)]
        (is (= conditions (get-in exported [:http_action :response :failure_when])))
        (is (= exported (export (:id (import! exported))))))))
  (testing "a cache round-trips, an action's own and a template action's"
    (mt/with-model-cleanup [:model/Action]
      (doseq [[entity path] [[(-> (fixture)
                                  (update-in [:http_action :request :headers] dissoc :X-Idempotency-Key)
                                  (assoc-in [:http_action :response :cache] {:ttl_seconds 300}))
                              [:http_action :response :cache]]
                             [(assoc-in (fixture "file_bug_report.yaml") [:http_action_provider :cache] false)
                              [:http_action_provider :cache]]]
              :let [exported (export (:id (import! entity)))]]
        (testing (pr-str path)
          (is (= (get-in entity path) (get-in exported path)))
          (is (= exported (export (:id (import! exported)))))))))
  (testing "a graphql body round-trips, its query as written, through the YAML text too"
    (mt/with-model-cleanup [:model/Action]
      (let [body         {:type      "graphql"
                          :query     "query Deal($id: ID!) {\n  # don't \\{{ escape\n  deal(id: $id) {note(d: \"{{ x\")}}}"
                          :variables {:id "{{params.deal_id}}" :opts {:full true}}}
            {:keys [id]} (import! (assoc-in (fixture) [:http_action :request :body] body))
            exported     (export id)]
        (is (= body (get-in exported [:http_action :request :body])))
        (is (= body (get-in (serialization/parse-entity-yaml (serialization/entity-yaml exported))
                            [:http_action :request :body])))
        (is (= exported (export (:id (import! exported)))))))))
