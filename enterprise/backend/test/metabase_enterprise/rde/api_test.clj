(ns metabase-enterprise.rde.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [java-time.api :as t]
   [metabase-enterprise.rde.settings :as rde.settings]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private invalid-ticket-response
  {:error   "invalid_or_expired_ticket"
   :message "This connection ticket is invalid or expired. Try connecting again."})

(deftest admin-only-endpoints-test
  (doseq [[method path] [[:get "ee/rde/summary"] [:post "ee/rde/ticket"]]]
    (testing path
      (mt/client method 401 path)
      (mt/user-http-request :rasta method 403 path))))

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
                (testing "Summary shows the selected provider and database metadata without credentials"
                  (is (= {:site_url          "http://127.0.0.1:3101"
                          :site_name         "Production (demo)"
                          :user_email        email
                          :has_licence_token true
                          :handoff_enabled   true
                          :llm_provider      {:provider "openrouter" :model "anthropic/claude-sonnet-4.6"}
                          :git_sync          {:enabled true :url "https://github.com/org/repo.git"
                                              :branch "main" :has_token true}}
                         (dissoc summary :databases :api_keys)))
                  (is (= {:id db-id :name "deep_wh" :engine "postgres" :workspaces true}
                         (some #(when (= db-id (:id %)) %) (:databases summary))))
                  (is (not-any? #{sample-id audit-id} (map :id (:databases summary)))))
                (let [{:keys [ticket site_url expires_in]} (mt/user-http-request :crowberto :post 200 "ee/rde/ticket")
                      exchange (mt/client :post 200 "ee/rde/exchange" {:ticket ticket})
                      key      (get-in exchange [:instance :api_key])
                      key-auth {:request-options {:headers {"x-api-key" key}}}]
                  (is (= 120 expires_in))
                  (is (= "http://127.0.0.1:3101" site_url))
                  (is (str/starts-with? key "mb_"))
                  (is (= {:url "http://127.0.0.1:3101" :site_name "Production (demo)" :user_email email}
                         (dissoc (:instance exchange) :api_key)))
                  (is (true? (:is_superuser (mt/client :get 200 "user/current" key-auth))))
                  (is (= licence-token (:licence_token exchange)))
                  (is (= {:provider "openrouter" :model "anthropic/claude-sonnet-4.6" :api_key "openrouter-secret"}
                         (:llm exchange)))
                  (is (= {:enabled true :url "https://github.com/org/repo.git" :branch "main"
                          :type "read-write" :token "git-secret"}
                         (:git_sync exchange)))
                  (testing "The JSON response contains decrypted connection details"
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
        (let [ticket (:ticket (mt/user-http-request :crowberto :post 200 "ee/rde/ticket"))
              bundle (mt/client :post 200 "ee/rde/exchange" {:ticket ticket})]
          (is (nil? (:licence_token bundle)))
          (is (nil? (:llm bundle)))
          (is (= {:enabled false, :url nil, :branch nil, :type "read-only", :token nil}
                 (:git_sync bundle))))))))

(deftest expired-or-missing-ticket-test
  (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"]
    (let [ticket (mt/with-clock (t/zoned-date-time "2026-12-01T10:00:00Z")
                   (:ticket (mt/user-http-request :crowberto :post 200 "ee/rde/ticket")))]
      (mt/with-clock (t/zoned-date-time "2026-12-01T10:02:01Z")
        (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange" {:ticket ticket}))))
      (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange" {}))))))

(deftest disabled-handoff-test
  (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"
                                     rde.settings/metabase-code-handoff-enabled true]
    (let [ticket   (:ticket (mt/user-http-request :crowberto :post 200 "ee/rde/ticket"))
          disabled "Metabase Code handoff is disabled in Admin Settings."]
      (mt/user-http-request :crowberto :put 204 "setting/metabase-code-handoff-enabled" {:value false})
      (is (false? (:handoff_enabled (mt/user-http-request :crowberto :get 200 "ee/rde/summary"))))
      (is (= disabled (mt/user-http-request :crowberto :post 403 "ee/rde/ticket")))
      (is (= disabled (mt/client :post 403 "ee/rde/exchange" {:ticket ticket}))))))

(deftest ticket-user-must-still-be-active-test
  (mt/with-temporary-setting-values [site-url "http://127.0.0.1:3101"]
    (mt/with-temp [:model/User {id :id} {:is_superuser true}]
      (let [ticket (:ticket (mt/user-http-request id :post 200 "ee/rde/ticket"))]
        (t2/update! :model/User :id id {:is_active false})
        (mt/client :post 403 "ee/rde/exchange" {:ticket ticket})
        (is (= invalid-ticket-response (mt/client :post 401 "ee/rde/exchange" {:ticket ticket})))))))
