(ns metabase.metabot.agent.prompt-fingerprint-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.ai-tracing.settings :as ai-tracing.settings]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.agent.core :as agent]
   [metabase.metabot.agent.memory :as memory]
   [metabase.metabot.agent.prompt-fingerprint :as prompt-fingerprint]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.test-util :as mut]
   [metabase.search.entity-retrieval.core :as entity-retrieval]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(def ^:private test-provider "openrouter/anthropic/claude-haiku-4-5")

(def ^:private hash-keys
  "The four values of the fingerprint that `metabot_message` stores."
  [:prompt-template :prompt-template-hash :custom-instructions-hash :tools-hash])

(use-fixtures :each (fn [thunk]
                      (mt/with-dynamic-fn-redefs [ai-tracing.settings/ai-eval-capture (constantly false)]
                        (thunk))))

(defn- run-turn!
  "Run one turn as an admin against an LLM that answers with one text, and return the turn's memory."
  [opts]
  (let [memory-atom (atom nil)]
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (mut/mock-llm-response [{:type :start :id "msg-1"}
                                                                                        {:type :text :text "Done"}]))]
        (mt/with-log-level [metabase.metabot.agent.core :fatal]
          (mt/with-current-user (mt/user->id :crowberto)
            (reduce (fn [_ _] nil) nil
                    (agent/run-agent-loop
                     (merge {:messages    [{:role :user :content "test"}]
                             :state       {}
                             :context     {}
                             :profile-id  :internal
                             :metabot     (metabot.config/resolve-metabot metabot.config/internal-metabot-id)
                             :memory-atom memory-atom}
                            opts)))))))
    @memory-atom))

(defn- turn-fingerprint!
  "The four stored values of the fingerprint of one turn, see [[run-turn!]]."
  ([] (turn-fingerprint! {}))
  ([opts]
   (select-keys (memory/prompt-fingerprint (run-turn! opts)) hash-keys)))

