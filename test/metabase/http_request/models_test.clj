(ns metabase.http-request.models-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.http-request.core :as http-request]
   [metabase.http-request.models.env :as env]
   [metabase.http-request.models.secret :as secret]
   [metabase.test :as mt]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [toucan2.core :as t2]))

(defn- secret-row
  [secret-name]
  {:name secret-name :value "token-123" :allowed_hosts ["https://api.example.com"]})

(defn- raw-value
  "The `value` column of the HttpRequestSecret with `id`, read past the model's transforms."
  [id]
  (t2/select-one-fn :value (t2/table-name :model/HttpRequestSecret) :id id))

(deftest secret-encrypted-test
  ;; Isolated app DB, set up under the key: the shared test DB holds values that the key cannot decrypt.
  (mt/with-temp-empty-app-db [_conn :h2]
    (encryption-test/with-secret-key "secret-key-for-http-request-secrets"
      (mdb/setup-db! :create-sample-content? false)
      (let [[{:keys [id]}] (secret/create-http-request-secrets! [(secret-row "crm_api_token")])]
        (testing "the stored value is not the plaintext"
          (is (not= "token-123" (raw-value id)))
          (is (encryption/decryptable-string? (raw-value id))))
        (testing "the sender reads the plaintext"
          (is (= {"crm_api_token" {:value "token-123" :allowed_hosts ["https://api.example.com"]}}
                 (http-request/secret-values ["crm_api_token"]))))))))

(deftest secret-stored-before-a-key-is-encrypted-test
  ;; Isolated app DB: an encryption key is set, so nothing here may touch the shared test DB.
  (mt/with-temp-empty-app-db [_conn :h2]
    (mdb/setup-db! :create-sample-content? false)
    (let [[{:keys [id]}] (encryption-test/with-secret-key nil
                           (secret/create-http-request-secrets! [(secret-row "crm_api_token")]))]
      (is (= "token-123" (raw-value id)))
      (encryption-test/with-secret-key "secret-key-for-http-request-secrets"
        (testing "the startup heal encrypts a value stored before the key was set"
          (mdb/encrypt-plaintext-columns!)
          (is (encryption/decryptable-string? (raw-value id)))
          (is (= "token-123" (get-in (http-request/secret-values ["crm_api_token"]) ["crm_api_token" :value]))))))))

(deftest default-select-has-no-value-test
  (mt/with-temp [:model/HttpRequestSecret {id :id} (secret-row "crm_api_token")]
    (is (=? {:name "crm_api_token" :allowed_hosts ["https://api.example.com"]}
            (t2/select-one :model/HttpRequestSecret :id id)))
    (is (not (contains? (t2/select-one :model/HttpRequestSecret :id id) :value)))))

(deftest secret-values-test
  (mt/with-temp [:model/HttpRequestSecret _ (secret-row "crm_api_token")
                 :model/HttpRequestSecret _ (assoc (secret-row "other_token") :value "token-456")]
    (testing "only the names asked for, exactly"
      (is (= {"crm_api_token" {:value "token-123" :allowed_hosts ["https://api.example.com"]}}
             (http-request/secret-values ["crm_api_token" "CRM_API_TOKEN" "missing_token"])))
      (is (= {} (http-request/secret-values []))))))

(deftest env-values-test
  (mt/with-temp [:model/HttpRequestEnv _ {:name "crm_base_url" :value "https://crm.example.com"}
                 :model/HttpRequestEnv _ {:name "other_url" :value "https://other.example.com"}]
    (testing "only the names asked for, exactly"
      (is (= {"crm_base_url" "https://crm.example.com"}
             (http-request/env-values #{"crm_base_url" "CRM_BASE_URL" "missing_url"}))))))

(deftest allowed-hosts-normalized-test
  (mt/with-model-cleanup [:model/HttpRequestSecret]
    (let [[{:keys [id allowed_hosts]}] (secret/create-http-request-secrets!
                                        [(assoc (secret-row "crm_api_token")
                                                :allowed_hosts ["HTTPS://API.Example.com" "https://api.example.com"
                                                                "http://Localhost:8080"])])]
      (is (= ["https://api.example.com" "http://localhost:8080"] allowed_hosts))
      (secret/update-http-request-secrets! [{:id id :value "token-456" :allowed_hosts ["HTTPS://New.Example.com"]}])
      (is (= ["https://new.example.com"] (t2/select-one-fn :allowed_hosts :model/HttpRequestSecret :id id))))))

(deftest changing-hosts-needs-value-test
  (mt/with-model-cleanup [:model/HttpRequestSecret]
    (let [[{:keys [id]}] (secret/create-http-request-secrets! [(secret-row "crm_api_token")])]
      (testing "new hosts without the value are refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"Changing the allowed hosts of a secret requires its value\."
                              (secret/update-http-request-secrets! [{:id id :allowed_hosts ["https://evil.example.com"]}])))
        (is (= ["https://api.example.com"] (t2/select-one-fn :allowed_hosts :model/HttpRequestSecret :id id))))
      (testing "the same hosts, in another case, need no value"
        (secret/update-http-request-secrets! [{:id id :allowed_hosts ["https://API.example.com"]}]))
      (testing "new hosts with the value are kept"
        (secret/update-http-request-secrets! [{:id id :allowed_hosts ["https://new.example.com"] :value "token-456"}])
        (is (= {"crm_api_token" {:value "token-456" :allowed_hosts ["https://new.example.com"]}}
               (http-request/secret-values ["crm_api_token"])))))))

(deftest names-unique-ignoring-case-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestEnv]
    (let [[{secret-id :id}] (secret/create-http-request-secrets! [(secret-row "crm_api_token")])
          [{env-id :id}]    (env/create-http-request-envs! [{:name "crm_base_url" :value "https://crm.example.com"}])]
      (testing "a name another row has, in any case, is refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A secret named CRM_API_TOKEN already exists\."
                              (secret/create-http-request-secrets! [(secret-row "CRM_API_TOKEN")])))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"An env value named CRM_BASE_URL already exists\."
                              (env/create-http-request-envs! [{:name "CRM_BASE_URL" :value "x"}]))))
      (testing "two rows of one call with the same name are refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A secret named other_token already exists\."
                              (secret/create-http-request-secrets! [(secret-row "other_token")
                                                                    (secret-row "OTHER_TOKEN")]))))
      (testing "a row keeps its own name in another case"
        (secret/update-http-request-secrets! [{:id secret-id :name "CRM_API_TOKEN"}])
        (env/update-http-request-envs! [{:id env-id :name "CRM_BASE_URL"}])
        (is (= "CRM_API_TOKEN" (t2/select-one-fn :name :model/HttpRequestSecret :id secret-id)))
        (is (= "CRM_BASE_URL" (t2/select-one-fn :name :model/HttpRequestEnv :id env-id)))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestEnv]
    (doseq [[model create! update! delete! row]
            [[:model/HttpRequestSecret
              secret/create-http-request-secrets! secret/update-http-request-secrets! secret/delete-http-request-secrets!
              #(secret-row (mt/random-name))]
             [:model/HttpRequestEnv
              env/create-http-request-envs! env/update-http-request-envs! env/delete-http-request-envs!
              #(hash-map :name (mt/random-name) :value "https://crm.example.com")]]]
      (testing model
        (let [rows        #(vec (repeatedly % row))
              created     #(mapv :id (create! (rows %)))
              update-ids! (fn [ids] (update! (mapv #(hash-map :id % :value "same") ids)))]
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
