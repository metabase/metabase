(ns metabase-enterprise.http-request.models-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.models :as models]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.test :as mt]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [toucan2.core :as t2]))

(def ^:private service-eid
  "The entity id of the service the secrets and env values of these tests belong to."
  "crmservice00000000001")

(defn- secret-row
  [secret-name]
  {:service_entity_id service-eid :name secret-name :value "token-123" :allowed_hosts ["https://api.example.com"]})

(defn- env-row
  [env-name value]
  {:service_entity_id service-eid :name env-name :value value})

(defn- service-row
  [service-name]
  {:name service-name :request {:url "https://api.example.com"}})

(defn- raw-value
  "The `value` column of the HttpRequestSecret with `id`, read past the model's transforms."
  [id]
  (t2/select-one-fn :value (t2/table-name :model/HttpRequestSecret) :id id))

(deftest secret-encrypted-test
  ;; Isolated app DB, set up under the key: the shared test DB holds values that the key cannot decrypt.
  (mt/with-temp-empty-app-db [_conn :h2]
    (encryption-test/with-secret-key "secret-key-for-http-request-secrets"
      (mdb/setup-db! :create-sample-content? false)
      (let [[{:keys [id]}] (models/create-http-request-secrets! [(secret-row "crm_api_token")])]
        (testing "the stored value is not the plaintext"
          (is (not= "token-123" (raw-value id)))
          (is (encryption/decryptable-string? (raw-value id))))
        (testing "the sender reads the plaintext"
          (is (= {"crm_api_token" {:value "token-123" :allowed_hosts ["https://api.example.com"]}}
                 (http-request/secret-values service-eid ["crm_api_token"]))))))))

(deftest secret-stored-before-a-key-is-encrypted-test
  ;; Isolated app DB: an encryption key is set, so nothing here may touch the shared test DB.
  (mt/with-temp-empty-app-db [_conn :h2]
    (mdb/setup-db! :create-sample-content? false)
    (let [[{:keys [id]}] (encryption-test/with-secret-key nil
                           (models/create-http-request-secrets! [(secret-row "crm_api_token")]))]
      (is (= "token-123" (raw-value id)))
      (encryption-test/with-secret-key "secret-key-for-http-request-secrets"
        (testing "the startup heal encrypts a value stored before the key was set"
          (mdb/encrypt-plaintext-columns!)
          (is (encryption/decryptable-string? (raw-value id)))
          (is (= "token-123" (get-in (http-request/secret-values service-eid ["crm_api_token"])
                                     ["crm_api_token" :value]))))))))

(deftest default-select-has-no-value-test
  (mt/with-temp [:model/HttpRequestSecret {id :id} (secret-row "crm_api_token")]
    (is (=? {:name "crm_api_token" :allowed_hosts ["https://api.example.com"]}
            (t2/select-one :model/HttpRequestSecret :id id)))
    (is (not (contains? (t2/select-one :model/HttpRequestSecret :id id) :value)))))

(deftest exact-names-test
  (mt/with-temp [:model/HttpRequestSecret _ (secret-row "crm_api_token")
                 :model/HttpRequestSecret _ (assoc (secret-row "other_token") :value "token-456")
                 :model/HttpRequestEnv    _ (env-row "crm_base_url" "https://crm.example.com")
                 :model/HttpRequestEnv    _ (env-row "other_url" "https://other.example.com")]
    (testing "only the names asked for, exactly"
      (doseq [[f names expected]
              [[http-request/secret-values ["crm_api_token" "CRM_API_TOKEN" "missing_token"]
                {"crm_api_token" {:value "token-123" :allowed_hosts ["https://api.example.com"]}}]
               [http-request/secret-values [] {}]
               [http-request/env-values #{"crm_base_url" "CRM_BASE_URL" "missing_url"}
                {"crm_base_url" "https://crm.example.com"}]
               [http-request/env-values [] {}]]]
        (testing [f names]
          (is (= expected (f service-eid names))))))))

