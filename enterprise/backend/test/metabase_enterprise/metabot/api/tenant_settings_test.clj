(ns metabase-enterprise.metabot.api.tenant-settings-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.api-scope.core :as api-scope]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.tenant-settings :as tenant-settings]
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

(defn- settings-of
  "The answer of the API for the tenant with `tenant-id` when only `settings` are set."
  [tenant-id settings]
  (merge {:tenant_id          tenant-id
          :default_model      nil
          :mini_model         nil
          :chat_system_prompt nil
          :nlq_system_prompt  nil
          :sql_system_prompt  nil
          :disabled_tools     nil}
         settings))

(deftest requires-superuser-test
  (do-with-tenant!
   (fn [tenant-id]
     (is (= "You don't have permissions to do that."
            (mt/user-http-request :rasta :get 403 base-url)
            (mt/user-http-request :rasta :get 403 (str base-url "/tools"))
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
         (is (= (settings-of tenant-id {:default_model "eu/claude-sonnet-4-6"})
                (put! {:default_model "eu/claude-sonnet-4-6"})))
         (is (= (settings-of tenant-id {:default_model "eu/claude-sonnet-4-6", :mini_model "eu/claude-haiku-4-5"})
                (put! {:mini_model "eu/claude-haiku-4-5"}))))
       (testing "null resets"
         (is (= (settings-of tenant-id {:mini_model "eu/claude-haiku-4-5"})
                (put! {:default_model nil}))))
       (testing "the list has the stored values"
         (is (= [(settings-of tenant-id {:mini_model "eu/claude-haiku-4-5"})]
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

(deftest update-tenant-prompts-test
  (do-with-tenant!
   (fn [tenant-id]
     (let [put!   #(mt/user-http-request :crowberto :put 200 (url tenant-id) %)
           models {:default_model "eu/claude-sonnet-4-6", :mini_model "eu/claude-haiku-4-5"}
           texts  {:chat_system_prompt "Answer in French.\n\nBe brief."
                   :nlq_system_prompt  "Prefer bar charts."
                   :sql_system_prompt  "Uppercase keywords."}]
       (testing "a text can be the first setting of a tenant"
         (is (= (settings-of tenant-id (select-keys texts [:chat_system_prompt]))
                (put! (select-keys texts [:chat_system_prompt])))))
       (testing "models do not change the texts"
         (is (= (settings-of tenant-id (merge models (select-keys texts [:chat_system_prompt])))
                (put! models))))
       (testing "texts do not change the models"
         (is (= (settings-of tenant-id (merge models texts))
                (put! (dissoc texts :chat_system_prompt)))))
       (testing "the list has the texts"
         (is (= [(settings-of tenant-id (merge models texts))]
                (filter #(= tenant-id (:tenant_id %)) (mt/user-http-request :crowberto :get 200 base-url)))))
       (testing "null removes only that text"
         (is (= (settings-of tenant-id (merge models (dissoc texts :nlq_system_prompt)))
                (put! {:nlq_system_prompt nil}))))
       (testing "a blank text is refused"
         (doseq [column (keys texts)
                 blank  ["" " \n"]]
           (is (=? {:errors {column string?}}
                   (mt/user-http-request :crowberto :put 400 (url tenant-id) {column blank})))))))))

(deftest update-tenant-prompts-applies-at-once-test
  (do-with-tenant!
   (fn [tenant-id]
     (mt/with-temp [:model/User {user-id :id} {:tenant_id tenant-id}]
       (letfn [(tenant-user-prompt []
                 (mt/with-current-user user-id
                   (:chat_system_prompt (tenant-settings/current-tenant-prompts))))]
         (is (nil? (tenant-user-prompt)))
         (mt/user-http-request :crowberto :put 200 (url tenant-id) {:chat_system_prompt "Answer in French."})
         (is (= "Answer in French." (tenant-user-prompt)))
         (mt/user-http-request :crowberto :put 200 (url tenant-id) {:chat_system_prompt nil})
         (is (nil? (tenant-user-prompt))))))))

(deftest tool-catalog-test
  (do-with-tenant!
   (fn [_tenant-id]
     (let [tools      (mt/user-http-request :crowberto :get 200 (str base-url "/tools"))
           tool-names (map :name tools)]
       (testing "each name is there once, in order, with a description"
         (is (= (sort (distinct tool-names)) tool-names))
         (is (every? (comp seq :description) tools)))
       (testing "the tools of the profiles for tenant users"
         (is (= #{}
                (reduce disj
                        #{"search" "read_resource" "run_query" "create_sql_query" "retrieve_library_entities"
                          "static_viz" "document_construct_sql_chart" "set_research_name"}
                        tool-names))))
       (testing "not the tools that cannot be disabled, nor those of the doctor"
         (is (not-any? #{"load_skill" "ask_for_sql_clarification" "instance_status" "read_logs" "search_docs"}
                       tool-names)))))))

(deftest update-tenant-disabled-tools-test
  (do-with-tenant!
   (fn [tenant-id]
     (let [put!   #(mt/user-http-request :crowberto :put 200 (url tenant-id) %)
           others {:default_model "eu/claude-sonnet-4-6", :chat_system_prompt "Answer in French."}]
       (put! others)
       (testing "a list is saved without duplicates, and models and texts do not change"
         (is (= (settings-of tenant-id (assoc others :disabled_tools ["search" "run_query"]))
                (put! {:disabled_tools ["search" "run_query" "search"]}))))
       (testing "models and texts do not change the list"
         (is (= (settings-of tenant-id (assoc others :mini_model "eu/claude-haiku-4-5"
                                              :disabled_tools ["search" "run_query"]))
                (put! {:mini_model "eu/claude-haiku-4-5"}))))
       (testing "the list of tenants has it"
         (is (= [["search" "run_query"]]
                (keep #(when (= tenant-id (:tenant_id %)) (:disabled_tools %))
                      (mt/user-http-request :crowberto :get 200 base-url)))))
       (testing "an empty list and null both remove the limits"
         (doseq [nothing [[] nil]]
           (put! {:disabled_tools ["search"]})
           (is (= (settings-of tenant-id (assoc others :mini_model "eu/claude-haiku-4-5"))
                  (put! {:disabled_tools nothing})))
           (is (nil? (t2/select-one-fn :disabled_tools :metabot_tenant_settings :tenant_id tenant-id)))))))))

(deftest update-tenant-disabled-tools-validation-test
  (do-with-tenant!
   (fn [tenant-id]
     (testing "a name that is not in the catalog"
       (doseq [tool-name ["no_such_tool" "load_skill" "ask_for_sql_clarification"]]
         (is (= (str "Unknown Metabot tool: " tool-name)
                (mt/user-http-request :crowberto :put 400 (url tenant-id) {:disabled_tools ["search" tool-name]})))))
     (testing "a blank name"
       (is (=? {:errors {:disabled_tools some?}}
               (mt/user-http-request :crowberto :put 400 (url tenant-id) {:disabled_tools [""]}))))
     (is (not (t2/exists? :model/MetabotTenantSettings :tenant_id tenant-id)))
     (testing "a stored name of a tool that no longer exists does not block a save, and can be removed"
       (t2/insert! :model/MetabotTenantSettings {:tenant_id tenant-id, :disabled_tools ["removed_tool"]})
       (is (=? {:disabled_tools ["removed_tool" "search"]}
               (mt/user-http-request :crowberto :put 200 (url tenant-id) {:disabled_tools ["removed_tool" "search"]})))
       (is (=? {:disabled_tools ["search"]}
               (mt/user-http-request :crowberto :put 200 (url tenant-id) {:disabled_tools ["search"]})))
       (is (= "Unknown Metabot tool: removed_tool"
              (mt/user-http-request :crowberto :put 400 (url tenant-id) {:disabled_tools ["removed_tool"]})))))))

(deftest update-tenant-disabled-tools-applies-at-once-test
  (do-with-tenant!
   (fn [tenant-id]
     (mt/with-temp [:model/User {user-id :id} {:tenant_id tenant-id}]
       (letfn [(search-offered? []
                 (mt/with-current-user user-id
                   (binding [scope/*current-user-scope* api-scope/unrestricted]
                     (contains? (profiles/get-tools-for-profile :internal []) "search"))))]
         (is (true? (search-offered?)))
         (mt/user-http-request :crowberto :put 200 (url tenant-id) {:disabled_tools ["search"]})
         (is (false? (search-offered?)))
         (mt/user-http-request :crowberto :put 200 (url tenant-id) {:disabled_tools nil})
         (is (true? (search-offered?))))))))
