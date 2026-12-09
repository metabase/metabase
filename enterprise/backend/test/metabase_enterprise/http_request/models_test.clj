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
   [toucan2.core :as t2])
  (:import
   (clojure.lang MultiFn)))

(set! *warn-on-reflection* true)

(def ^:private service-eid
  "The entity id of the service the secrets and variables of these tests belong to."
  "crmservice00000000001")

(defn- secret-row
  [secret-name]
  {:service_entity_id service-eid :name secret-name :value "token-123" :allowed_hosts ["https://api.example.com"]})

(defn- variable-row
  [variable-name value]
  {:service_entity_id service-eid :name variable-name :value value})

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
                 :model/HttpRequestVariable    _ (variable-row "crm_base_url" "https://crm.example.com")
                 :model/HttpRequestVariable    _ (variable-row "other_url" "https://other.example.com")]
    (testing "only the names asked for, exactly"
      (doseq [[f names expected]
              [[http-request/secret-values ["crm_api_token" "CRM_API_TOKEN" "missing_token"]
                {"crm_api_token" {:value "token-123" :allowed_hosts ["https://api.example.com"]}}]
               [http-request/secret-values [] {}]
               [http-request/variable-values #{"crm_base_url" "CRM_BASE_URL" "missing_url"}
                {"crm_base_url" "https://crm.example.com"}]
               [http-request/variable-values [] {}]]]
        (testing [f names]
          (is (= expected (f service-eid names))))))))

(def ^:private other-eid
  "The entity id of a second service."
  "otherservice000000001")