(def ^:private other-eid
  "The entity id of a second service."
  "otherservice000000001")

(deftest ids-by-name-test
  (mt/with-temp [:model/HttpRequestSecret {secret-id :id} (secret-row "crm_api_token")
                 :model/HttpRequestSecret {other-id :id}  (assoc (secret-row "crm_api_token") :service_entity_id other-eid)
                 :model/HttpRequestEnv    {env-id :id}    (env-row "crm_base_url" "https://crm.example.com")]
    (testing "the id of each row named exactly one of the names of its service, by service and name, for each kind"
      (is (= {:secrets {[service-eid "crm_api_token"] secret-id}}
             (http-request/ids-by-name {service-eid {:secrets ["crm_api_token" "CRM_API_TOKEN" "missing_token"]}})))
      (is (= {:secrets {[service-eid "crm_api_token"] secret-id [other-eid "crm_api_token"] other-id}
              :env     {[service-eid "crm_base_url"] env-id}}
             (http-request/ids-by-name {service-eid {:secrets #{"crm_api_token"} :env ["crm_base_url"]}
                                        other-eid   {:secrets ["crm_api_token"] :env ["crm_base_url"]}}))))
    (testing "no statement for no names"
      (is (= {:secrets {} :env {}} (http-request/ids-by-name {service-eid {:secrets [] :env []}})))
      (is (zero? (events.tu/statement-count! #(http-request/ids-by-name {service-eid {:secrets [] :env []}})))))))

(deftest same-name-in-two-services-test
  (mt/with-temp [:model/HttpRequestSecret _ (assoc (secret-row "api_token") :value "a")
                 :model/HttpRequestSecret _ (assoc (secret-row "api_token") :value "b" :service_entity_id other-eid)
                 :model/HttpRequestEnv    _ (env-row "api_url" "https://a.example")
                 :model/HttpRequestEnv    _ (assoc (env-row "api_url" "https://b.example") :service_entity_id other-eid)]
    (testing "each service reads its own value of a name"
      (is (= {"api_token" {:value "a" :allowed_hosts ["https://api.example.com"]}}
             (http-request/secret-values service-eid ["api_token"])))
      (is (= {"api_token" {:value "b" :allowed_hosts ["https://api.example.com"]}}
             (http-request/secret-values other-eid ["api_token"])))
      (is (= {"api_url" "https://b.example"} (http-request/env-values other-eid ["api_url"]))))))

(deftest name-unique-per-service-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestEnv]
    (let [[{secret-id :id}] (models/create-http-request-secrets! [(secret-row "api_token")])]
      (testing "a name another secret of the service has, ignoring case, is refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A secret named API_TOKEN already exists\."
                              (models/create-http-request-secrets! [(secret-row "API_TOKEN")]))))
      (testing "another service may use it"
        (let [[{other-id :id}] (models/create-http-request-secrets! [(assoc (secret-row "API_TOKEN")
                                                                            :service_entity_id other-eid)])]
          (testing "and a rename checks the names of the row's own service"
            (models/update-http-request-secrets! [{:id other-id :name "api_token"}])
            (is (= "api_token" (t2/select-one-fn :name :model/HttpRequestSecret :id other-id)))
            (let [[{renamed-id :id}] (models/create-http-request-secrets! [(secret-row "other_token")])]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A secret named Api_Token already exists\."
                                    (models/update-http-request-secrets! [{:id renamed-id :name "Api_Token"}])))
              (is (some? secret-id))))))
      (testing "env values too"
        (models/create-http-request-envs! [(env-row "api_url" "https://a.example")])
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"An env value named API_URL already exists\."
                              (models/create-http-request-envs! [(env-row "API_URL" "https://b.example")])))
        (is (=? [{:id pos-int?}]
                (models/create-http-request-envs! [(assoc (env-row "API_URL" "https://b.example")
                                                          :service_entity_id other-eid)])))))))

