(ns metabase-enterprise.metabot.tenant-settings-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.metabot.db :as metabot.db]
   [metabase-enterprise.metabot.models.metabot-tenant-settings :as metabot-tenant-settings]
   [metabase-enterprise.metabot.tenant-settings :as ee.tenant-settings]
   [metabase.api.common :as api]
   [metabase.app-db.encryption :as mdb.encryption]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.tenant-settings :as tenant-settings]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [toucan2.core :as t2]))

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
            (is (nil? (tenant-settings/current-tenant-prompts)))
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

(deftest prompts-are-encrypted-at-rest-test
  (let [k1      "Orw0AAyzkO/kPTLJRxiyKoBHXa/d6ZcO+p+gpZO/wSQ="
        k2      "0B9cD6++AME+A7/oR7Y2xvPRHX3cHA2z7w+LbObd/9Y="
        texts   {:chat_system_prompt "Chat: never mention the Q3 reorganization."
                 :nlq_system_prompt  "NLQ: never mention the Q3 reorganization."
                 :sql_system_prompt  "SQL: never mention the Q3 reorganization."}
        columns (keys texts)
        raw     #(select-keys (t2/select-one :metabot_tenant_settings :tenant_id %) columns)
        through #(select-keys (metabot.db/tenant-settings %) columns)]
    (testing "the columns are in the list that key rotation and a newly set key cover"
      (doseq [column columns]
        (is (some #{[:metabot_tenant_settings column]} @#'mdb.encryption/encrypted-string-columns))))
    (mt/with-temp [:model/Tenant {tenant-id :id} {}]
      (encryption-test/with-secret-key k1
        (metabot-tenant-settings/set-tenant-settings! tenant-id texts)
        (doseq [[column stored] (raw tenant-id)]
          (testing (str "with an encryption key, the table does not hold the plain text of " column)
            (is (not (str/includes? stored "reorganization")))
            (is (encryption/possibly-encrypted-string? stored))))
        (testing "the model returns the plain texts"
          (is (= texts (through tenant-id))))
        (doseq [column columns]
          (#'mdb.encryption/reencrypt-encrypted-column!
           :metabot_tenant_settings column
           #(encryption/maybe-encrypt % {:secret-key (encryption/validate-and-hash-secret-key k2)})
           false)))
      (testing "after a key rotation the model returns the plain texts with the new key"
        (encryption-test/with-secret-key k2
          (is (= texts (through tenant-id)))))
      (testing "and not with the old key"
        (encryption-test/with-secret-key k1
          (is (thrown? Exception (through tenant-id))))))))

;;; ------------------------------------------------- Disabled tools ---------------------------------------------------

(deftest disabled-tools-column-test
  (mt/with-temp [:model/Tenant {tenant-id :id} {}]
    (let [stored #(:disabled_tools (metabot.db/tenant-settings tenant-id))]
      (testing "a tenant that sets something else has null"
        (metabot-tenant-settings/set-tenant-settings! tenant-id {:default_model "eu/claude-sonnet-4-6"})
        (is (nil? (stored))))
      (testing "a list of names is read back as a list of strings"
        (metabot-tenant-settings/set-tenant-settings! tenant-id {:disabled_tools ["search" "run_query"]})
        (is (= ["search" "run_query"] (stored))))
      (testing "null empties the column"
        (metabot-tenant-settings/set-tenant-settings! tenant-id {:disabled_tools nil})
        (is (nil? (stored)))
        (is (nil? (t2/select-one-fn :disabled_tools :metabot_tenant_settings :tenant_id tenant-id)))))))

;;; ----------------------------------------------- Prompt instructions ------------------------------------------------

(def ^:private tenant-texts
  {:chat_system_prompt "Tenant chat.", :nlq_system_prompt "Tenant NLQ.", :sql_system_prompt "Tenant SQL."})

(defn- custom-instructions
  "The custom instructions in the system prompt that the current user gets from the template `template-name`."
  [template-name]
  (-> (prompts/system-prompt-inputs {:prompt-template template-name} {} {} [])
      :variables
      :custom_instructions))

(deftest tenant-prompt-follows-the-instance-prompt-test
  (doseq [[message instance-text tenant-text expected]
          [["both"                 "Instance." "Tenant." "Instance.\n\nTenant."]
           ["only the tenant's"    ""          "Tenant." "Tenant."]
           ["only the instance's"  "Instance." nil       "Instance."]
           ["none"                 ""          nil       nil]]]
    (testing message
      (with-tenant-user! {:chat_system_prompt tenant-text}
        (mt/with-temporary-setting-values [metabot-chat-system-prompt instance-text]
          (is (= expected (custom-instructions "internal.selmer"))))))))

(deftest each-template-gets-its-own-tenant-prompt-test
  (with-tenant-user! tenant-texts
    (mt/with-temporary-setting-values [metabot-chat-system-prompt "Instance chat."
                                       metabot-nlq-system-prompt  "Instance NLQ."
                                       metabot-sql-system-prompt  "Instance SQL."]
      (doseq [[template-name expected]
              {"internal.selmer"                           "Instance chat.\n\nTenant chat."
               "embedding-next.selmer"                     "Instance chat.\n\nTenant chat."
               "slackbot.selmer"                           "Instance chat.\n\nTenant chat."
               "natural-language-querying-only.selmer"     "Instance NLQ.\n\nTenant NLQ."
               "natural-language-querying-fallback.selmer" "Instance NLQ.\n\nTenant NLQ."
               "sql-querying-only.selmer"                  "Instance SQL.\n\nTenant SQL."}]
        (testing template-name
          (is (= expected (custom-instructions template-name)))
          (testing "and the rendered prompt has it"
            (is (str/includes? (prompts/render-system-prompt-inputs
                                (prompts/system-prompt-inputs {:prompt-template template-name} {} {} []))
                               expected)))))
      (testing "a user without a tenant gets only the text of the instance"
        (mt/with-current-user (mt/user->id :rasta)
          (is (= "Instance chat." (custom-instructions "internal.selmer"))))))))

(deftest tenant-prompts-without-a-license-test
  (with-tenant-user! (assoc tenant-texts :default_model "eu/claude-sonnet-4-6")
    (is (= "Tenant chat." (custom-instructions "internal.selmer")))
    (doseq [features [#{:tenants} #{}]]
      (testing features
        (mt/with-premium-features features
          (testing "the texts of the tenant do not apply"
            (is (nil? (custom-instructions "internal.selmer")))
            (is (nil? (tenant-settings/current-tenant-prompts))))
          (testing "the model of the tenant does"
            (is (= "eu/claude-sonnet-4-6" (metabot.settings/llm-metabot-provider)))))))))

(deftest current-tenant-prompts-ee-implementation-test
  (testing "the EE function itself, because one whose namespace fails to load falls back to the OSS one silently"
    (with-tenant-user! (assoc tenant-texts :default_model "eu/claude-sonnet-4-6")
      (is (= tenant-texts
             (ee.tenant-settings/current-tenant-prompts)
             (tenant-settings/current-tenant-prompts)))
      (testing "the function without a license check returns no texts"
        (is (= {:default_model "eu/claude-sonnet-4-6", :mini_model nil}
               (tenant-settings/current-tenant-settings)))))))
