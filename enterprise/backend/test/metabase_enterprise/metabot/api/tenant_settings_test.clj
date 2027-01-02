(ns metabase-enterprise.metabot.api.tenant-settings-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private base-url "ee/ai-controls/tenant-settings")

(defn- url [tenant-id]
  (str base-url "/" tenant-id))

(defn- do-with-tenant!
  "Call `f` with the id of a new tenant, on an instance with an Anthropic connection `eu` and a Google one."
  [f]
  (mt/with-premium-features #{:tenants :ai-controls}
    (mt/with-temporary-setting-values [use-tenants          true
                                       llm-providers        [{:key    "main", :type "anthropic", :name "Main"
                                                              :config {:api-key "sk-ant-test"}}
                                                             {:key    "eu", :type "anthropic", :name "EU"
                                                              :config {:api-key "sk-ant-test"}}
                                                             {:key    "google", :type "google", :name "Google"
                                                              :config {}}]
                                       llm-metabot-provider "main/claude-sonnet-4-6"]
      (mt/with-temp [:model/Tenant {tenant-id :id} {}]
        (f tenant-id)))))

(deftest requires-superuser-test
  (do-with-tenant!
   (fn [tenant-id]
     (is (= "You don't have permissions to do that."
            (mt/user-http-request :rasta :get 403 base-url)
            (mt/user-http-request :rasta :put 403 (url tenant-id) {:default_model "eu/claude-sonnet-4-6"}))))))

(deftest requires-ai-controls-feature-test
  (do-with-tenant!
   (fn [_tenant-id]
     (mt/with-premium-features #{:tenants}
       (mt/user-http-request :crowberto :get 402 base-url)))))

(deftest update-tenant-settings-test
  (do-with-tenant!
   (fn [tenant-id]
     (let [put!   #(mt/user-http-request :crowberto :put 200 (url tenant-id) %)
           listed (fn [] (filter #(= tenant-id (:tenant_id %)) (mt/user-http-request :crowberto :get 200 base-url)))]
       (testing "a tenant without settings is not listed"
         (is (= [] (listed))))
       (testing "an absent key does not change"
         (is (= {:tenant_id tenant-id, :default_model "eu/claude-sonnet-4-6", :mini_model nil}
                (put! {:default_model "eu/claude-sonnet-4-6"})))
         (is (= {:tenant_id tenant-id, :default_model "eu/claude-sonnet-4-6", :mini_model "eu/claude-haiku-4-5"}
                (put! {:mini_model "eu/claude-haiku-4-5"}))))
       (testing "null resets"
         (is (= {:tenant_id tenant-id, :default_model nil, :mini_model "eu/claude-haiku-4-5"}
                (put! {:default_model nil}))))
       (testing "the list has the stored values"
         (is (= [{:tenant_id tenant-id, :default_model nil, :mini_model "eu/claude-haiku-4-5"}]
                (listed))))))))

(deftest update-tenant-settings-validation-test
  (do-with-tenant!
   (fn [tenant-id]
     (testing "a model reference without a model"
       (is (=? #"Model name is required.*"
               (mt/user-http-request :crowberto :put 400 (url tenant-id) {:default_model "eu"}))))
     (testing "the rules of the provider type"
       (is (=? #"Invalid Google model.*"
               (mt/user-http-request :crowberto :put 400 (url tenant-id) {:mini_model "google/gemini-3.5-flash"}))))
     (testing "a connection that does not exist"
       (is (= "There is no AI provider connection \"us\"."
              (mt/user-http-request :crowberto :put 400 (url tenant-id) {:default_model "us/claude-sonnet-4-6"}))))
     (testing "an unknown tenant"
       (is (= "Not found."
              (mt/user-http-request :crowberto :put 404 (url Integer/MAX_VALUE)
                                    {:default_model "eu/claude-sonnet-4-6"}))))
     (is (not (t2/exists? :model/MetabotTenantSettings :tenant_id tenant-id))))))

(deftest update-tenant-settings-applies-at-once-test
  (do-with-tenant!
   (fn [tenant-id]
     (mt/with-temp [:model/User {user-id :id} {:tenant_id tenant-id}]
       (letfn [(tenant-user-model []
                 (mt/with-current-user user-id
                   (metabot.settings/llm-metabot-provider)))]
         (is (= "main/claude-sonnet-4-6" (tenant-user-model)))
         (mt/user-http-request :crowberto :put 200 (url tenant-id) {:default_model "eu/claude-sonnet-4-6"})
         (is (= "eu/claude-sonnet-4-6" (tenant-user-model)))
         (mt/user-http-request :crowberto :put 200 (url tenant-id) {:default_model nil})
         (is (= "main/claude-sonnet-4-6" (tenant-user-model))))))))