(deftest allowed-hosts-normalized-test
  (testing "the hosts are kept lower-cased, each once, in order, on create and on update"
    (mt/with-model-cleanup [:model/HttpRequestSecret]
      (let [hosts          ["HTTPS://New.Example.com" "https://new.example.com" "http://Localhost:8080"]
            normalized     ["https://new.example.com" "http://localhost:8080"]
            stored         #(t2/select-one-fn :allowed_hosts :model/HttpRequestSecret :id %)
            [{:keys [id]}] (models/create-http-request-secrets! [(assoc (secret-row "crm_api_token")
                                                                        :allowed_hosts hosts)])]
        (is (= normalized (stored id)))
        (models/update-http-request-secrets! [{:id id :value "token-456" :allowed_hosts ["https://other.example.com"]}])
        (models/update-http-request-secrets! [{:id id :value "token-789" :allowed_hosts hosts}])
        (is (= normalized (stored id)))))))

(deftest names-unique-ignoring-case-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestEnv]
    (let [[{secret-id :id}] (models/create-http-request-secrets! [(secret-row "crm_api_token")])
          [{env-id :id}]    (models/create-http-request-envs! [(env-row "crm_base_url" "https://crm.example.com")])]
      (testing "two rows of one call with the same name are refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A secret named other_token already exists\."
                              (models/create-http-request-secrets! [(secret-row "other_token")
                                                                    (secret-row "OTHER_TOKEN")]))))
      (testing "a row keeps its own name in another case"
        (models/update-http-request-secrets! [{:id secret-id :name "CRM_API_TOKEN"}])
        (models/update-http-request-envs! [{:id env-id :name "CRM_BASE_URL"}])
        (is (= "CRM_API_TOKEN" (t2/select-one-fn :name :model/HttpRequestSecret :id secret-id)))
        (is (= "CRM_BASE_URL" (t2/select-one-fn :name :model/HttpRequestEnv :id env-id)))))))

