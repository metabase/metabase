(ns metabase-enterprise.metabot.tenant-settings-test
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.metabot.db :as metabot.db]
   [metabase-enterprise.metabot.models.metabot-tenant-settings :as metabot-tenant-settings]
   [metabase-enterprise.metabot.tenant-settings :as ee.tenant-settings]
   [metabase.api.common :as api]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.tenant-settings :as tenant-settings]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :test-users))

(defn- connection
  [conn-key config]
  {:key conn-key, :type "anthropic", :name conn-key, :config (merge {:api-key "sk-ant-test"} config)})

(defn- do-with-tenant-user!
  "Call `thunk` as a user of a new tenant with `settings`, on an instance with an explicit mini model."
  [settings thunk]
  (mt/with-premium-features #{:tenants :ai-controls}
    (mt/with-temporary-setting-values [use-tenants          true
                                       llm-providers        [(connection "main" nil)
                                                             (connection "mini" nil)
                                                             (connection "eu" {:mini-model "claude-haiku-4-5"})
                                                             (connection "asia" nil)]
                                       llm-metabot-provider "main/claude-sonnet-4-6"
                                       llm-mini-model       "mini/claude-haiku-4-5"]
      (mt/with-temp [:model/Tenant                {tenant-id :id} {}
                     :model/User                  {user-id :id}   {:tenant_id tenant-id}
                     :model/MetabotTenantSettings _               (assoc settings :tenant_id tenant-id)]
        (ee.tenant-settings/clear-tenant-settings-cache!)
        (mt/with-current-user user-id
          (thunk))))))

(defmacro ^:private with-tenant-user!
  [settings & body]
  `(do-with-tenant-user! ~settings (fn [] ~@body)))

(defn- models
  "The Metabot model and the mini model of the current user."
  []
  [(metabot.settings/llm-metabot-provider) (metabot.settings/llm-mini-model)])

(deftest tenant-models-test
  (doseq [[message default-model mini-model expected]
          [["nothing set: the models of the instance"
            nil nil ["main/claude-sonnet-4-6" "mini/claude-haiku-4-5"]]
           ["only a mini model"
            nil "eu/claude-haiku-4-5" ["main/claude-sonnet-4-6" "eu/claude-haiku-4-5"]]
           ["only a default model: the mini model of its connection"
            "eu/claude-sonnet-4-6" nil ["eu/claude-sonnet-4-6" "eu/claude-haiku-4-5"]]
           ["only a default model, on a connection without a mini model: the default model"
            "asia/claude-sonnet-4-6" nil ["asia/claude-sonnet-4-6" "asia/claude-sonnet-4-6"]]
           ["both"
            "eu/claude-sonnet-4-6" "asia/claude-haiku-4-5" ["eu/claude-sonnet-4-6" "asia/claude-haiku-4-5"]]]]
    (testing message
      (with-tenant-user! {:default_model default-model, :mini_model mini-model}
        (is (= expected (models)))))))

(deftest users-without-a-tenant-test
  (with-tenant-user! {:default_model "eu/claude-sonnet-4-6", :mini_model "eu/claude-haiku-4-5"}
    (doseq [[message user-id] {"a user without a tenant" (mt/user->id :rasta)
                               "a superuser"             (mt/user->id :crowberto)
                               "no user"                 nil}]
      (testing message
        (mt/with-current-user user-id
          (mt/with-dynamic-fn-redefs [metabot.db/tenant-settings (fn [_] (throw (ex-info "queried" {})))]
            (is (nil? (tenant-settings/current-tenant-settings)))
            (is (= ["main/claude-sonnet-4-6" "mini/claude-haiku-4-5"] (models)))))))))

(deftest current-tenant-settings-ee-implementation-test
  (testing "the EE function itself, because one whose namespace fails to load falls back to the OSS one silently"
    (with-tenant-user! {:default_model "eu/claude-sonnet-4-6"}
      (is (= {:default_model "eu/claude-sonnet-4-6", :mini_model nil}
             (ee.tenant-settings/current-tenant-settings)
             (tenant-settings/current-tenant-settings))))))

(deftest tenant-models-without-a-license-test
  (with-tenant-user! {:default_model "eu/claude-sonnet-4-6"}
    (doseq [features [#{:tenants} #{}]]
      (testing features
        (mt/with-premium-features features
          (is (= ["eu/claude-sonnet-4-6" "eu/claude-haiku-4-5"] (models))))))))

(deftest clear-tenant-settings-cache-test
  (with-tenant-user! {:default_model "eu/claude-sonnet-4-6"}
    (is (= "eu/claude-sonnet-4-6" (metabot.settings/llm-metabot-provider)))
    (metabot-tenant-settings/set-tenant-settings! (:tenant_id @api/*current-user*)
                                                  {:default_model "asia/claude-sonnet-4-6"})
    (testing "a write does not show while the old value is cached"
      (is (= "eu/claude-sonnet-4-6" (metabot.settings/llm-metabot-provider))))
    (ee.tenant-settings/clear-tenant-settings-cache!)
    (is (= "asia/claude-sonnet-4-6" (metabot.settings/llm-metabot-provider)))))

(deftest tenant-model-on-a-missing-connection-test
  (with-tenant-user! {:default_model "gone/claude-sonnet-4-6"}
    (testing "no fallback to the models of the instance"
      (is (= ["gone/claude-sonnet-4-6" "gone/claude-sonnet-4-6"] (models)))
      (is (false? (metabot.settings/llm-metabot-configured?)))
      (is (false? (metabot.settings/llm-mini-model-configured?))))
    (mt/with-current-user (mt/user->id :rasta)
      (is (true? (metabot.settings/llm-metabot-configured?))))))