(defn- changed-keys
  "The keys of [[hash-keys]] whose value differs between fingerprints `a` and `b`."
  [a b]
  (filterv #(not= (get a %) (get b %)) hash-keys))

(def ^:private hex-64 #"[0-9a-f]{64}")

(deftest same-inputs-same-fingerprint-test
  (testing "two turns with the same profile, user, tools and settings give the same four values"
    (let [a (turn-fingerprint!)
          b (turn-fingerprint!)]
      (is (=? {:prompt-template          "internal_v2.selmer"
               :prompt-template-hash     hex-64
               :custom-instructions-hash nil
               :tools-hash               hex-64}
              a))
      (is (= a b)))))

(deftest template-text-changes-only-the-template-hash-test
  (let [before   (turn-fingerprint!)
        template (mt/original-fn #'prompts/get-cached-system-prompt)
        after    (mt/with-dynamic-fn-redefs [prompts/get-cached-system-prompt
                                             (fn [template-name]
                                               (str (template template-name) "\nOne more rule."))]
                   (turn-fingerprint!))]
    (is (= [:prompt-template-hash] (changed-keys before after)))))

(deftest custom-instructions-change-only-their-hash-test
  (mt/with-premium-features #{:ai-controls}
    (let [none   (turn-fingerprint!)
          first  (mt/with-temporary-setting-values [metabot-chat-system-prompt "Answer in French."]
                   (turn-fingerprint!))
          second (mt/with-temporary-setting-values [metabot-chat-system-prompt "Answer in Czech."]
                   (turn-fingerprint!))]
      (testing "with no custom instructions the hash is nil"
        (is (nil? (:custom-instructions-hash none))))
      (testing "the hash is the SHA-256 of the text"
        (is (= (prompt-fingerprint/sha256-hex "Answer in French.") (:custom-instructions-hash first))))
      (testing "an edit changes the hash and no other value"
        (is (= [:custom-instructions-hash] (changed-keys none first)))
        (is (= [:custom-instructions-hash] (changed-keys first second)))))))

(deftest metabot-name-changes-nothing-test
  (mt/with-premium-features #{:ai-controls}
    (let [before (turn-fingerprint!)
          after  (mt/with-temporary-setting-values [metabot-name "Bartleby"]
                   (turn-fingerprint!))]
      (is (= before after)))))

(deftest application-name-changes-only-tools-hash-test
  (testing "a renamed application keeps the template hash; the tool declarations name it, so their hash changes"
    (mt/with-premium-features #{:whitelabel}
      (let [before (turn-fingerprint!)
            after  (mt/with-temporary-setting-values [application-name "Betamase"]
                     (turn-fingerprint!))]
        (is (= [:tools-hash] (changed-keys before after)))))))

(deftest research-plan-changes-nothing-test
  (testing "an explorations turn gives the same template hash for two different research plans"
    (let [plan (fn [plan-name]
                 {:name   plan-name
                  :groups    [{:block_id   "metric:42"
                               :metric     {:id 42 :name "Revenue"}
                               :dimensions [{:id "d1" :name "Region"}]}]
                  :timelines []})
          a    (turn-fingerprint! {:profile-id :explorations :context {:research_plan (plan "Why was revenue down?")}})
          b    (turn-fingerprint! {:profile-id :explorations :context {:research_plan (plan "Who churned?")}})
          none (turn-fingerprint! {:profile-id :explorations})]
      (is (=? {:prompt-template "explorations.selmer" :prompt-template-hash hex-64} a))
      (is (= a b none)))))

(deftest nlq-fallback-template-name-test
  (testing "an nlq turn that the fallback serves records the fallback template, under the profile id nlq"
    (mt/with-dynamic-fn-redefs [entity-retrieval/entity-retrieval-available? (constantly false)]
      (is (= "natural-language-querying-fallback.selmer"
             (:prompt-template (turn-fingerprint! {:profile-id :nlq})))))
    (mt/with-dynamic-fn-redefs [entity-retrieval/entity-retrieval-available? (constantly true)]
      (is (= "natural-language-querying-only.selmer"
             (:prompt-template (turn-fingerprint! {:profile-id :nlq})))))))

(deftest run-query-changes-the-tools-hash-test
  (testing "a turn in a conversation open to others offers no run_query, and its tools hash differs"
    (mt/with-temp [:model/MetabotConversation {private :id} {:user_id (mt/user->id :crowberto)}
                   :model/MetabotConversation {shared :id}  {:user_id         (mt/user->id :crowberto)
                                                             :slack_thread_ts "1700000000.000100"}]
      (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
        (let [tool-names #(set (:tool-names (memory/prompt-fingerprint %)))
              with       (run-turn! {:conversation-id private})
              without    (run-turn! {:conversation-id shared})]
          (is (contains? (tool-names with) "run_query"))
          (is (not (contains? (tool-names without) "run_query")))
          (is (not= (:tools-hash (memory/prompt-fingerprint with))
                    (:tools-hash (memory/prompt-fingerprint without)))))))))

(deftest ^:parallel canonical-tools-json-ignores-order-test
  (let [tool (fn [tool-name schema-pairs]
               {:tool-name tool-name
                :doc       (str "Does " tool-name)
                :schema    [:=> [:cat (into [:map {:closed true}] schema-pairs)] :any]})
        a    (tool "alpha" [[:x :string] [:y :int]])
        b    (tool "beta" [[:q :boolean]])]
    (testing "the order of the tools does not change the JSON"
      (is (= (prompt-fingerprint/canonical-tools-json [a b])
             (prompt-fingerprint/canonical-tools-json [b a]))))
    (testing "the key order of a map does not change the JSON, at any depth"
      (let [declaration (fn [outer-order inner-order]
                          {:declaration (delay (into (array-map)
                                                     (map (juxt identity
                                                                {:name        "alpha"
                                                                 :description "Does alpha"
                                                                 :parameters  (into (array-map)
                                                                                    (map (juxt identity
                                                                                               {:type       "object"
                                                                                                :properties {:x {:type "string"}}
                                                                                                :required   [:x]}))
                                                                                    inner-order)}))
                                                     outer-order))})]
        (is (= (prompt-fingerprint/canonical-tools-json [(declaration [:name :description :parameters]
                                                                      [:type :properties :required])])
               (prompt-fingerprint/canonical-tools-json [(declaration [:parameters :name :description]
                                                                      [:required :type :properties])])))))
    (testing "the keys come out sorted"
      (is (str/starts-with? (prompt-fingerprint/canonical-tools-json [a])
                            "[{\"description\":\"Does alpha\",\"name\":\"alpha\",\"parameters\":{")))
    (testing "a different declaration gives different JSON"
      (is (not= (prompt-fingerprint/canonical-tools-json [a])
                (prompt-fingerprint/canonical-tools-json [(tool "alpha" [[:x :int]])]))))))

(deftest sql-permission-changes-the-template-hash-test
  (testing "a user without the SQL permission and a user with it get different template hashes on one profile"
    (let [context {:capabilities #{"permission:write_sql_queries"}}
          with    (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
                    (turn-fingerprint! {:context context}))
          without (binding [scope/*current-user-metabot-permissions*
                            (assoc scope/all-yes-permissions :permission/metabot-sql-generation :no)]
                    (turn-fingerprint! {:context context}))]
      (is (= "internal_v2.selmer" (:prompt-template with) (:prompt-template without)))
      (is (not= (:prompt-template-hash with) (:prompt-template-hash without))))))

(deftest templates-without-custom-instructions-record-none-test
  (testing "with the chat custom instructions set, a turn on a template that does not render them records none"
    (mt/with-premium-features #{:ai-controls}
      (mt/with-temporary-setting-values [metabot-chat-system-prompt "Answer in French."]
        (doseq [profile-id [:explorations :document-generate-content]]
          (testing profile-id
            (snowplow-test/with-fake-snowplow-collector
              (let [fingerprint (memory/prompt-fingerprint (run-turn! {:profile-id    profile-id
                                                                       :tracking-opts {:source "test"}}))]
                (is (some? (:prompt-template-hash fingerprint)))
                (is (nil? (:custom-instructions-hash fingerprint)))
                (is (= [false]
                       (->> (snowplow-test/pop-event-data-and-user-id!)
                            (filter #(= "agent_turn_finished" (get-in % [:data "event"])))
                            (map #(get-in % [:data "event_details" "has_custom_instructions"]))))))))
          (testing "and the same setting on a template that renders them is recorded"
            (is (some? (:custom-instructions-hash (turn-fingerprint! {:profile-id :internal}))))))))))
