(ns metabase-enterprise.metabot.usage-test
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.metabot.models.metabot-group-limit :as group-limit]
   [metabase-enterprise.metabot.usage :as ee.usage]
   [metabase.api.common :as api]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.conversation-title :as conversation-title]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.test-util :as mut]
   [metabase.metabot.usage :as usage]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- insert-usage!
  "Insert a test ai_usage_log row for the given user with the specified total_tokens."
  ([user-id total-tokens]
   (insert-usage! user-id total-tokens nil))
  ([user-id total-tokens tenant-id]
   (t2/insert! :model/AiUsageLog
               (cond-> {:source            "test"
                        :model             "test/model"
                        :prompt_tokens     0
                        :completion_tokens 0
                        :total_tokens      total-tokens
                        :user_id           user-id}
                 tenant-id (assoc :tenant_id tenant-id)))))

(defn- cleanup-test-usage! [user-id]
  (t2/delete! :model/AiUsageLog :user_id user-id :source "test"))

(deftest ^:parallel valid-usage-profile-id-test
  (is (= "internal" (ee.usage/valid-usage-profile-id "internal")))
  (is (= :slackbot (ee.usage/valid-usage-profile-id :slackbot)))
  (is (nil? (ee.usage/valid-usage-profile-id "metabot-1"))))

;;; ------------------------------------------------ log-ai-usage! ------------------------------------------------

(deftest log-ai-usage!-records-usage-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! inserts a row into ai_usage_log"
      (let [user-id (mt/user->id :rasta)]
        (mt/with-test-user :rasta
          (let [before-count (t2/count :model/AiUsageLog :user_id user-id :source "metabot_agent")
                usage-log-id (usage/log-ai-usage!
                              {:source            "metabot_agent"
                               :model             "openrouter-1/anthropic/claude-test"
                               :provider          "openrouter"
                               :model-name        "anthropic/claude-test"
                               :prompt-tokens     100
                               :completion-tokens 50
                               :ai-proxied        true})]
            (try
              (is (= (inc before-count)
                     (t2/count :model/AiUsageLog :user_id user-id :source "metabot_agent")))
              (let [row (t2/select-one :model/AiUsageLog :user_id user-id :source "metabot_agent"
                                       {:order-by [[:id :desc]]})]
                (testing "it returns the id of the row"
                  (is (= (:id row) usage-log-id)))
                (is (= "openrouter-1/anthropic/claude-test" (:model row)))
                (is (= "openrouter" (:provider row)))
                (is (= "anthropic/claude-test" (:model_name row)))
                (is (= 100 (:prompt_tokens row)))
                (is (= 50 (:completion_tokens row)))
                (is (= 150 (:total_tokens row)))
                (is (= user-id (:user_id row)))
                (is (true? (:ai_proxied row))))
              (finally
                (t2/delete! :model/AiUsageLog :user_id user-id :source "metabot_agent")))))))))

(deftest log-ai-usage!-skips-intent-classification-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! skips user-intent-classification source"
      (let [user-id (mt/user->id :rasta)]
        (mt/with-test-user :rasta
          (let [before-count (t2/count :model/AiUsageLog :user_id user-id
                                       :source "user-intent-classification")]
            (is (nil? (usage/log-ai-usage!
                       {:source            "user-intent-classification"
                        :model             "anthropic/claude-test"
                        :prompt-tokens     10
                        :completion-tokens 5})))
            (is (= before-count
                   (t2/count :model/AiUsageLog :user_id user-id
                             :source "user-intent-classification")))))))))

