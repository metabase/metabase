(ns metabase-enterprise.metabot.doctor.profile-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.profile]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.common :as api]
   [metabase.llm.settings :as llm.settings]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.conversation-title :as conversation-title]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.skills :as skills]
   [metabase.metabot.test-util :as mut]
   [metabase.metabot.usage :as metabot.usage]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private doctor-dir "metabase_enterprise/metabot/doctor")

(deftest doctor-profile-files-test
  (testing "the prompt and the skills are files in the doctor's own directory"
    (let [{:keys [prompt-resource skill-dir]} (profiles/get-profile :doctor)]
      (is (= (str doctor-dir "/prompt.selmer") prompt-resource))
      (is (= (str doctor-dir "/skills") skill-dir))
      (is (some? (io/resource prompt-resource))))))

(defn- render-doctor-prompt [per-request-context]
  (binding [scope/*current-user-scope*              api-scope/unrestricted
            scope/*current-user-metabot-permissions* scope/all-yes-permissions]
    (prompts/build-system-message-content (profiles/get-profile :doctor) per-request-context {} [])))

(deftest doctor-prompt-is-cacheable-test
  (testing "the doctor prompt is not in `metabot/prompts/system/`, so it gets the checks of the templates there here"
    (let [template (slurp (io/resource (str doctor-dir "/prompt.selmer")))]
      (testing "it renders, and does not change with per-request values"
        (let [a (render-doctor-prompt {:current_time "2026-01-01T00:00:00Z" :current_user_info "User: Alice"
                                       :viewing_context "dashboard 1" :recent_views "card 1"})
              b (render-doctor-prompt {:current_time "2026-12-31T23:59:59Z" :current_user_info "User: Bob"
                                       :viewing_context "dashboard 2" :recent_views "card 2"})]
          (is (str/includes? a "You change nothing on this instance"))
          (is (= a b))))
      (testing "it references no per-request variables and has no cache breakpoint"
        (doseq [pattern [#"current_time" #"current_user_info" #"viewing_context" #"recent_views"
                         #"first_day_of_week" #"sql_dialect" #"<<<METABOT_CACHE_BREAKPOINT>>>"]]
          (is (not (re-find pattern template)) (str pattern)))))))

(deftest doctor-profile-needs-the-metabot-doctor-feature-test
  (testing "with the :metabot-doctor token feature, the doctor is available"
    (mt/with-premium-features #{:metabot-doctor}
      (is (profiles/profile-available? :doctor))))
  (testing "without it, the doctor is refused as an unknown profile, also for a superuser"
    (mt/with-premium-features #{}
      (is (not (profiles/profile-available? :doctor)))
      (binding [api/*is-superuser?* true]
        (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Unknown profile$"
                                      (profiles/check-profile-access! :doctor scope/all-yes-permissions)))]
          (is (= {:status-code 400 :profile-id :doctor} (ex-data e))))))))

(deftest doctor-profile-id-is-logged-in-ai-usage-test
  (testing "AI usage rows of a doctor turn keep the profile id"
    (is (= :doctor (metabot.usage/valid-usage-profile-id :doctor)))))

(deftest doctor-tools-need-a-superuser-scope-test
  (testing "a superuser's unrestricted scope set gets the doctor's tools"
    (binding [scope/*current-user-scope* api-scope/unrestricted]
      (is (= #{"instance_status" "database_overview" "database_status" "check_database_connection" "read_resource"
               "load_skill"}
             (set (keys (profiles/get-tools-for-profile :doctor #{})))))))
  (testing "no Metabot permission grants the doctor scope, so only the shared `read_resource` stays"
    (binding [scope/*current-user-scope* (scope/user-metabot-perms->scopes scope/all-yes-permissions)]
      (is (= #{"read_resource" "load_skill"}
             (set (keys (profiles/get-tools-for-profile :doctor #{}))))))))

(defn- catalog-ids
  "The ids of the skills in the catalog of `profile-id` for the current user."
  [profile-id]
  (let [profile (profiles/get-profile profile-id)]
    (set (map :id (:catalog (skills/build-skill-manifest profile (keys (profiles/profile->tools profile #{})) #{}))))))

(deftest doctor-skills-test
  (binding [scope/*current-user-scope* api-scope/unrestricted]
    (testing "the doctor's catalog has the database troubleshooting skills"
      (is (= #{"read-resource" "troubleshoot-db-connection" "troubleshoot-sync-scan"}
             (catalog-ids :doctor))))
    (testing "other profiles do not get them"
      (is (not-any? #{"troubleshoot-db-connection" "troubleshoot-sync-scan"}
                    (catalog-ids :internal))))
    (testing "they are restricted to the doctor, also for a profile that has `database_status`"
      (is (= [:doctor] (:profiles (skills/get-skill :troubleshoot-db-connection))))
      (is (= [:doctor] (:profiles (skills/get-skill :troubleshoot-sync-scan))))
      (is (not-any? #{:troubleshoot-db-connection :troubleshoot-sync-scan}
                    (map :id (skills/skills-for-profile {:name :internal} ["database_status"])))))))

(deftest doctor-profile-needs-a-superuser-test
  (mt/with-premium-features #{:metabot-doctor}
    (let [check! profiles/check-profile-access!]
      (testing "a user with every Metabot permission who is not a superuser gets a 403"
        (binding [api/*is-superuser?* false]
          (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Only admins can use this assistant"
                                        (check! :doctor scope/all-yes-permissions)))]
            (is (= {:status-code 403 :type :metabot/permission-denied} (ex-data e))))))
      (testing "a superuser passes"
        (binding [api/*is-superuser?* true]
          (is (nil? (check! :doctor scope/all-yes-permissions))))))))

(deftest agent-streaming-refuses-doctor-to-non-superuser-test
  (testing "a non-superuser gets a 403 before a turn is saved or the LLM is called"
    (mt/with-premium-features #{:metabot-doctor}
      (mt/with-temporary-setting-values [llm.settings/llm-providers         llm.tu/default-connections
                                         metabot.settings/llm-metabot-provider "openrouter/anthropic/claude-haiku-4-5"]
        (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
          (let [llm-calls       (atom 0)
                conversation-id (str (random-uuid))]
            (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (swap! llm-calls inc) (mut/mock-llm-response []))
                                        conversation-title/ensure-title! (fn [& _] {:status :ready :title "x"})]
              (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
                (is (=? #"Only admins can use this assistant.*"
                        (mt/user-http-request :rasta :post 403 "metabot/agent-streaming"
                                              {:message         "why does sync fail?"
                                               :context         {}
                                               :conversation_id conversation-id
                                               :state           {}
                                               :profile_id      "doctor"})))
                (is (nil? (t2/select-one :model/MetabotConversation :id conversation-id)))
                (is (zero? @llm-calls))))))))))

(deftest agent-streaming-doctor-turn-reads-the-instance-test
  (testing "a superuser's doctor turn gets the doctor prompt and tools, and the model reads the instance status"
    (mt/with-premium-features #{:metabot-doctor}
      (mt/with-temporary-setting-values [llm.settings/llm-providers         llm.tu/default-connections
                                         metabot.settings/llm-metabot-provider "openrouter/anthropic/claude-haiku-4-5"]
        (let [sent      (atom [])
              responses (atom [[{:type :start :id "msg-1"}
                                {:type :tool-input :id "call-1" :function "instance_status" :arguments {}}
                                {:type :usage :model "m" :id "msg-1" :usage {:promptTokens 1 :completionTokens 1}}]
                               [{:type :start :id "msg-2"}
                                {:type :text :text "Nothing failed in the last 7 days."}
                                {:type :usage :model "m" :id "msg-2" :usage {:promptTokens 1 :completionTokens 1}}]])]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [opts]
                                                              (swap! sent conj opts)
                                                              (let [[[parts]] (swap-vals! responses (comp vec rest))]
                                                                (mut/mock-llm-response parts)))
                                      conversation-title/ensure-title! (fn [& _] {:status :ready :title "x"})]
            (mt/with-model-cleanup [:model/AiUsageLog :model/MetabotMessage [:model/MetabotConversation :created_at]]
              (mt/user-http-request :crowberto :post 202 "metabot/agent-streaming"
                                    {:message         "is my instance healthy?"
                                     :context         {}
                                     :conversation_id (str (random-uuid))
                                     :state           {}
                                     :profile_id      "doctor"})
              (is (= 2 (count @sent)))
              (let [first-request (pr-str (first @sent))]
                (is (re-find #"You change nothing on this instance" first-request))
                (is (re-find #"instance_status" first-request)))
              (testing "the tool output reaches the model"
                (is (re-find #"Metabase version: " (pr-str (second @sent))))))))))))
