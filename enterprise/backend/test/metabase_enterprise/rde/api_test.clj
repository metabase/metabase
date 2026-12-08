(ns metabase-enterprise.rde.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [java-time.api :as t]
   [metabase-enterprise.rde.api :as rde.api]
   [metabase-enterprise.rde.settings :as rde.settings]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security KeyPairGenerator MessageDigest)
   (java.security.spec MGF1ParameterSpec)
   (java.util Base64)
   (javax.crypto Cipher)
   (javax.crypto.spec GCMParameterSpec OAEPParameterSpec PSource$PSpecified SecretKeySpec)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(def ^:private invalid-ticket-response
  {:error   "invalid_or_expired_ticket"
   :message "This connection ticket is invalid or expired. Try connecting again."})

(def ^:private key-pair
  (delay (let [generator (KeyPairGenerator/getInstance "RSA")]
           (.initialize generator 2048)
           (.generateKeyPair generator))))

(def ^:private verifier "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG")

(defn- utf8 [^String value] (.getBytes value StandardCharsets/UTF_8))
(defn- encode64 [^bytes value] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) value))
(defn- decode64 [^String value] (.decode (Base64/getUrlDecoder) value))

(defn- connection-binding []
  {:public_key (encode64 (.getEncoded (.getPublic @key-pair)))
   :code_challenge (encode64 (.digest (MessageDigest/getInstance "SHA-256") (utf8 verifier)))
   :state "test-state"})

(defn- mint-ticket [user]
  (mt/user-http-request user :post 200 "ee/rde/ticket" (connection-binding)))