(deftest ids-by-name-test
  (mt/with-temp [:model/HttpRequestSecret {secret-id :id} (secret-row "crm_api_token")
                 :model/HttpRequestSecret {other-id :id}  (assoc (secret-row "crm_api_token") :service_entity_id other-eid)
                 :model/HttpRequestSecret _               (assoc (secret-row "unset_token") :value nil)
                 :model/HttpRequestVariable    {variable-id :id}    (variable-row "crm_base_url" "https://crm.example.com")
                 :model/HttpRequestVariable    _                    (variable-row "unset_url" nil)]
    (testing "the id of each row that has a value named exactly one of the names of its service, by service and name,
              for each kind"
      (is (= {:secrets {[service-eid "crm_api_token"] secret-id}}
             (http-request/ids-by-name {service-eid {:secrets ["crm_api_token" "CRM_API_TOKEN" "missing_token"
                                                               "unset_token"]}})))
      (is (= {:secrets   {[service-eid "crm_api_token"] secret-id [other-eid "crm_api_token"] other-id}
              :variables {[service-eid "crm_base_url"] variable-id}}
             (http-request/ids-by-name {service-eid {:secrets #{"crm_api_token"} :variables ["crm_base_url" "unset_url"]}
                                        other-eid   {:secrets ["crm_api_token"] :variables ["crm_base_url"]}}))))
    (testing "no statement for no names"
      (is (= {:secrets {} :variables {}} (http-request/ids-by-name {service-eid {:secrets [] :variables []}})))
      (is (zero? (events.tu/statement-count! #(http-request/ids-by-name {service-eid {:secrets [] :variables []}})))))))

(deftest same-name-in-two-services-test
  (mt/with-temp [:model/HttpRequestSecret _ (assoc (secret-row "api_token") :value "a")
                 :model/HttpRequestSecret _ (assoc (secret-row "api_token") :value "b" :service_entity_id other-eid)
                 :model/HttpRequestVariable    _ (variable-row "api_url" "https://a.example")
                 :model/HttpRequestVariable    _ (assoc (variable-row "api_url" "https://b.example") :service_entity_id other-eid)]
    (testing "each service reads its own value of a name"
      (is (= {"api_token" {:value "a" :allowed_hosts ["https://api.example.com"]}}
             (http-request/secret-values service-eid ["api_token"])))
      (is (= {"api_token" {:value "b" :allowed_hosts ["https://api.example.com"]}}
             (http-request/secret-values other-eid ["api_token"])))
      (is (= {"api_url" "https://b.example"} (http-request/variable-values other-eid ["api_url"]))))))

(deftest name-unique-per-service-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable]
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
      (testing "variables too"
        (models/create-http-request-variables! [(variable-row "api_url" "https://a.example")])
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A variable named API_URL already exists\."
                              (models/create-http-request-variables! [(variable-row "API_URL" "https://b.example")])))
        (is (=? [{:id pos-int?}]
                (models/create-http-request-variables! [(assoc (variable-row "API_URL" "https://b.example")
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
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable]
    (let [[{secret-id :id}] (models/create-http-request-secrets! [(secret-row "crm_api_token")])
          [{variable-id :id}]    (models/create-http-request-variables! [(variable-row "crm_base_url" "https://crm.example.com")])]
      (testing "two rows of one call with the same name are refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A secret named other_token already exists\."
                              (models/create-http-request-secrets! [(secret-row "other_token")
                                                                    (secret-row "OTHER_TOKEN")]))))
      (testing "a row keeps its own name in another case"
        (models/update-http-request-secrets! [{:id secret-id :name "CRM_API_TOKEN"}])
        (models/update-http-request-variables! [{:id variable-id :name "CRM_BASE_URL"}])
        (is (= "CRM_API_TOKEN" (t2/select-one-fn :name :model/HttpRequestSecret :id secret-id)))
        (is (= "CRM_BASE_URL" (t2/select-one-fn :name :model/HttpRequestVariable :id variable-id)))))))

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
  (testing "a service's secrets and variables go once no worktree has the service"
    (mt/with-model-cleanup [:model/HttpService :model/HttpRequestSecret :model/HttpRequestVariable]
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
        (let [[{:keys [id entity_id]}] (models/create-http-services! [(service-row "Linear")])
              [{other-id :id}]         (mdb/with-worktree-scope worktree-id
                                         (models/create-http-services! [(assoc (service-row "Linear")
                                                                               :entity_id entity_id)]))
              [{secret-id :id}]        (models/create-http-request-secrets! [(assoc (secret-row "api_key")
                                                                                    :service_entity_id entity_id)])
              [{variable-id :id}]           (models/create-http-request-variables! [(assoc (variable-row "api_url" "https://a.example")
                                                                                           :service_entity_id entity_id)])
              [{kept-id :id}]          (models/create-http-request-secrets! [(secret-row "other_key")])
              values?                  #(and (t2/exists? :model/HttpRequestSecret :id secret-id)
                                             (t2/exists? :model/HttpRequestVariable :id variable-id))]
          (mdb/with-worktree-scope worktree-id
            (models/delete-http-services! [other-id]))
          (testing "another worktree still has the service"
            (is (values?)))
          (models/delete-http-services! [id])
          (testing "no worktree has it"
            (is (not (t2/exists? :model/HttpRequestSecret :id secret-id)))
            (is (not (t2/exists? :model/HttpRequestVariable :id variable-id))))
          (testing "another service's secret stays"
            (is (t2/exists? :model/HttpRequestSecret :id kept-id))))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable :model/HttpService]
    (doseq [[model create! update! delete! row change]
            [[:model/HttpRequestSecret
              models/create-http-request-secrets! models/update-http-request-secrets! models/delete-http-request-secrets!
              #(secret-row (mt/random-name)) {:value "same"}]
             [:model/HttpRequestVariable
              models/create-http-request-variables! models/update-http-request-variables! models/delete-http-request-variables!
              #(variable-row (mt/random-name) "https://crm.example.com") {:value "same"}]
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

(deftest create-sets-a-row-that-isnt-set-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable]
    (let [secret-id   (t2/insert-returning-pk! :model/HttpRequestSecret {:service_entity_id service-eid
                                                                         :name              "crm_api_token"
                                                                         :allowed_hosts     []})
          variable-id (t2/insert-returning-pk! :model/HttpRequestVariable {:service_entity_id service-eid
                                                                           :name              "crm_base_url"})]
      (testing "creating a name that its service has a row without a value for sets that row, which keeps its id"
        (is (=? [{:id secret-id :name "crm_api_token" :allowed_hosts ["https://api.example.com"]}
                 {:name "other_token"}]
                (models/create-http-request-secrets! [(secret-row "crm_api_token") (secret-row "other_token")])))
        (is (=? [{:id variable-id :name "crm_base_url" :value "https://crm.example.com"}]
                (models/create-http-request-variables! [(variable-row "crm_base_url" "https://crm.example.com")])))
        (is (= {"crm_api_token" {:value "token-123" :allowed_hosts ["https://api.example.com"]}}
               (http-request/secret-values service-eid ["crm_api_token"]))))
      (testing "another service's row of that name isn't touched"
        (is (=? [{:service_entity_id "otherservice000000001"}]
                (models/create-http-request-variables! [(assoc (variable-row "crm_base_url" "https://b.example")
                                                               :service_entity_id "otherservice000000001")])))
        (is (= {"crm_base_url" "https://crm.example.com"} (http-request/variable-values service-eid ["crm_base_url"]))))
      (testing "a name that differs only in case from a row without a value is still taken"
        (t2/insert! :model/HttpRequestVariable {:service_entity_id service-eid :name "billing_url"})
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A variable named BILLING_URL already exists"
                              (models/create-http-request-variables! [(variable-row "BILLING_URL" "x")])))))))

(deftest rename-takes-the-name-of-a-row-that-isnt-set-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable]
    (let [unset-id (t2/insert-returning-pk! :model/HttpRequestVariable {:service_entity_id service-eid
                                                                        :name              "crm_base_url"})
          other-id (t2/insert-returning-pk! :model/HttpRequestVariable {:service_entity_id "otherservice000000001"
                                                                        :name              "crm_base_url"})
          [{:keys [id]}] (models/create-http-request-variables! [(variable-row "old_url" "https://crm.example.com")])]
      (testing "renaming a variable to the name of one of its service that isn't set takes that name"
        (models/update-http-request-variables! [{:id id :name "crm_base_url"}])
        (is (= {"crm_base_url" "https://crm.example.com"} (http-request/variable-values service-eid ["crm_base_url"])))
        (is (not (t2/exists? :model/HttpRequestVariable :id unset-id))))
      (testing "and leaves another service's row of that name alone"
        (is (t2/exists? :model/HttpRequestVariable :id other-id))))))

(defn- rows-of
  "The name of each row of `model` of the service with `eid`, with its value, nil for a row that isn't set."
  [model eid]
  (into {} (map (juxt :name :value)) (t2/select [model :name :value] :service_entity_id eid)))

(defn- do-with-action-usages
  "Call `thunk` with a consumer of [[http-request/usages]] whose one item uses the names of each service of
  `service-names`, such as `{eid {:variables [\"crm_region\"]}}`."
  [service-names thunk]
  (.addMethod ^MultiFn http-request/usages ::test-consumer
              (constantly (update-vals service-names
                                       (fn [kind->names]
                                         (update-vals kind->names #(zipmap % (repeat [{:id 1 :name "createTicket"}])))))))
  (try
    (thunk)
    (finally
      (remove-method http-request/usages ::test-consumer))))

(deftest sync-used-names-test
  (mt/with-model-cleanup [:model/HttpService :model/HttpRequestSecret :model/HttpRequestVariable]
    (let [service                 (fn [service-name]
                                    {:name      service-name
                                     :secrets   [{:name "admin_token"}]
                                     :variables [{:name "base_url" :default "https://crm.example.com"}]
                                     :request   {:url     "{{variables.base_url}}/api"
                                                 :headers {:Authorization "Bearer {{secrets.api_token}}"}}})
          [{a :entity_id a-id :id}
           {b :entity_id}]        (models/create-http-services! [(service "A") (service "B")])]
      (testing "a service's writes keep a row without a value for each name it lists or uses"
        (testing "a name only its header uses, and one it lists but nothing uses"
          (is (= {"api_token" nil "admin_token" nil} (rows-of :model/HttpRequestSecret a))))
        (is (= {"base_url" nil} (rows-of :model/HttpRequestVariable a))))
      (testing "a name an action of service A uses gets a row of A's"
        (do-with-action-usages
         {a {:variables ["region"]}}
         (fn []
           (http-request/sync-used-names!)
           (is (= {"base_url" nil "region" nil} (rows-of :model/HttpRequestVariable a)))
           (is (= {"base_url" nil} (rows-of :model/HttpRequestVariable b)))))
        (testing "and the same name used in service B gets a row of B's own"
          (do-with-action-usages
           {a {:variables ["region"]} b {:variables ["region"]}}
           (fn []
             (http-request/sync-used-names!)
             (is (= {"base_url" nil "region" nil} (rows-of :model/HttpRequestVariable a)))
             (is (= {"base_url" nil "region" nil} (rows-of :model/HttpRequestVariable b)))))))
      (testing "a row without a value that nothing uses any more goes"
        (http-request/sync-used-names!)
        (is (= {"base_url" nil} (rows-of :model/HttpRequestVariable a)))
        (is (= {"base_url" nil} (rows-of :model/HttpRequestVariable b))))
      (testing "removing an entry from a service's list keeps its row and value"
        (models/update-http-request-secrets!
         [{:id            (t2/select-one-pk :model/HttpRequestSecret :service_entity_id a :name "admin_token")
           :value         "token-123"
           :allowed_hosts ["https://api.example.com"]}])
        (models/update-http-services! [{:id a-id :secrets []}])
        (is (= {"api_token" nil "admin_token" "token-123"} (rows-of :model/HttpRequestSecret a)))))))