(deftest create-update-delete-service-test
  (mt/with-model-cleanup [:model/HttpService]
    (let [[{:keys [id entity_id]}] (models/create-http-services! [(assoc (service-row "Linear") :description "Issues")])
          stored                   #(t2/select-one :model/HttpService :id id)]
      (testing "a created service has an entity id and its columns"
        (is (=? {:entity_id   entity_id
                 :name        "Linear"
                 :description "Issues"
                 :request     {:url "https://api.example.com"}}
                (stored))))
      (testing "an update writes its columns and moves updated_at"
        (t2/update! (t2/table-name :model/HttpService) :id id {:updated_at #t "2020-01-01T00:00:00Z"})
        (models/update-http-services! [{:id id :request {:url "https://api.linear.app/graphql"}}])
        (is (=? {:request {:url "https://api.linear.app/graphql"}} (stored)))
        (is (t/after? (t/offset-date-time (:updated_at (stored))) (t/offset-date-time 2020 1 2))))
      (testing "a definition with problems is refused, each problem by its path"
        (is (=? {:status-code 400 :errors {:request.url #".*no query or fragment.*"}}
                (try
                  (models/update-http-services! [{:id id :request {:url "https://api.example.com/x?v=1"}}])
                  (catch clojure.lang.ExceptionInfo e (ex-data e))))))
      (testing "a deleted service is gone"
        (models/delete-http-services! [id])
        (is (nil? (stored)))))))

(deftest service-name-unique-ignoring-case-test
  (mt/with-model-cleanup [:model/HttpService]
    (let [[{:keys [id]}] (models/create-http-services! [(service-row "Linear")])]
      (testing "a second service named the same, ignoring case, is refused"
        (is (=? {:status-code 400 :errors {:name "A service named linear already exists."}}
                (try
                  (models/create-http-services! [(service-row "linear")])
                  (catch clojure.lang.ExceptionInfo e (ex-data e))))))
      (testing "a service keeps its own name in another case"
        (models/update-http-services! [{:id id :name "LINEAR"}])
        (is (= "LINEAR" (t2/select-one-fn :name :model/HttpService :id id))))
      (testing "two new services named the same, ignoring case, are refused, and neither is stored"
        (is (=? {:status-code 400 :errors {:name "A service named Jira already exists."}}
                (try
                  (models/create-http-services! [(service-row "Jira") (service-row "JIRA")])
                  (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        (is (not (t2/exists? :model/HttpService {:where [:= [:lower :name] "jira"]}))))
      (testing "two services can swap their names in one write, as a pull does"
        (let [[{other-id :id}] (models/create-http-services! [(service-row "Slack")])]
          (models/update-http-services! [{:id id :name "Slack"} {:id other-id :name "LINEAR"}])
          (is (= {id "Slack" other-id "LINEAR"}
                 (t2/select-pk->fn :name :model/HttpService :id [:in [id other-id]]))))))))

(deftest delete-service-keeps-shared-values-test
  (testing "a service's secrets and env values go once no worktree has the service"
    (mt/with-model-cleanup [:model/HttpService :model/HttpRequestSecret :model/HttpRequestEnv]
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
        (let [[{:keys [id entity_id]}] (models/create-http-services! [(service-row "Linear")])
              [{other-id :id}]         (mdb/with-worktree-scope worktree-id
                                         (models/create-http-services! [(assoc (service-row "Linear")
                                                                               :entity_id entity_id)]))
              [{secret-id :id}]        (models/create-http-request-secrets! [(assoc (secret-row "api_key")
                                                                                    :service_entity_id entity_id)])
              [{env-id :id}]           (models/create-http-request-envs! [(assoc (env-row "api_url" "https://a.example")
                                                                                 :service_entity_id entity_id)])
              [{kept-id :id}]          (models/create-http-request-secrets! [(secret-row "other_key")])
              values?                  #(and (t2/exists? :model/HttpRequestSecret :id secret-id)
                                             (t2/exists? :model/HttpRequestEnv :id env-id))]
          (mdb/with-worktree-scope worktree-id
            (models/delete-http-services! [other-id]))
          (testing "another worktree still has the service"
            (is (values?)))
          (models/delete-http-services! [id])
          (testing "no worktree has it"
            (is (not (t2/exists? :model/HttpRequestSecret :id secret-id)))
            (is (not (t2/exists? :model/HttpRequestEnv :id env-id))))
          (testing "another service's secret stays"
            (is (t2/exists? :model/HttpRequestSecret :id kept-id))))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestEnv :model/HttpService]
    (doseq [[model create! update! delete! row change]
            [[:model/HttpRequestSecret
              models/create-http-request-secrets! models/update-http-request-secrets! models/delete-http-request-secrets!
              #(secret-row (mt/random-name)) {:value "same"}]
             [:model/HttpRequestEnv
              models/create-http-request-envs! models/update-http-request-envs! models/delete-http-request-envs!
              #(env-row (mt/random-name) "https://crm.example.com") {:value "same"}]
             [:model/HttpService
              models/create-http-services! models/update-http-services! models/delete-http-services!
              #(service-row (mt/random-name)) {:description "same"}]]]
      (testing model
        (let [rows        #(vec (repeatedly % row))
              created     #(mapv :id (create! (rows %)))
              update-ids! (fn [ids] (update! (mapv #(assoc change :id %) ids)))]
          (testing "creating rows"
            (let [measure (fn [n] (let [rows (rows n)] (events.tu/statement-count! #(create! rows))))]
              (measure 1)
              (is (= (measure 2) (measure 6)))))
          (testing "updating rows, some already holding the new value"
            (let [measure (fn [n]
                            (let [ids (created n)]
                              (update-ids! (take-nth 2 ids))
                              (events.tu/statement-count! #(update-ids! ids))))]
              (measure 1)
              (is (= (measure 2) (measure 6)))))
          (testing "deleting rows"
            (let [measure (fn [n] (let [ids (created n)] (events.tu/statement-count! #(delete! ids))))]
              (measure 1)
              (is (= (measure 2) (measure 6))))))))))