(deftest log-ai-usage!-defaults-user-id-from-binding-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! uses api/*current-user-id* when user-id not provided"
      (let [user-id (mt/user->id :rasta)]
        (mt/with-test-user :rasta
          (usage/log-ai-usage!
           {:source            "document_generate_content"
            :model             "test/model"
            :prompt-tokens     1
            :completion-tokens 1})
          (try
            (let [row (t2/select-one :model/AiUsageLog :source "document_generate_content"
                                     {:order-by [[:id :desc]]})]
              (is (= user-id (:user_id row))))
            (finally
              (t2/delete! :model/AiUsageLog :source "document_generate_content"))))))))

(deftest log-ai-usage!-converts-profile-id-keyword-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! converts keyword profile-id to string"
      (mt/with-test-user :rasta
        (usage/log-ai-usage!
         {:source            "example_question_generation_batch"
          :model             "test/model"
          :prompt-tokens     1
          :completion-tokens 1
          :profile-id        :internal})
        (try
          (let [row (t2/select-one :model/AiUsageLog :source "example_question_generation_batch"
                                   {:order-by [[:id :desc]]})]
            (is (= "internal" (:profile_id row))))
          (finally
            (t2/delete! :model/AiUsageLog :source "example_question_generation_batch")))))))

(deftest log-ai-usage!-explicit-user-id-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! uses explicitly passed user-id over bound value"
      (let [crowberto-id (mt/user->id :crowberto)]
        (mt/with-test-user :rasta
          (usage/log-ai-usage!
           {:source            "slack"
            :model             "test/model"
            :prompt-tokens     1
            :completion-tokens 1
            :user-id           crowberto-id})
          (try
            (let [row (t2/select-one :model/AiUsageLog :source "slack"
                                     {:order-by [[:id :desc]]})]
              (is (= crowberto-id (:user_id row))))
            (finally
              (t2/delete! :model/AiUsageLog :source "slack"))))))))

(deftest log-ai-usage!-ai-proxied-defaults-to-nil-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! stores nil for ai_proxied when not provided"
      (mt/with-test-user :rasta
        (usage/log-ai-usage!
         {:source            "oss-sql-gen"
          :model             "test/model"
          :prompt-tokens     1
          :completion-tokens 1})
        (try
          (let [row (t2/select-one :model/AiUsageLog :source "oss-sql-gen"
                                   {:order-by [[:id :desc]]})]
            (is (nil? (:ai_proxied row))))
          (finally
            (t2/delete! :model/AiUsageLog :source "oss-sql-gen")))))))

(deftest log-ai-usage!-records-tenant-id-of-current-user-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! records the tenant_id of the current user when no tenant-id is given"
      (mt/with-temp [:model/Tenant {tenant-id :id} {}
                     :model/User   {user-id :id}   {:tenant_id tenant-id}]
        (try
          (mt/with-current-user user-id
            (usage/log-ai-usage!
             {:source            "metabot_agent"
              :model             "test/model"
              :prompt-tokens     1
              :completion-tokens 1}))
          (is (= [tenant-id]
                 (t2/select-fn-vec :tenant_id :model/AiUsageLog :user_id user-id)))
          (finally
            (t2/delete! :model/AiUsageLog :user_id user-id)))))))

(deftest log-ai-usage!-throws-on-unknown-source-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! throws when source is not in the known set"
      (mt/with-test-user :rasta
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Unknown ai_usage_log source"
             (usage/log-ai-usage!
              {:source            "made-up-source"
               :model             "test/model"
               :prompt-tokens     1
               :completion-tokens 1})))))))

(deftest log-ai-usage!-throws-on-unknown-profile-id-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! throws when profile-id is not in the known set"
      (mt/with-test-user :rasta
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Unknown ai_usage_log profile-id"
             (usage/log-ai-usage!
              {:source            "metabot_agent"
               :model             "test/model"
               :prompt-tokens     1
               :completion-tokens 1
               :profile-id        :made-up-profile})))))))

(deftest log-ai-usage!-records-cache-tokens-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! persists cache_creation_tokens / cache_read_tokens as a breakdown of prompt-tokens"
      ;; Caller passes prompt-tokens already inclusive of cache_creation + cache_read
      ;; (the LLM adapter pre-sums to match OpenAI semantics).
      ;; 2100 = 100 fresh + 400 cache_creation + 1600 cache_read.
      (mt/with-test-user :rasta
        (let [model "anthropic/claude-cache-tokens-test"]
          (usage/log-ai-usage!
           {:source                "metabot_agent"
            :model                 model
            :prompt-tokens         2100
            :completion-tokens     50
            :cache-creation-tokens 400
            :cache-read-tokens     1600})
          (try
            (let [row (t2/select-one :model/AiUsageLog :source "metabot_agent" :model model
                                     {:order-by [[:id :desc]]})]
              (is (= 2100 (:prompt_tokens row)))
              (is (= 400  (:cache_creation_tokens row)))
              (is (= 1600 (:cache_read_tokens row)))
              (testing "total_tokens = prompt + completion (prompt already includes cache breakdown)"
                (is (= 2150 (:total_tokens row)))))
            (finally
              (t2/delete! :model/AiUsageLog :source "metabot_agent" :model model))))))))

(deftest log-ai-usage!-cache-tokens-default-to-zero-test
  (mt/with-premium-features #{:ai-controls}
    (testing "log-ai-usage! defaults cache token columns to 0 when not provided"
      (mt/with-test-user :rasta
        (let [model "anthropic/claude-cache-tokens-default-test"]
          (usage/log-ai-usage!
           {:source            "metabot_agent"
            :model             model
            :prompt-tokens     1
            :completion-tokens 1})
          (try
            (let [row (t2/select-one :model/AiUsageLog :source "metabot_agent" :model model
                                     {:order-by [[:id :desc]]})]
              (is (= 0 (:cache_creation_tokens row)))
              (is (= 0 (:cache_read_tokens row))))
            (finally
              (t2/delete! :model/AiUsageLog :source "metabot_agent" :model model))))))))

(deftest conversation-title-call-logs-its-own-source-test
  (ee.usage/clear-limit-cache!)
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider "openrouter/anthropic/claude-haiku-4-5"]
    (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
      (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :rasta)}]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter (constantly (mut/mock-llm-response
                                                                       [{:type :tool-input :id "call-1" :function "json"
                                                                         :arguments {:title "Orders by month"}}
                                                                        {:type :usage :id "msg-1"
                                                                         :usage {:promptTokens     900
                                                                                 :completionTokens 30}}]))]
          (try
            (is (= "Orders by month"
                   (#'conversation-title/generate! conversation-id {:audience :internal, :profile-id :internal}
                                                   "Show orders by month")))
            (is (= [{:source "conversation_title", :profile_id "internal"}]
                   (t2/select [:model/AiUsageLog :source :profile_id] :conversation_id conversation-id)))
            (finally
              (t2/delete! :model/AiUsageLog :conversation_id conversation-id))))))))

(deftest generate-call-logs-its-own-source-test
  (testing "generate logs its LLM calls under the custom_expression_generate source"
    (ee.usage/clear-limit-cache!)
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider "openrouter/anthropic/claude-haiku-4-5"]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter (constantly (mut/mock-llm-response
                                                                       [{:type :tool-input :id "call-1" :function "json"
                                                                         :arguments {:expression "Average([Total])"
                                                                                     :name       "Average total"}}
                                                                        {:type :usage :id "msg-1"
                                                                         :usage {:promptTokens     700
                                                                                 :completionTokens 20}}]))]
          (mt/with-model-cleanup [:model/AiUsageLog :model/User]
            (let [[{user-id :id}] (user/create-users! [{:email (mt/random-email)}])]
              (is (= {:expression "Average([Total])" :name "Average total"}
                     (mt/user-http-request user-id :post 200 "custom-expression/generate"
                                           {:mode        "aggregation"
                                            :prompt      "average total"
                                            :columns     [{:name "[Total]" :type "number"}]
                                            :database_id (mt/id)})))
              (is (= ["custom_expression_generate"]
                     (t2/select-fn-vec :source :model/AiUsageLog :user_id user-id))))))))))

(deftest generate-checks-message-limit-on-each-request-test
  (testing "generate refuses a request right after one that reaches the message limit"
    (mt/with-premium-features #{:ai-controls}
      (ee.usage/clear-limit-cache!)
      (mt/with-temporary-setting-values [metabot-limit-unit            "messages"
                                         metabot-quota-reached-message "test limit reached"]
        (mt/with-temp [:model/MetabotGroupLimit _ {:group_id (u/the-id (perms/all-users-group)) :max_usage 1}]
          (mut/with-fake-llm! [sent {:expression "Average([Total])" :name "Average total"}]
            (t2/with-transaction [_conn nil {:rollback-only true}]
              (let [[{user-id :id}] (user/create-users! [{:email (mt/random-email)}])
                    generate!       #(mt/user-http-request user-id :post % "custom-expression/generate"
                                                           {:mode        "aggregation"
                                                            :prompt      "average total"
                                                            :columns     [{:name "[Total]" :type "number"}]
                                                            :database_id (mt/id)})]
                (is (= {:expression "Average([Total])" :name "Average total"}
                       (generate! 200)))
                (is (=? {:message "test limit reached"}
                        (generate! 429)))
                (is (= 1 (count @sent)))))))))))

;;; ------------------------------------------ check-usage-limits! ------------------------------------------

(deftest no-limits-configured-returns-nil-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (testing "check-usage-limits! returns nil when no limits are configured"
      (mt/with-test-user :rasta
        (is (nil? (usage/check-usage-limits!)))))))

(deftest instance-limit-nil-max-usage-returns-nil-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (testing "Instance limit with nil max_usage means unlimited"
      (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage nil}]
        (let [user-id (mt/user->id :rasta)]
          (insert-usage! user-id 999999)
          (try
            (mt/with-test-user :rasta
              (is (nil? (usage/check-usage-limits!))))
            (finally
              (cleanup-test-usage! user-id))))))))

(deftest instance-limit-under-returns-nil-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (testing "Instance limit: under limit returns nil"
      (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage 999999999}]
        (mt/with-test-user :rasta
          (is (nil? (usage/check-usage-limits!))))))))

(deftest instance-limit-exceeded-returns-message-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (mt/with-temporary-setting-values [metabot-quota-reached-message "test limit reached"]
      (testing "Instance limit: at/over limit returns quota message"
        (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage 100}]
          (let [user-id (mt/user->id :rasta)]
            (insert-usage! user-id 150000000)
            (try
              (mt/with-test-user :rasta
                (is (= "test limit reached" (usage/check-usage-limits!))))
              (finally
                (cleanup-test-usage! user-id)))))))))

(deftest instance-limit-exactly-at-limit-returns-message-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (mt/with-temporary-setting-values [metabot-quota-reached-message "test limit reached"]
      (testing "Instance limit: exactly at limit returns quota message (>= check)"
        (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage 100}]
          (let [user-id (mt/user->id :rasta)]
            (insert-usage! user-id 100000000)
            (try
              (mt/with-test-user :rasta
                (is (= "test limit reached" (usage/check-usage-limits!))))
              (finally
                (cleanup-test-usage! user-id)))))))))

(deftest token-limit-leaves-cache-read-tokens-out-test
  (mt/with-premium-features #{:ai-controls}
    (mt/with-temporary-setting-values [metabot-quota-reached-message "test limit reached"]
      (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage 100}]
        (let [user-id (mt/user->id :rasta)
              insert! (fn [cache-columns]
                        (t2/insert! :model/AiUsageLog
                                    (merge {:source            "test"
                                            :model             "test/model"
                                            :prompt_tokens     140000000
                                            :completion_tokens 10000000
                                            :total_tokens      150000000
                                            :user_id           user-id}
                                           cache-columns)))
              check   (fn []
                        (ee.usage/clear-limit-cache!)
                        (mt/with-test-user :rasta
                          (usage/check-usage-limits!)))]
          (try
            (testing "tokens read from the cache do not count against a token limit"
              (insert! {:cache_read_tokens 100000000})
              (is (nil? (check))))
            (testing "tokens written to the cache count"
              (cleanup-test-usage! user-id)
              (insert! {:cache_creation_tokens 100000000 :cache_read_tokens 0})
              (is (= "test limit reached" (check))))
            (testing "a row without cache counts is counted in full"
              (cleanup-test-usage! user-id)
              (insert! {})
              (is (= "test limit reached" (check))))
            (finally
              (cleanup-test-usage! user-id))))))))

;;; ------------------------------------------ Tenant limit tests ------------------------------------------

(deftest tenant-limit-exceeded-returns-message-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (mt/with-temporary-setting-values [metabot-quota-reached-message "test limit reached"]
      (testing "Tenant limit: over limit returns quota message"
        (mt/with-temp [:model/Tenant {tenant-id :id} {}
                       :model/MetabotInstanceLimit _ {:tenant_id tenant-id :max_usage 50}]
          (let [user-id (mt/user->id :rasta)]
            (insert-usage! user-id 100000000 tenant-id)
            (try
              (binding [api/*current-user-id* user-id
                        api/*current-user*    (delay {:tenant_id tenant-id})]
                (is (= "test limit reached" (usage/check-usage-limits!))))
              (finally
                (cleanup-test-usage! user-id)))))))))

(deftest tenant-limit-nil-max-usage-returns-nil-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (testing "Tenant limit with nil max_usage means unlimited"
      (mt/with-temp [:model/Tenant {tenant-id :id} {}
                     :model/MetabotInstanceLimit _ {:tenant_id tenant-id :max_usage nil}]
        (let [user-id (mt/user->id :rasta)]
          (insert-usage! user-id 999999 tenant-id)
          (try
            (binding [api/*current-user-id* user-id
                      api/*current-user*    (delay {:tenant_id tenant-id})]
              (is (nil? (usage/check-usage-limits!))))
            (finally
              (cleanup-test-usage! user-id))))))))

(deftest no-tenant-skips-tenant-check-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (testing "User without a tenant skips tenant limit check"
      (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage 999999999}]
        (mt/with-test-user :rasta
          (is (nil? (usage/check-usage-limits!))))))))

;;; ------------------------------------------ User group limit tests ------------------------------------------

(deftest user-group-limit-exceeded-returns-message-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (mt/with-temporary-setting-values [metabot-quota-reached-message "test limit reached"]
      (testing "User group limit: user over their group limit returns message"
        (let [user-id (mt/user->id :rasta)]
          (mt/with-temp [:model/MetabotGroupLimit _ {:group_id (u/the-id (perms/all-users-group)) :max_usage 50}]
            (insert-usage! user-id 100000000)
            (try
              (mt/with-test-user :rasta
                (is (= "test limit reached" (usage/check-usage-limits!))))
              (finally
                (cleanup-test-usage! user-id)))))))))

(deftest user-group-limit-takes-max-across-groups-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (mt/with-temporary-setting-values [metabot-quota-reached-message "test limit reached"]
      (testing "User group limit: takes the max limit across all groups the user is in"
        (mt/with-temp [:model/User                       {user-id :id} {}
                       :model/PermissionsGroup           {g1 :id}      {:name "Low limit group"}
                       :model/PermissionsGroup           {g2 :id}      {:name "High limit group"}
                       :model/PermissionsGroupMembership _             {:group_id g1 :user_id user-id}
                       :model/PermissionsGroupMembership _             {:group_id g2 :user_id user-id}
                       :model/MetabotGroupLimit          _             {:group_id  (u/the-id (perms/all-users-group))
                                                                        :max_usage 1}
                       :model/MetabotGroupLimit          _             {:group_id g1 :max_usage 2}
                       :model/MetabotGroupLimit          _             {:group_id g2 :max_usage 3}]
          (try
            (is (= 3 (group-limit/limit-for-user user-id)))
            (mt/with-current-user user-id
              (testing "usage below the highest limit passes"
                (insert-usage! user-id 2000000)
                (is (nil? (usage/check-usage-limits!))))
              (testing "usage at the highest limit returns the quota message"
                (insert-usage! user-id 1000000)
                (ee.usage/clear-limit-cache!)
                (is (= "test limit reached" (usage/check-usage-limits!)))))
            (finally
              (cleanup-test-usage! user-id))))))))

(deftest user-group-null-limit-means-unlimited-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (mt/with-temporary-setting-values [metabot-quota-reached-message "test limit reached"]
      (testing "User group limit: if any of the user's groups has no limit configured, user is unlimited"
        (mt/with-temp [:model/User                       {user-id :id} {}
                       :model/PermissionsGroup           {group-id :id} {:name "Limited group"}
                       :model/PermissionsGroupMembership _              {:group_id group-id :user_id user-id}
                       :model/MetabotGroupLimit          _              {:group_id  (u/the-id (perms/all-users-group))
                                                                         :max_usage 1}
                       :model/MetabotGroupLimit          _              {:group_id group-id :max_usage 1}]
          (insert-usage! user-id 5000000)
          (try
            (mt/with-current-user user-id
              (testing "every group has a limit, so the user is blocked"
                (is (= "test limit reached" (usage/check-usage-limits!))))
              (testing "one group without a limit makes the user unlimited"
                (t2/delete! :model/MetabotGroupLimit :group_id group-id)
                (ee.usage/clear-limit-cache!)
                (is (nil? (group-limit/limit-for-user user-id)))
                (is (nil? (usage/check-usage-limits!)))))
            (finally
              (cleanup-test-usage! user-id))))))))

(deftest user-group-no-limit-configured-returns-nil-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (testing "User with no group limits configured returns nil"
      (let [user-id (mt/user->id :rasta)]
        (insert-usage! user-id 999999)
        (try
          (mt/with-test-user :rasta
            (is (nil? (usage/check-usage-limits!))))
          (finally
            (cleanup-test-usage! user-id)))))))

;;; ------------------------------------------ Messages limit type ------------------------------------------

;;; A message limit counts agent loops, not LLM calls: the calls of one loop share a `request_id`, and only the
;;; sources of a chat or Slack turn count. See `usage-message-count` in `metabase-enterprise.metabot.db`.

(def ^:private message-test-model "test/messages")

(defn- insert-llm-call!
  "Insert the ai_usage_log row of one LLM call from `source` in the agent loop `request-id`, for `user-id`."
  [user-id source request-id]
  (t2/insert! :model/AiUsageLog {:source            source
                                 :model             message-test-model
                                 :request_id        request-id
                                 :prompt_tokens     0
                                 :completion_tokens 0
                                 :total_tokens      1
                                 :user_id           user-id}))

(defn- cleanup-llm-calls! [user-id]
  (t2/delete! :model/AiUsageLog :user_id user-id :model message-test-model))

(defn- check-message-limit!
  "The verdict of `check-usage-limits!` for rasta's call in the loop `request-id`, under an instance message limit of
  `max-usage` with the quota message \"test limit reached\". The cache is cleared first, so the verdict is fresh."
  [max-usage request-id]
  (ee.usage/clear-limit-cache!)
  (mt/with-temporary-setting-values [metabot-limit-unit            "messages"
                                     metabot-quota-reached-message "test limit reached"]
    (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage max-usage}]
      (mt/with-test-user :rasta
        (usage/check-usage-limits! request-id)))))

(deftest message-sources-are-known-test
  (is (set/subset? @#'ee.usage/message-sources @#'ee.usage/known-sources)))

(deftest messages-limit-counts-agent-loops-not-llm-calls-test
  (mt/with-premium-features #{:ai-controls}
    (let [user-id (mt/user->id :rasta)]
      (try
        (testing "three LLM calls of one chat loop count as one message"
          (dotimes [_ 3]
            (insert-llm-call! user-id "metabot_agent" "loop-1"))
          (is (nil? (check-message-limit! 2 nil))))
        (testing "a Slack loop counts as a message too, and the limit is reached at the count"
          (insert-llm-call! user-id "slackbot" "loop-2")
          (is (= "test limit reached" (check-message-limit! 2 nil))))
        (testing "a document generation counts as a message"
          (insert-llm-call! user-id "document_generate_content" "document-1")
          (is (= "test limit reached" (check-message-limit! 3 nil))))
        (testing "a custom expression generation counts as a message"
          (insert-llm-call! user-id "custom_expression_generate" "formula-1")
          (is (= "test limit reached" (check-message-limit! 4 nil))))
        (finally
          (cleanup-llm-calls! user-id))))))

(deftest messages-limit-ignores-other-sources-test
  (mt/with-premium-features #{:ai-controls}
    (let [user-id (mt/user->id :rasta)]
      (try
        (testing "a title, an example-question and an interestingness loop add nothing to the count"
          (insert-llm-call! user-id "conversation_title" "title-1")
          (insert-llm-call! user-id "example_question_generation_batch" "examples-1")
          (insert-llm-call! user-id "contextual_interestingness" "interest-1")
          (is (nil? (check-message-limit! 1 nil))))
        (testing "a row without a request_id adds nothing either"
          (insert-llm-call! user-id "metabot_agent" nil)
          (is (nil? (check-message-limit! 1 nil))))
        (finally
          (cleanup-llm-calls! user-id))))))

(deftest messages-limit-leaves-the-calling-loop-out-test
  (mt/with-premium-features #{:ai-controls}
    (let [user-id (mt/user->id :rasta)]
      (try
        (insert-llm-call! user-id "metabot_agent" "loop-1")
        (insert-llm-call! user-id "metabot_agent" "loop-2")
        (testing "at the limit, a later call of a counted loop still runs"
          (is (nil? (check-message-limit! 2 "loop-2"))))
        (testing "a call outside any loop, and the first call of a new loop, are blocked"
          (is (= "test limit reached" (check-message-limit! 2 nil)))
          (is (= "test limit reached" (check-message-limit! 2 "loop-3"))))
        (testing "the verdict of one loop is not served to another: loop-2 fits, then loop-3 is blocked, uncached"
          (ee.usage/clear-limit-cache!)
          (mt/with-temporary-setting-values [metabot-limit-unit            "messages"
                                             metabot-quota-reached-message "test limit reached"]
            (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage 2}]
              (mt/with-test-user :rasta
                (is (nil? (usage/check-usage-limits! "loop-2")))
                (is (= "test limit reached" (usage/check-usage-limits! "loop-3")))))))
        (finally
          (cleanup-llm-calls! user-id))))))

;;; ------------------------------------------ Custom quota message ------------------------------------------

(deftest custom-quota-message-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (mt/with-temporary-setting-values [metabot-quota-reached-message "Custom limit message"]
      (testing "check-usage-limits! returns the configured quota message"
        (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage 1}]
          (let [user-id (mt/user->id :rasta)]
            (insert-usage! user-id 2000000)
            (try
              (mt/with-test-user :rasta
                (is (= "Custom limit message" (usage/check-usage-limits!))))
              (finally
                (cleanup-test-usage! user-id)))))))))

;;; ------------------------------------------ Priority ordering ------------------------------------------

(deftest instance-limit-checked-first-test
  (mt/with-premium-features #{:ai-controls}
    (ee.usage/clear-limit-cache!)
    (mt/with-temporary-setting-values [metabot-quota-reached-message "test limit reached"]
      (testing "Instance limit blocks even when user group limit would allow"
        (let [user-id   (mt/user->id :rasta)
              group-ids (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id user-id)
              group-id  (first group-ids)]
          (mt/with-temp [:model/MetabotInstanceLimit _ {:tenant_id nil :max_usage 1}
                         :model/MetabotGroupLimit _ {:group_id group-id :max_usage 999999}]
            (insert-usage! user-id 2000000)
            (try
              (mt/with-test-user :rasta
                (is (= "test limit reached" (usage/check-usage-limits!))))
              (finally
                (cleanup-test-usage! user-id)))))))))

;;; ---------------------------------- Analytics view CASE-branch parity ----------------------------------

(defn- latest-view-version-dir
  "The highest-versioned directory (v1, v2, ...) of SQL files for an instance-analytics view family."
  ^java.io.File [view-name]
  (let [base (io/file (io/resource (str "migrations/instance_analytics_views/" view-name)))]
    (->> (.listFiles base)
         (keep (fn [^java.io.File f]
                 (when-let [[_ n] (and (.isDirectory f) (re-matches #"v(\d+)" (.getName f)))]
                   [(parse-long n) f])))
         (sort-by first)
         last
         second)))

(deftest known-sources-and-profiles-have-view-case-branches-test
  (testing "every known source/profile id has a friendly-name CASE branch in the latest analytics view SQL,
           so new values don't surface as raw machine names in AI usage analytics (see the comment above
           `known-sources` in metabase-enterprise.metabot.usage)"
    (let [;; `user-intent-classification` is short-circuited in `log-ai-usage!` and never written to
          ;; ai_usage_log, so the views don't need a CASE branch for it.
          sources  (disj @#'ee.usage/known-sources "user-intent-classification")
          profiles (#'ee.usage/known-profile-ids)]
      (doseq [[view expected] {"ai_usage_log"          sources
                               ;; v_metabot_conversations maps both the source and the profile id, never takes a
                               ;; conversation's source from its title call, and never sees custom expression generation calls,
                               ;; which belong to no conversation
                               "metabot_conversations" (into (disj sources "conversation_title" "custom_expression_generate")
                                                             profiles)}
              :let [dir       (latest-view-version-dir view)
                    sql-files (filter #(str/ends-with? (.getName ^java.io.File %) ".sql")
                                      (.listFiles dir))]]
        (testing (format "view %s (%s)" view (.getName dir))
          (is (= 3 (count sql-files)) "expected one SQL file per dialect (h2, mysql, postgres)")
          (doseq [^java.io.File sql-file sql-files
                  :let [sql (slurp sql-file)]
                  value expected]
            (testing (format "%s has a CASE branch in %s" (pr-str value) (.getName sql-file))
              (is (str/includes? sql (format "WHEN '%s'" value))))))))))
