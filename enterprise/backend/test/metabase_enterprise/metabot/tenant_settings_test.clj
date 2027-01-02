(ns metabase-enterprise.metabot.tenant-settings-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.metabot.db :as metabot.db]
   [metabase-enterprise.metabot.models.metabot-tenant-settings :as metabot-tenant-settings]
   [metabase-enterprise.metabot.tenant-settings :as ee.tenant-settings]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.common :as api]
   [metabase.app-db.encryption :as mdb.encryption]
   [metabase.metabot.agent.core :as agent]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.skills :as skills]
   [metabase.metabot.tenant-settings :as tenant-settings]
   [metabase.metabot.test-util :as mut]
   [metabase.metabot.tools.search :as metabot-search]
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
                                       llm-metabot-provider "main/claude-sonnet-4-6"]
      ;; raw, because the getter never returns nil, so restoring its value would store a mini model
      (mt/with-temporary-raw-setting-values [llm-mini-model "mini/claude-haiku-4-5"]
        (mt/with-temp [:model/Tenant                {tenant-id :id} {}
                       :model/User                  {user-id :id}   {:tenant_id tenant-id}
                       :model/MetabotTenantSettings _               (assoc settings :tenant_id tenant-id)]
          (ee.tenant-settings/clear-tenant-settings-cache!)
          (mt/with-current-user user-id
            (thunk)))))))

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
      (is (= {:default_model "eu/claude-sonnet-4-6", :mini_model nil, :disabled_tools nil}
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

;; With every Metabot permission, so that only the tenant takes tools away.
(defn- offered-tools
  "The tools of the profile `profile-id` for the current user, a map of name to tool."
  [profile-id]
  (binding [scope/*current-user-scope*               api-scope/unrestricted
            scope/*current-user-metabot-permissions* scope/all-yes-permissions]
    (profiles/get-tools-for-profile profile-id [:permission-write-sql-queries])))

(def ^:private tool-names
  "The names of [[offered-tools]]."
  (comp set keys offered-tools))

(defn- tool-names-without-a-tenant
  [profile-id]
  (mt/with-current-user (mt/user->id :rasta)
    (tool-names profile-id)))

(deftest disabled-run-query-test
  (let [results-hidden? (fn [profile-id tools]
                          (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions
                                    scope/*current-user-scope*               api-scope/unrestricted]
                            (-> (prompts/system-prompt-inputs (profiles/get-profile profile-id) {} tools [])
                                prompts/render-system-prompt-inputs
                                (str/includes? "you cannot see query results"))))]
    (with-tenant-user! {:disabled_tools ["run_query"]}
      (doseq [profile-id [:internal :nlq]]
        (testing profile-id
          (is (= (disj (tool-names-without-a-tenant profile-id) "run_query")
                 (tool-names profile-id)))
          (is (contains? (tool-names-without-a-tenant profile-id) "run_query"))
          (testing "the prompt does not promise results"
            (is (true? (results-hidden? profile-id (offered-tools profile-id))))
            (mt/with-current-user (mt/user->id :rasta)
              (is (false? (results-hidden? profile-id (offered-tools profile-id)))))))))))

(deftest disabled-search-test
  (testing "one name takes away every variant of the tool"
    (with-tenant-user! {:disabled_tools ["search"]}
      (doseq [profile-id [:internal :embedding_next :sql :nlq-fallback :slackbot]]
        (testing profile-id
          (is (contains? (tool-names-without-a-tenant profile-id) "search"))
          (is (= (disj (tool-names-without-a-tenant profile-id) "search")
                 (tool-names profile-id))))))))

(deftest disabled-sql-tools-test
  (let [sql-tools ["create_sql_query" "edit_sql_query" "replace_sql_query"]
        sql-skills #{"create-sql-query" "edit-sql-query" "replace-sql-query"}
        ;; the SQL skills that the prompt of :internal lists, and those that `load_skill` can load
        skills-of-internal
        (fn []
          (binding [scope/*current-user-scope*        api-scope/unrestricted
                    scope/*current-user-capabilities* #{:permission-write-sql-queries}
                    scope/*current-skill-modes*       (atom {})]
            (let [{:keys [catalog]} (skills/build-skill-manifest (profiles/get-profile :internal)
                                                                 (tool-names :internal)
                                                                 [:permission-write-sql-queries])]
              {:listed   (into #{} (comp (map :id) (filter sql-skills)) catalog)
               :loadable (into #{} (filter #(skills/skill-loadable? (skills/get-skill (keyword %)))) sql-skills)})))]
    (with-tenant-user! {:disabled_tools sql-tools}
      (testing "the skills of the tools are not listed and cannot be loaded"
        (is (= {:listed #{}, :loadable #{}} (skills-of-internal)))
        (mt/with-current-user (mt/user->id :rasta)
          (is (= {:listed sql-skills, :loadable sql-skills} (skills-of-internal)))))
      (testing "the SQL profile can still end a turn"
        (is (= (apply disj (tool-names-without-a-tenant :sql) sql-tools)
               (tool-names :sql)))
        (is (contains? (tool-names :sql) "ask_for_sql_clarification"))))))

(defn- run-turn!
  "Run a turn of `profile-id` as the current user, with every Metabot permission. The LLM returns `responses` in order
  and then a text. Returns the parts of the turn and the LLM requests."
  [profile-id responses]
  (let [requests (atom [])]
    (mt/with-dynamic-fn-redefs [claude/claude (fn [request]
                                                (mut/mock-llm-response
                                                 (get responses (dec (count (swap! requests conj request)))
                                                      [{:type :text :text "Sorry."}])))]
      {:parts    (into [] (agent/run-agent-loop
                           {:messages            [{:role :user :content "Show me orders"}]
                            :metabot             (metabot.config/resolve-metabot metabot.config/internal-metabot-id)
                            :profile-id          profile-id
                            :state               {}
                            :context             {}
                            :metabot-permissions scope/all-yes-permissions}))
       :requests @requests})))

(deftest call-to-a-disabled-tool-test
  (let [searches  (atom 0)
        responses [[{:type      :tool-input
                     :id        "t1"
                     :function  "search"
                     :arguments {:keyword_queries ["orders"]}}]]
        output    (fn [{:keys [parts]}]
                    (:result (first (filter #(= :tool-output (:type %)) parts))))]
    (mt/with-dynamic-fn-redefs [metabot-search/search (fn [& _] (swap! searches inc) [])]
      (with-tenant-user! {:disabled_tools ["search"]}
        (testing "the call gets an error and the tool does not run"
          (is (=? {:output #"Tool `search` does not exist\..*"
                   :error  {:class :validation, :code :unknown-tool}}
                  (output (run-turn! :internal responses))))
          (is (= 0 @searches))))
      (with-tenant-user! {:disabled_tools nil}
        (testing "without the limit the same call runs"
          (is (nil? (:error (output (run-turn! :internal responses)))))
          (is (= 1 @searches)))))))

(deftest profile-without-its-terminal-tools-test
  (let [chart-tools ["document_construct_model_chart" "document_construct_sql_chart"]]
    (with-tenant-user! {:disabled_tools chart-tools}
      (testing "the turn ends with an error, without an LLM call"
        (is (=? {:parts    [{:type  :error
                             :error {:message "The tools that this request needs are not available."}}]
                 :requests []}
                (run-turn! :document-generate-content []))))
      (testing "the document editor shows its usual text"
        (mt/with-dynamic-fn-redefs [scope/resolve-user-permissions (constantly scope/all-yes-permissions)
                                    claude/claude                  (fn [_] (throw (ex-info "called" {})))]
          (is (= {:draft_card nil, :description nil, :error "Unable to generate chart content."}
                 (mt/user-http-request api/*current-user-id* :post 200 "metabot/document/generate-content"
                                       {:instructions "Chart the orders"}))))))
    (testing "one chart tool is enough for a turn"
      (with-tenant-user! {:disabled_tools (rest chart-tools)}
        (is (seq (:requests (run-turn! :document-generate-content []))))))))

(deftest tenant-only-takes-tools-away-test
  (with-tenant-user! {:disabled_tools ["no_such_tool" "search"]}
    (testing "a name that no tool has does nothing"
      (is (= (disj (tool-names-without-a-tenant :internal) "search")
             (tool-names :internal))))
    (testing "a tool that the permissions of the user refuse stays refused"
      (letfn [(names-without-sql []
                (binding [scope/*current-user-scope* (scope/user-metabot-perms->scopes
                                                      (assoc scope/all-yes-permissions
                                                             :permission/metabot-sql-generation :no))]
                  (set (keys (profiles/get-tools-for-profile :internal [:permission-write-sql-queries])))))]
        (is (not (contains? (names-without-sql) "create_sql_query")))
        (is (= (disj (mt/with-current-user (mt/user->id :rasta) (names-without-sql)) "search")
               (names-without-sql)))))))

(deftest disabled-tools-of-users-without-a-tenant-test
  (let [without-limits (with-tenant-user! {:disabled_tools nil} (tool-names :internal))]
    (is (contains? without-limits "search"))
    (with-tenant-user! {:disabled_tools ["search" "run_query"]}
      (is (= (disj without-limits "search" "run_query") (tool-names :internal)))
      (doseq [[message user-id] {"a user without a tenant" (mt/user->id :rasta)
                                 "a superuser"             (mt/user->id :crowberto)}]
        (testing message
          (mt/with-current-user user-id
            (is (= without-limits (tool-names :internal)))))))))

(deftest disabled-tools-without-a-license-test
  (with-tenant-user! {:disabled_tools ["search"]}
    (doseq [features [#{:tenants} #{}]]
      (testing features
        (mt/with-premium-features features
          (is (not (contains? (tool-names :internal) "search"))))))))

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
        (is (= {:default_model "eu/claude-sonnet-4-6", :mini_model nil, :disabled_tools nil}
               (tenant-settings/current-tenant-settings)))))))
