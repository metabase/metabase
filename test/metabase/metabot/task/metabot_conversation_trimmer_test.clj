(ns metabase.metabot.task.metabot-conversation-trimmer-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.metabot.agent.prompt-fingerprint :as prompt-fingerprint]
   [metabase.metabot.task.metabot-conversation-trimmer :as metabot-conversation-trimmer]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(set! *warn-on-reflection* true)

(defn- conversation-attrs
  [user-id created-at]
  {:id         (str (random-uuid))
   :user_id    user-id
   :created_at created-at})

(defn- message-attrs
  [conversation-id created-at]
  {:conversation_id conversation-id
   :role            "user"
   :profile_id      "trimmer-test"
   :total_tokens    0
   :data            []
   :external_id     (str (random-uuid))
   :created_at      created-at})

(deftest trims-conversations-older-than-default-retention-test
  (testing "with default retention (180 days), only conversations older than 180 days are deleted"
    (let [user-id (mt/user->id :crowberto)
          now     (t/offset-date-time)]
      (mt/with-temp
        [:model/MetabotConversation {recent-id :id} (conversation-attrs user-id now)
         :model/MetabotConversation {old-id :id}    (conversation-attrs user-id (t/minus now (t/days 200)))]
        (#'metabot-conversation-trimmer/trim-old-conversations!)
        (is (= #{recent-id}
               (t2/select-fn-set :id :model/MetabotConversation
                                 {:where [:in :id [recent-id old-id]]})))))))

(deftest trims-conversations-older-than-custom-retention-test
  (testing "with retention set to 30 days, conversations older than 30 days are deleted"
    (let [user-id (mt/user->id :crowberto)
          now     (t/offset-date-time)]
      (mt/with-temp
        [:model/MetabotConversation {recent-id :id}   (conversation-attrs user-id now)
         :model/MetabotConversation {boundary-id :id} (conversation-attrs user-id (t/minus now (t/days 31)))
         :model/MetabotConversation {old-id :id}      (conversation-attrs user-id (t/minus now (t/days 200)))]
        (mt/with-temp-env-var-value! [mb-ai-usage-max-retention-days 30]
          (#'metabot-conversation-trimmer/trim-old-conversations!)
          (is (= #{recent-id}
                 (t2/select-fn-set :id :model/MetabotConversation
                                   {:where [:in :id [recent-id boundary-id old-id]]}))))))))

(deftest skips-deletion-when-retention-is-infinite-test
  (testing "when retention is set to 0 (infinite), nothing is deleted"
    (let [user-id (mt/user->id :crowberto)
          now     (t/offset-date-time)]
      (mt/with-temp
        [:model/MetabotConversation {recent-id :id} (conversation-attrs user-id now)
         :model/MetabotConversation {old-id :id}    (conversation-attrs user-id (t/minus now (t/years 5)))]
        (mt/with-temp-env-var-value! [mb-ai-usage-max-retention-days 0]
          (#'metabot-conversation-trimmer/trim-old-conversations!)
          (is (= #{recent-id old-id}
                 (t2/select-fn-set :id :model/MetabotConversation
                                   {:where [:in :id [recent-id old-id]]}))))))))

(deftest cascades-to-messages-test
  (testing "deleting an old conversation cascades to its messages via ON DELETE CASCADE"
    (let [user-id (mt/user->id :crowberto)
          now     (t/offset-date-time)]
      (mt/with-temp
        [:model/MetabotConversation {old-id :id} (conversation-attrs user-id (t/minus now (t/days 200)))
         :model/MetabotMessage      {msg-id :id} (message-attrs old-id (t/minus now (t/days 200)))]
        (#'metabot-conversation-trimmer/trim-old-conversations!)
        (is (empty? (t2/select-fn-set :id :model/MetabotConversation :id old-id))
            "expired conversation deleted")
        (is (empty? (t2/select-fn-set :id :model/MetabotMessage :id msg-id))
            "messages of expired conversation cascaded away")))))

(deftest mixed-age-messages-in-old-conversation-test
  (testing "an expired conversation is deleted along with all its messages — even fresh ones — because the cascade follows the parent"
    (let [user-id (mt/user->id :crowberto)
          now     (t/offset-date-time)]
      (mt/with-temp
        [:model/MetabotConversation {old-id :id}      (conversation-attrs user-id (t/minus now (t/days 200)))
         :model/MetabotMessage      {old-msg :id}     (message-attrs old-id (t/minus now (t/days 200)))
         :model/MetabotMessage      {fresh-msg :id}   (message-attrs old-id now)]
        (#'metabot-conversation-trimmer/trim-old-conversations!)
        (is (empty? (t2/select-fn-set :id :model/MetabotConversation :id old-id)))
        (is (empty? (t2/select-fn-set :id :model/MetabotMessage
                                      {:where [:in :id [old-msg fresh-msg]]})))))))

;;; ---------------------------------------------- Prompt snapshots ----------------------------------------------

(defn- snapshot-attrs
  "A MetabotPromptSnapshot of `kind` with a hash of its own, created at `created-at`."
  [kind created-at]
  (let [text (str kind " " (random-uuid))]
    (-> {:kind       kind
         :hash       (prompt-fingerprint/sha256-hex text)
         :created_at created-at}
        (assoc (if (= "custom_instructions" kind) :encrypted_content :content) text))))

(defn- assistant-attrs
  "An assistant MetabotMessage of the conversation that names the snapshots `prompt`, `tools` and `instructions`."
  [conversation-id created-at prompt tools instructions]
  (assoc (message-attrs conversation-id created-at)
         :role                     "assistant"
         :system_prompt_hash       (:hash prompt)
         :tools_hash               (:hash tools)
         :custom_instructions_hash (:hash instructions)))

(deftest trims-snapshots-that-no-message-names-test
  (let [user-id (mt/user->id :crowberto)
        now     (t/offset-date-time)
        old     (t/minus now (t/days 200))
        ids     (fn [& snapshots] (set (map :id snapshots)))
        left    (fn [snapshots] (t2/select-pks-set :model/MetabotPromptSnapshot :id [:in (map :id snapshots)]))]
    (mt/with-model-cleanup [:model/MetabotPromptSnapshot]
      (mt/with-temp
        [:model/MetabotPromptSnapshot prompt       (snapshot-attrs "system_prompt" old)
         :model/MetabotPromptSnapshot tools        (snapshot-attrs "tools" old)
         :model/MetabotPromptSnapshot instructions (snapshot-attrs "custom_instructions" old)
         :model/MetabotPromptSnapshot kept-prompt  (snapshot-attrs "system_prompt" old)
         :model/MetabotPromptSnapshot forked-tools (snapshot-attrs "tools" old)
         :model/MetabotPromptSnapshot fresh        (snapshot-attrs "system_prompt" (t/minus now (t/hours 23)))
         :model/MetabotPromptSnapshot stale        (snapshot-attrs "system_prompt" (t/minus now (t/hours 25)))
         ;; a hash that a message names in the column of another kind does not keep a snapshot
         :model/MetabotPromptSnapshot other-kind   (snapshot-attrs "tools" old)
         :model/MetabotConversation {old-id :id}    (conversation-attrs user-id old)
         :model/MetabotConversation {recent-id :id} (conversation-attrs user-id now)
         :model/MetabotConversation {fork-id :id}   (conversation-attrs user-id now)
         :model/MetabotMessage _ (assistant-attrs old-id old prompt tools instructions)
         :model/MetabotMessage _ (assistant-attrs old-id old prompt forked-tools nil)
         :model/MetabotMessage _ (assistant-attrs recent-id now kept-prompt nil nil)
         :model/MetabotMessage _ (assoc (message-attrs recent-id now) :system_prompt_hash (:hash other-kind))
         ;; what a fork of the old conversation copied
         :model/MetabotMessage _ (assistant-attrs fork-id now nil forked-tools nil)]
        (let [all [prompt tools instructions kept-prompt forked-tools fresh stale other-kind]]
          (testing "with infinite retention the step is skipped"
            (mt/with-temp-env-var-value! [mb-ai-usage-max-retention-days 0]
              (#'metabot-conversation-trimmer/trim-old-conversations!)
              (is (= (apply ids all) (left all)))))
          (#'metabot-conversation-trimmer/trim-old-conversations!)
          (is (not (t2/exists? :model/MetabotConversation :id old-id)) "the old conversation is trimmed")
          (testing "the snapshots that only the trimmed conversation used are deleted in the same run"
            (is (empty? (left [prompt tools instructions]))))
          (testing "a snapshot that a remaining message names stays, also when that message is a forked row"
            (is (= (ids kept-prompt forked-tools) (left [kept-prompt forked-tools]))))
          (testing "an unnamed snapshot younger than one day stays, and an older one goes"
            (is (= (ids fresh) (left [fresh stale]))))
          (testing "a snapshot is kept only by the hash column of its kind"
            (is (empty? (left [other-kind])))))))))
