(ns metabase-enterprise.metabot.doctor.profile-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.profile]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.common :as api]
   [metabase.llm.settings :as llm.settings]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.conversation-title :as conversation-title]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.test-util :as mut]
   [metabase.metabot.usage :as metabot.usage]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest doctor-profile-needs-the-metabot-doctor-feature-test
  (is (= "doctor.selmer" (:prompt-template (profiles/get-profile :doctor))))
  (testing "with the :metabot-doctor token feature, the doctor is available"
    (mt/with-premium-features #{:metabot-doctor}
      (is (profiles/profile-available? :doctor))))
  (testing "without it, the doctor is refused as an unknown profile, also for a superuser"
    (mt/with-premium-features #{}
      (is (not (profiles/profile-available? :doctor)))
      (binding [api/*is-superuser?* true]
        (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Unknown profile$"
                                      (profiles/check-profile-access! :doctor scope/all-yes-permissions nil)))]
          (is (= {:status-code 400 :profile-id :doctor} (ex-data e))))))))

(deftest doctor-profile-id-is-logged-in-ai-usage-test
  (testing "AI usage rows of a doctor turn keep the profile id"
    (is (= :doctor (metabot.usage/valid-usage-profile-id :doctor)))))

(deftest doctor-tools-need-a-superuser-scope-test
  (testing "a superuser's unrestricted scope set gets the doctor's tools"
    (binding [scope/*current-user-scope* api-scope/unrestricted]
      (is (= #{"instance_status"}
             (set (keys (profiles/get-tools-for-profile :doctor #{})))))))
  (testing "no Metabot permission grants the doctor scope"
    (binding [scope/*current-user-scope* (scope/user-metabot-perms->scopes scope/all-yes-permissions)]
      (is (empty? (profiles/get-tools-for-profile :doctor #{}))))))

(deftest doctor-profile-needs-a-superuser-test
  (mt/with-premium-features #{:metabot-doctor}
    (let [check! #(profiles/check-profile-access! :doctor scope/all-yes-permissions nil)]
      (testing "a user with every Metabot permission who is not a superuser gets a 403"
        (binding [api/*is-superuser?* false]
          (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Only admins can use this assistant" (check!)))]
            (is (= {:status-code 403 :type :metabot/permission-denied :error-code "permission_denied"}
                   (ex-data e))))))
      (testing "a superuser passes"
        (binding [api/*is-superuser?* true]
          (is (nil? (check!))))))))

(deftest doctor-profile-needs-a-private-conversation-test
  (mt/with-premium-features #{:metabot-doctor}
    (mt/with-temp [:model/MetabotConversation {others :id} {:user_id (mt/user->id :rasta)}
                   :model/MetabotConversation {own :id}    {:user_id (mt/user->id :crowberto)}]
      (binding [api/*is-superuser?*   true
                api/*current-user-id* (mt/user->id :crowberto)]
        (testing "a superuser gets a 403 in a conversation that another user can read"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nobody else can read"
                                (profiles/check-profile-access! :doctor scope/all-yes-permissions others))))
        (testing "a superuser passes in their own private conversation and in a new one"
          (is (nil? (profiles/check-profile-access! :doctor scope/all-yes-permissions own)))
          (is (nil? (profiles/check-profile-access! :doctor scope/all-yes-permissions (str (random-uuid))))))
        (testing "other profiles still run in a conversation that another user can read"
          (is (nil? (profiles/check-profile-access! :internal scope/all-yes-permissions others))))))))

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
                (is (=? {:message    "Only admins can use this assistant."
                         :error-code "permission_denied"}
                        (mt/user-http-request :rasta :post 403 "metabot/agent-streaming"
                                              {:message         "why does sync fail?"
                                               :context         {}
                                               :conversation_id conversation-id
                                               :state           {}
                                               :profile_id      "doctor"})))
                (is (nil? (t2/select-one :model/MetabotConversation :id conversation-id)))
                (is (zero? @llm-calls))))))))))

(deftest agent-streaming-refuses-doctor-in-another-users-conversation-test
  (testing "a superuser gets a 403 for a doctor turn in a non-admin's conversation, and nothing is saved in it"
    (mt/with-premium-features #{:metabot-doctor}
      (mt/with-temporary-setting-values [llm.settings/llm-providers         llm.tu/default-connections
                                         metabot.settings/llm-metabot-provider "openrouter/anthropic/claude-haiku-4-5"]
        (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :rasta)}]
          (let [llm-calls (atom 0)]
            (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (swap! llm-calls inc) (mut/mock-llm-response []))
                                        conversation-title/ensure-title! (fn [& _] {:status :ready :title "x"})]
              (is (=? {:message    #".*nobody else can read.*"
                       :error-code "permission_denied"}
                      (mt/user-http-request :crowberto :post 403 "metabot/agent-streaming"
                                            {:message         "is this instance healthy?"
                                             :context         {}
                                             :conversation_id conversation-id
                                             :state           {}
                                             :profile_id      "doctor"})))
              (is (zero? (t2/count :model/MetabotMessage :conversation_id conversation-id)))
              (is (zero? @llm-calls)))))))))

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
                                {:type :text :text "The license has the doctor feature."}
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