(defn- exchange-ticket [ticket]
  (let [{:keys [version encrypted_key iv ciphertext tag] :as encrypted}
        (mt/client :post 200 "ee/rde/exchange" {:ticket ticket :code_verifier verifier})
        rsa (Cipher/getInstance "RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        _ (.init rsa Cipher/DECRYPT_MODE (.getPrivate @key-pair)
                 (OAEPParameterSpec. "SHA-256" "MGF1" MGF1ParameterSpec/SHA256 PSource$PSpecified/DEFAULT))
        key (.doFinal rsa (decode64 encrypted_key))
        cipher (Cipher/getInstance "AES/GCM/NoPadding")
        _ (.init cipher Cipher/DECRYPT_MODE (SecretKeySpec. key "AES") (GCMParameterSpec. 128 (decode64 iv)))
        _ (.updateAAD cipher (utf8 (str ticket "\ntest-state\nhttp://127.0.0.1:3101")))]
    (is (= 1 version))
    (is (= #{:version :encrypted_key :iv :ciphertext :tag} (set (keys encrypted))))
    (json/decode+kw (String. (.doFinal cipher (byte-array (concat (decode64 ciphertext) (decode64 tag)))) StandardCharsets/UTF_8))))

(deftest admin-only-endpoints-test
  (doseq [[method path] [[:get "ee/rde/summary"] [:post "ee/rde/ticket"]]]
    (testing path
      (mt/client method 401 path)
      (if (= method :post)
        (mt/user-http-request :rasta method 403 path (connection-binding))
        (mt/user-http-request :rasta method 403 path)))))

(deftest ticket-exchange-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (mt/with-premium-features #{:remote-sync :workspaces}
      (mt/with-random-premium-token! [licence-token]
        (mt/with-temporary-setting-values
          [site-url                      "http://127.0.0.1:3101/"
           site-name                     "Production (demo)"
           remote-sync-url               "https://github.com/org/repo.git"
           remote-sync-branch            "main"
           remote-sync-token             "git-secret"
           remote-sync-type              :read-write
           rde.settings/metabase-code-handoff-enabled true
           llm-providers                 [{:key "anthropic" :type "anthropic" :name "Anthropic"
                                           :config {:api-key "anthropic-fallback"}}
                                          {:key "custom-openrouter" :type "openrouter" :name "OpenRouter"
                                           :config {:api-key "openrouter-secret"}}]]
          (mt/with-temporary-raw-setting-values
            [llm-metabot-provider "custom-openrouter/anthropic/claude-sonnet-4.6"]
            (mt/with-temp [:model/Database {db-id :id} {:name "deep_wh"
                                                        :engine :postgres
                                                        :settings {:database-enable-workspaces true}
                                                        :details {:host "localhost" :port 5432 :dbname "deep_wh"
                                                                  :user "postgres" :password "warehouse-secret"
                                                                  :ssl false}
                                                        :write_data_details {:user "writer" :password "write-secret"}}
                           :model/Database {sample-id :id} {:is_sample true}
                           :model/Database {audit-id :id} {:is_audit true}]
              (let [summary (mt/user-http-request :crowberto :get 200 "ee/rde/summary")
                    email   (:email (mt/fetch-user :crowberto))]
                (testing "Summary shows database metadata without AI credentials"
                  (is (= {:site_url          "http://127.0.0.1:3101"
                          :site_name         "Production (demo)"
                          :user_email        email
                          :has_licence_token true
                          :handoff_enabled   true
                          :git_sync          {:enabled true :url "https://github.com/org/repo.git"
                                              :branch "main" :has_token true}}
                         (dissoc summary :databases :api_keys)))
                  (is (= {:id db-id :name "deep_wh" :engine "postgres" :workspaces true}
                         (some #(when (= db-id (:id %)) %) (:databases summary))))
                  (is (not-any? #{sample-id audit-id} (map :id (:databases summary)))))
                (let [{:keys [ticket site_url expires_in]} (mint-ticket :crowberto)
                      exchange (exchange-ticket ticket)
                      key      (get-in exchange [:instance :api_key])
                      key-auth {:request-options {:headers {"x-api-key" key}}}]
                  (is (= 120 expires_in))
                  (is (= "http://127.0.0.1:3101" site_url))
                  (is (str/starts-with? key "mb_"))
                  (is (= {:url "http://127.0.0.1:3101" :site_name "Production (demo)" :user_email email}
                         (dissoc (:instance exchange) :api_key)))
                  (is (true? (:is_superuser (mt/client :get 200 "user/current" key-auth))))
                  (is (= licence-token (:licence_token exchange)))
                  (is (not (contains? exchange :llm)))
                  (is (not (contains? summary :llm_provider)))
                  (is (not (str/includes? (json/encode exchange) "openrouter-secret")))
                  (is (= {:enabled true :url "https://github.com/org/repo.git" :branch "main"
                          :type "read-write" :token "git-secret"}
                         (:git_sync exchange)))
                  (testing "Only the decrypted bundle contains connection details"
                    (let [db (some #(when (= db-id (:id %)) %) (:databases exchange))]
                      (is (= "warehouse-secret" (get-in db [:details :password])))
                      (is (= {:host "localhost" :port 5432 :dbname "deep_wh" :user "writer"
                              :password "write-secret" :ssl false}
                             (:write_details db)))))
                  (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange" {:ticket ticket})))
                  (testing "Admins can identify and revoke the dedicated key"
                    (let [keys          (:api_keys (mt/user-http-request :crowberto :get 200 "ee/rde/summary"))
                          original-ids (into #{} (map :id) (:api_keys summary))
                          [created-key] (remove (comp original-ids :id) keys)]
                      (is (= #{:id :name :masked_key :created_at} (set (clojure.core/keys created-key))))
                      (is (str/starts-with? (:name created-key) "Metabase Code ("))
                      (is (not= key (:masked_key created-key)))
                      (mt/user-http-request :crowberto :delete 204 (str "api-key/" (:id created-key)))
                      (mt/client :get 401 "user/current" key-auth))))))))))))

(deftest exchange-without-optional-integrations-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (mt/with-premium-features #{}
      (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101", premium-embedding-token nil, llm-providers []]
        (let [ticket (:ticket (mint-ticket :crowberto))
              bundle (exchange-ticket ticket)]
          (is (nil? (:licence_token bundle)))
          (is (nil? (:llm bundle)))
          (is (= {:enabled false, :url nil, :branch nil, :type "read-only", :token nil}
                 (:git_sync bundle))))))))

(deftest expired-or-missing-ticket-test
  (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"]
    (let [ticket (mt/with-clock (t/zoned-date-time "2026-12-01T10:00:00Z")
                   (:ticket (mint-ticket :crowberto)))]
      (mt/with-clock (t/zoned-date-time "2026-12-01T10:02:01Z")
        (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange" {:ticket ticket}))))
      (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange" {}))))))

(deftest disabled-handoff-test
  (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"
                                     rde.settings/metabase-code-handoff-enabled true]
    (let [ticket   (:ticket (mint-ticket :crowberto))
          disabled "Metabase Code handoff is disabled in Admin Settings."]
      (mt/user-http-request :crowberto :put 204 "setting/metabase-code-handoff-enabled" {:value false})
      (is (false? (:handoff_enabled (mt/user-http-request :crowberto :get 200 "ee/rde/summary"))))
      (is (= disabled (mt/user-http-request :crowberto :post 403 "ee/rde/ticket" (connection-binding))))
      (is (= disabled (mt/client :post 403 "ee/rde/exchange" {:ticket ticket :code_verifier verifier}))))))

(deftest ticket-user-must-still-be-active-test
  (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"]
    (mt/with-temp [:model/User {id :id} {:is_superuser true}]
      (let [ticket (:ticket (mint-ticket id))]
        (t2/update! :model/User :id id {:is_active false})
        (mt/client :post 403 "ee/rde/exchange" {:ticket ticket :code_verifier verifier})
        (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange" {:ticket ticket})))))))

(deftest proof-required-before-ticket-consumption-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"]
      (let [ticket (:ticket (mint-ticket :crowberto))]
        (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange" {:ticket ticket})))
        (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange"
                                                  {:ticket ticket :code_verifier (apply str (repeat 43 "x"))})))
        (is (map? (:instance (exchange-ticket ticket))))
        (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange"
                                                  {:ticket ticket :code_verifier verifier})))))))

(deftest revoked-administrator-test
  (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"]
    (mt/with-temp [:model/User {id :id} {:is_superuser true}]
      (let [ticket (:ticket (mint-ticket id))]
        (t2/update! :model/User :id id {:is_superuser false})
        (mt/client :post 403 "ee/rde/exchange" {:ticket ticket :code_verifier verifier})))))

(deftest secure-transport-and-binding-required-test
  (mt/with-temporary-setting-values [site-url "http://metabase.example.com"]
    (mt/user-http-request :crowberto :post 400 "ee/rde/ticket" (connection-binding)))
  (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
    (mt/user-http-request :crowberto :post 400 "ee/rde/ticket" {})
    (mt/user-http-request :crowberto :post 400 "ee/rde/ticket"
                          {:request-options {:headers {"x-forwarded-proto" "https"}}}
                          (assoc (connection-binding) :public_key "invalid"))
    (mt/user-http-request :crowberto :post 400 "ee/rde/ticket" (assoc (connection-binding) :code_challenge "invalid"))
    (mt/user-http-request :crowberto :post 403 "ee/rde/ticket" (connection-binding))
    (mt/user-http-request :crowberto :post 200 "ee/rde/ticket"
                          {:request-options {:headers {"x-forwarded-proto" "https"}}} (connection-binding))))

(deftest site-url-change-invalidates-ticket-test
  (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"]
    (let [ticket (:ticket (mint-ticket :crowberto))]
      (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3102"]
        (mt/client :post 400 "ee/rde/exchange" {:ticket ticket :code_verifier verifier})))))

(deftest concurrent-ticket-redemption-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"]
      (let [ticket (:ticket (mint-ticket :crowberto))
            redeem #(try
                      (mt/client :post "ee/rde/exchange" {:ticket ticket :code_verifier verifier})
                      (catch clojure.lang.ExceptionInfo exception
                        (if (= 401 (:status-code (ex-data exception)))
                          (:body (ex-data exception))
                          (throw exception))))
            first-result (future (redeem))
            second-result (future (redeem))
            results [@first-result @second-result]]
        (is (= 1 (count (filter :encrypted_key results))))
        (is (= 1 (count (filter #(= "invalid_or_expired_ticket" (:error %)) results))))))))

(deftest transport-request-must-be-https-test
  (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
    (let [request-options {:request-options {:headers {"x-forwarded-proto" "https"}}}
          ticket (:ticket (mt/user-http-request :crowberto :post 200 "ee/rde/ticket" request-options (connection-binding)))]
      (mt/client :post 403 "ee/rde/exchange" {:ticket ticket :code_verifier verifier})
      (mt/client :post 403 "ee/rde/exchange"
                 {:request-options {:headers {"Origin" "https://metabase.example.com"}}}
                 {:ticket ticket :code_verifier verifier}))))

(deftest encrypted-bundle-interoperability-test
  (let [ticket "interop-ticket"
        url "https://metabase.example.test"
        bundle {:instance {:url url :api_key "fixture-api-key"} :databases []}
        envelope (#'rde.api/encrypt-bundle ticket
                                           {:public-key (.getPublic @key-pair) :state "interop-state" :site-url url}
                                           bundle)]
    (is (= #{:version :encrypted_key :iv :ciphertext :tag} (set (keys envelope))))
    (when-let [file (System/getenv "MB_RDE_INTEROP_FILE")]
      (spit file (json/encode {:ticket ticket :state "interop-state" :site_url url
                               :private_key (encode64 (.getEncoded (.getPrivate @key-pair)))
                               :bundle bundle :envelope envelope})))))
