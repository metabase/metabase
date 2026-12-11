(ns metabase.slackbot.streaming-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.analytics.prometheus :as prometheus]
   [metabase.app-db.encryption-test-util :as encryption-tu]
   [metabase.channel.slack :as channel.slack]
   [metabase.config.core :as config]
   [metabase.metabot.agent.core :as agent]
   [metabase.metabot.agent.memory :as memory]
   [metabase.metabot.agent.prompt-fingerprint :as prompt-fingerprint]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.context :as metabot.context]
   [metabase.metabot.persistence :as metabot.persistence]
   [metabase.metabot.prompt-snapshots :as prompt-snapshots]
   [metabase.metabot.scope :as metabot.scope]
   [metabase.metabot.self :as metabot.self]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.test-util :as mut]
   [metabase.premium-features.core :as premium-features]
   [metabase.slackbot.client :as slackbot.client]
   [metabase.slackbot.events :as slackbot.events]
   [metabase.slackbot.persistence :as slackbot.persistence]
   [metabase.slackbot.streaming :as slackbot.streaming]
   [metabase.slackbot.test-util :as tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once
  (fixtures/initialize :test-users)
  (encryption-tu/with-encrypted-app-db-fixture tu/test-encryption-key))

(deftest ^:parallel slack-thread-conversation-id-test
  (testing "Same thread produces same conversation ID"
    (is (= (#'slackbot.streaming/slack-thread->conversation-id "T1" "C1" "123.456")
           (#'slackbot.streaming/slack-thread->conversation-id "T1" "C1" "123.456"))))
  (testing "Different threads produce different IDs"
    (is (not= (#'slackbot.streaming/slack-thread->conversation-id "T1" "C1" "123.456")
              (#'slackbot.streaming/slack-thread->conversation-id "T1" "C1" "789.012"))))
  (testing "Different channels produce different IDs"
    (is (not= (#'slackbot.streaming/slack-thread->conversation-id "T1" "C1" "123.456")
              (#'slackbot.streaming/slack-thread->conversation-id "T1" "C2" "123.456"))))
  (testing "Different workspaces produce different IDs"
    (is (not= (#'slackbot.streaming/slack-thread->conversation-id "T1" "C1" "123.456")
              (#'slackbot.streaming/slack-thread->conversation-id "T2" "C1" "123.456"))))
  (testing "Result is valid UUID format"
    (is (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
                    (#'slackbot.streaming/slack-thread->conversation-id "T1" "C1" "123.456")))))

(deftest thread->history-strips-bot-mentions-test
  (testing "User messages have bot mentions stripped"
    (mt/with-dynamic-fn-redefs [slackbot.persistence/message-history (constantly {})]
      (let [thread {:messages [{:ts "1709567890.000001" :text "<@UBOT123> hello" :user "U123"}]}
            result (#'slackbot.streaming/thread->history thread "UBOT123" "conv-123")]
        (is (= [{:role :user :content "hello"}] result))))))

(deftest thread->history-merges-tool-calls-test
  (testing "Bot messages include tool call data from DB before text"
    (mt/with-dynamic-fn-redefs [slackbot.persistence/message-history
                                (constantly {"1709567890.000002"
                                             [{:role :assistant :tool_calls [{:id "tc1" :name "run_query"}]}
                                              {:role :tool :tool_call_id "tc1" :content "42"}]})]
      (let [thread {:messages [{:ts "1709567890.000002" :text "The answer is 42" :bot_id "B123"}]}
            result (#'slackbot.streaming/thread->history thread "UBOT123" "conv-123")]
        (is (= 3 (count result)))
        (is (= [{:id "tc1" :name "run_query"}] (:tool_calls (first result))))
        (is (= "tc1" (:tool_call_id (second result))))
        (is (= {:role :assistant :content "The answer is 42"} (last result)))))))

(deftest thread->history-excludes-thinking-test
  (testing "Thinking placeholder messages are excluded from history"
    (mt/with-dynamic-fn-redefs [slackbot.persistence/message-history (constantly {})]
      (let [thread {:messages [{:ts "1709567890.000001" :text "question" :user "U123"}
                               {:ts "1709567890.000002" :text "_Thinking..._" :bot_id "B123"}]}
            result (#'slackbot.streaming/thread->history thread "UBOT123" "conv-123")]
        (is (= 1 (count result)))
        (is (= :user (:role (first result))))))))

(deftest thread->history-excludes-blank-bot-messages-test
  (testing "Bot messages with blank text are excluded"
    (mt/with-dynamic-fn-redefs [slackbot.persistence/message-history (constantly {})]
      (let [thread {:messages [{:ts "1709567890.000001" :text "" :bot_id "B123"}
                               {:ts "1709567890.000002" :text "   " :bot_id "B123"}
                               {:ts "1709567890.000003" :text "real" :bot_id "B123"}]}
            result (#'slackbot.streaming/thread->history thread "UBOT123" "conv-123")]
        (is (= [{:role :assistant :content "real"}] result))))))

(deftest thread->history-blank-user-messages-test
  (testing "User messages with no text beyond the bot mention name their attachments, or are excluded"
    (mt/with-dynamic-fn-redefs [slackbot.persistence/message-history (constantly {})]
      (let [thread {:messages [{:ts "1709567890.000001" :text "" :user "U123"
                                :files [{:name "data.csv"} {:name "more.tsv"}]}
                               {:ts "1709567890.000002" :text "<@UBOT123>" :user "U123"}
                               {:ts "1709567890.000003" :text "<@UBOT123> " :user "U123"
                                :files [{:name "notes.csv"}]}
                               {:ts "1709567890.000004" :text "" :user "U123" :files [{:id "F1"}]}
                               {:ts "1709567890.000005" :text "chart it" :user "U123"}]}
            result (#'slackbot.streaming/thread->history thread "UBOT123" "conv-123")]
        (is (= [{:role :user :content "Attached files: data.csv, more.tsv"}
                {:role :user :content "Attached files: notes.csv"}
                {:role :user :content "chart it"}]
               result))))))

(deftest thread->history-messages-without-text-test
  (testing "A message with no text key still names its attachments, and is otherwise excluded"
    (mt/with-dynamic-fn-redefs [slackbot.persistence/message-history (constantly {})]
      (let [thread {:messages [{:ts "1709567890.000001" :user "U123" :files [{:name "data.csv"}]}
                               {:ts "1709567890.000002" :user "U123"}
                               {:ts "1709567890.000003" :bot_id "B123"}
                               {:ts "1709567890.000004" :text "chart it" :user "U123"}]}
            result (#'slackbot.streaming/thread->history thread "UBOT123" "conv-123")]
        (is (= [{:role :user :content "Attached files: data.csv"}
                {:role :user :content "chart it"}]
               result))))))

(deftest thread->history-excludes-soft-deleted-bot-messages-test
  (testing "thread->history excludes bot messages that have been soft-deleted"
    (mt/with-dynamic-fn-redefs [slackbot.persistence/message-history  (constantly {})
                                slackbot.persistence/deleted-message-ids
                                (fn [_conv-id _ids] #{"1709567890.000002"})]
      (let [thread {:messages [{:ts "1709567890.000001" :text "User question" :user "U123"}
                               {:ts "1709567890.000002" :text "Deleted bot response" :bot_id "B123"}
                               {:ts "1709567890.000003" :text "Live bot response" :bot_id "B123"}]}
            result (#'slackbot.streaming/thread->history thread "UBOT123" "conv-123")]
        (is (= 2 (count result)))
        (is (= :user (:role (first result))))
        (is (= "Live bot response" (:content (second result))))))))

(deftest thread->history-drops-errored-turns-tool-calls-test
  (testing "an errored turn's tool calls are not replayed, but its Slack text still is"
    (let [conv-id    (str (random-uuid))
          clean-ts   "1712200000.000002"
          errored-ts "1712200000.000004"
          insert!    (fn [slack-ts call-id & {:keys [error]}]
                       (t2/insert! :model/MetabotMessage
                                   (cond-> {:conversation_id conv-id
                                            :slack_msg_id    slack-ts
                                            :role            "assistant"
                                            :profile_id      "slackbot"
                                            :total_tokens    0
                                            :data            [{:type       "tool-search"
                                                               :toolCallId call-id
                                                               :state      "output-available"
                                                               :input      {:query "orders"}
                                                               :output     {:output "<result>orders</result>"}}]
                                            :data_version    2
                                            :finished        true}
                                     error (assoc :error error))))]
      (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
        (t2/insert! :model/MetabotConversation {:id conv-id :user_id (mt/user->id :rasta)})
        ;; The clean row is the control: without it a green assertion cannot tell the filter
        ;; working apart from the fixture never producing tool parts at all.
        (insert! clean-ts   "call-clean")
        (insert! errored-ts "call-errored" :error "boom")
        (let [thread   {:messages [{:ts "1712200000.000001" :text "First question"  :user   "U123"}
                                   {:ts clean-ts            :text "Here you go"     :bot_id "B123"}
                                   {:ts "1712200000.000003" :text "Second question" :user   "U123"}
                                   {:ts     errored-ts
                                    :text   "Something went wrong. Please try again."
                                    :bot_id "B123"}]}
              result   (#'slackbot.streaming/thread->history thread "UBOT123" conv-id)
              call-ids (into #{} (comp (mapcat :tool_calls) (map :id)) result)]
          (testing "the clean turn's tool call is replayed, the errored turn's is not"
            (is (= #{"call-clean"} call-ids)))
          (testing "both bot messages keep their Slack text -- the thread still shows the failure"
            (is (= ["First question"
                    "Here you go"
                    "Second question"
                    "Something went wrong. Please try again."]
                   (into [] (comp (remove #(= :tool (:role %))) (keep :content)) result)))))))))

(deftest format-viz-title-test
  (testing "format-viz-title builds correct title text"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (testing "title + link"
        (is (= "📊 <https://metabase.example.com/question/42|My Chart>"
               (#'slackbot.streaming/format-viz-title "My Chart" "/question/42"))))
      (testing "title only"
        (is (= "My Chart"
               (#'slackbot.streaming/format-viz-title "My Chart" nil))))
      (testing "link only"
        (is (= "📊 <https://metabase.example.com/question/42|Open in Metabase>"
               (#'slackbot.streaming/format-viz-title nil "/question/42"))))
      (testing "neither"
        (is (nil? (#'slackbot.streaming/format-viz-title nil nil))))
      (testing "special characters in title are escaped"
        (is (= "📊 <https://metabase.example.com/question/42|Sales &amp; Revenue>"
               (#'slackbot.streaming/format-viz-title "Sales & Revenue" "/question/42")))
        (is (= "📊 <https://metabase.example.com/question/42|Foo &lt;Bar&gt; │ Baz>"
               (#'slackbot.streaming/format-viz-title "Foo <Bar> | Baz" "/question/42"))))
      (testing "title-only does not escape (no link syntax)"
        (is (= "Sales & Revenue"
               (#'slackbot.streaming/format-viz-title "Sales & Revenue" nil))))
      (testing "an over-long link is dropped, not cut -- a truncated URL is a broken URL (BOT-1606)"
        (let [huge-link (str "/question#" (apply str (repeat 4000 "Q")))]
          (is (= "My Chart"
                 (#'slackbot.streaming/format-viz-title "My Chart" huge-link))
              "the title survives; the link that cannot fit does not")
          (is (nil? (#'slackbot.streaming/format-viz-title nil huge-link))
              "nothing left to keep, so viz-output->blocks falls back to Query results"))))))

(deftest viz-blocks-fit-slack-section-limit-test
  (testing "a viz whose query link runs past the section limit still posts (BOT-1606)"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (let [huge-link (str "/question#" (apply str (repeat 4000 "Q")))
            blocks    (#'slackbot.streaming/viz-output->blocks
                       {:type :table :content [{:type "table" :rows []}]}
                       "revenue-by-month"
                       "Revenue by month"
                       huge-link)]
        (is (nil? (tu/oversized-block-error blocks))
            "Slack no longer rejects the whole message")
        (is (some? (tu/oversized-block-error
                    [{:type "section"
                      :text {:type "mrkdwn"
                             :text (str "📊 <https://metabase.example.com" huge-link "|Revenue by month>")}}]))
            "the linked title really is past the limit, so the case under test is the real one")
        (is (= "Revenue by month" (get-in (first blocks) [:text :text])))
        (is (= ["section" "table"] (mapv :type blocks)))))))

;; Not ^:parallel: `with-prometheus-system!` redefs a process-global var.
(deftest viz-title-over-limit-is-observable-test
  (testing "dropping an over-long query link is logged and counted (BOT-1606)"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (let [huge-link (str "/question#" (apply str (repeat 4000 "Q")))]
        (testing "the drop is recorded in the log"
          ;; `log/infof` only evaluates its args once the level is enabled, so without this the
          ;; line never runs under test and a bad format arg would ship unnoticed.
          (mt/with-log-messages-for-level [messages [metabase.slackbot.streaming :info]]
            (#'slackbot.streaming/format-viz-title "Revenue by month" huge-link)
            (is (some (fn [{:keys [message]}]
                        (str/includes? message "viz title over limit, dropping query link"))
                      (messages)))))
        (testing "and counted on its own metric, separate from answer truncation"
          (mt/with-prometheus-system! [_ system]
            (#'slackbot.streaming/format-viz-title "Revenue by month" huge-link)
            (is (= 1.0 (mt/metric-value system :metabase-slackbot/viz-links-dropped)))
            (is (= 0.0 (mt/metric-value system :metabase-slackbot/responses-truncated))
                "an over-long link is not an over-long answer")
            (testing "a link that fits is not counted"
              (prometheus/clear! :metabase-slackbot/viz-links-dropped)
              (#'slackbot.streaming/format-viz-title "Revenue by month" "/question/42")
              (is (= 0.0 (mt/metric-value system :metabase-slackbot/viz-links-dropped))))))))))

;; Not ^:parallel: `with-prometheus-system!` redefs a process-global var.
(deftest viz-title-over-limit-without-link-is-not-a-dropped-link-test
  (testing "an over-long title with no link to drop is elided, but not counted as a dropped link"
    (mt/with-prometheus-system! [_ system]
      (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
        (let [long-title (apply str (repeat 4000 "T"))]
          (is (= tu/slack-section-text-limit
                 (count (#'slackbot.streaming/format-viz-title long-title nil)))
              "the title itself is cut to the limit")
          (is (= 0.0 (mt/metric-value system :metabase-slackbot/viz-links-dropped))
              "nothing was dropped -- there was no link to begin with")
          (mt/with-log-messages-for-level [messages [metabase.slackbot.streaming :info]]
            (#'slackbot.streaming/format-viz-title long-title nil)
            (is (some (fn [{:keys [message]}]
                        (str/includes? message "no link to drop"))
                      (messages))
                "and the log says so, rather than claiming a link was dropped")))))))

(deftest viz-image-alt-text-fits-slack-limit-test
  (testing "alt_text is capped to Slack's tighter image limit, which a title can exceed alone (BOT-1606)"
    (mt/with-temporary-setting-values [site-url "https://metabase.example.com"]
      (mt/with-dynamic-fn-redefs [channel.slack/upload-file! (constantly {:id "F123" :url "https://x/y.png"})]
        ;; 2500 chars clears the 3000 section limit untouched, so only the alt_text cap catches it.
        (let [long-title (apply str (repeat 2500 "T"))
              blocks     (#'slackbot.streaming/viz-output->blocks
                          {:type :image :content (byte-array [1 2 3])}
                          "chart" long-title nil)
              image      (second blocks)]
          (is (= ["section" "image"] (mapv :type blocks)))
          (is (= 2500 (count (get-in (first blocks) [:text :text])))
              "the section text is under its own limit, so nothing there would have caught this")
          (is (= 2000 (count (:alt_text image)))
              "alt_text is cut to Slack's 2000-character limit")
          (is (str/starts-with? long-title (:alt_text image)))
          (testing "a title that fits is left alone"
            (let [ok (#'slackbot.streaming/viz-output->blocks
                      {:type :image :content (byte-array [1 2 3])}
                      "chart" "Revenue by month" nil)]
              (is (= "Revenue by month" (:alt_text (second ok)))))))))))

(deftest feedback-blocks-test
  (testing "feedback-blocks generates correct Slack context_actions block with feedback_buttons"
    (let [conversation-id     "test-conv-123"
          message-external-id "msg-ext-abc"
          blocks              (#'slackbot.streaming/feedback-blocks conversation-id message-external-id)]
      (is (= 1 (count blocks)))
      (let [{:keys [type block_id elements]} (first blocks)]
        (is (= "context_actions" type))
        (is (= "metabot_feedback" block_id))
        (is (= 1 (count elements)))
        (let [fb (first elements)]
          (is (= "feedback_buttons" (:type fb)))
          (is (= "metabot_feedback" (:action_id fb)))
          (testing "positive button"
            (is (= {:conversation_id     conversation-id
                    :message_external_id message-external-id
                    :positive            true}
                   (json/decode (get-in fb [:positive_button :value]) true))))
          (testing "negative button"
            (is (= {:conversation_id     conversation-id
                    :message_external_id message-external-id
                    :positive            false}
                   (json/decode (get-in fb [:negative_button :value]) true)))))))))

(deftest ^:synchronized streaming-response-includes-feedback-blocks-test
  (testing "send-response passes feedback blocks to stop-stream"
    (tu/with-slackbot-setup
      (let [event-body tu/base-dm-event]
        (tu/with-slackbot-mocks
          {:ai-text "Here is a response"}
          (fn [{:keys [stop-stream-calls]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options event-body)
                                      event-body)]
              (is (= "ok" response))
              (u/poll {:thunk      #(>= (count @stop-stream-calls) 1)
                       :done?      true?
                       :timeout-ms 5000})
              (testing "stop-stream was called with feedback blocks"
                (let [{:keys [blocks]} (first @stop-stream-calls)]
                  (is (= 1 (count blocks)))
                  (is (= "metabot_feedback" (:block_id (first blocks))))
                  (is (= "feedback_buttons" (:type (first (:elements (first blocks)))))))))))))))

(deftest slackbot-posts-free-trial-limit-error-when-managed-provider-is-locked-test
  (let [posted-message (atom nil)
        event          {:channel "C1" :ts "123.456" :channel_type "im"}]
    (mt/with-temporary-setting-values [metabot.settings/llm-metabot-provider
                                       "metabase/anthropic/claude-sonnet-4-6"]
      (mt/with-dynamic-fn-redefs [premium-features/token-status
                                  (constantly {:meters {:anthropic:claude-sonnet-4-6:tokens {:meter-value 1000000
                                                                                             :is-locked   true}}})
                                  slackbot.events/event->reply-context
                                  (constantly {:channel "C1" :thread_ts "123.456"})
                                  slackbot.events/dm?
                                  (constantly true)
                                  slackbot.client/post-thread-reply
                                  (fn [_ message-ctx text & _]
                                    (reset! posted-message {:message-ctx message-ctx :text text})
                                    {:ok true})]
        (slackbot.streaming/send-response {:token "xoxb-test"} event)
        (is (= {:message-ctx {:channel "C1" :thread_ts "123.456"}
                :text        "You've used all of your included AI service tokens. To keep using AI features, end your trial early and start your subscription, or add your own AI provider API key."}
               @posted-message))))))

(defn- dm-error-part-appended-text!
  "Run a DM turn whose agent loop emits `error-part` instead of text, returning
   everything appended to the Slack stream."
  [error-part]
  (tu/with-slackbot-setup
    (let [event-body tu/base-dm-event]
      (tu/with-slackbot-mocks
        {}
        (fn [{:keys [append-text-calls stop-stream-calls]}]
          (mt/with-dynamic-fn-redefs [agent/run-agent-loop
                                      (fn [_opts]
                                        (reify clojure.lang.IReduceInit
                                          (reduce [_ rf init]
                                            (rf init error-part))))
                                      metabot.persistence/start-turn!
                                      (fn [& _] {:assistant-msg-id 1 :assistant-external-id "ext"})
                                      metabot.persistence/finalize-assistant-turn!
                                      (fn [& _] nil)]
            (mt/client :post 200 "metabot/slack/events"
                       (tu/slack-request-options event-body)
                       event-body)
            (u/poll {:thunk      #(pos? (count @stop-stream-calls))
                     :done?      true?
                     :timeout-ms 5000})
            (str/join "\n" @append-text-calls)))))))

(deftest ^:synchronized slackbot-streamed-error-part-uses-known-error-copy-test
  (testing "a permission_denied error part becomes access copy, not the raw permission keyword"
    (let [text (dm-error-part-appended-text!
                {:type :error :error {:message    "Permission denied: :permission/metabot-nlq required"
                                      :error-code "permission_denied"}})]
      (is (str/includes? text "You do not have permission to use the AI assistant."))
      (is (not (str/includes? text ":permission/")))))
  (testing "a permission throw the agent loop caught mid-stream also becomes access copy"
    (let [text (dm-error-part-appended-text!
                {:type :error :error {:message "Permission denied"
                                      :type    "clojure.lang.ExceptionInfo"
                                      :data    {:type                :metabot/permission-denied
                                                :required-permission :permission/metabot-nlq}}})]
      (is (str/includes? text "You do not have permission to use the AI assistant."))))
  (testing "a provider config error the agent loop caught becomes check-your-settings copy"
    (let [text (dm-error-part-appended-text!
                {:type :error :error {:message "No LLM provider connection named \"anthropic\" is configured."
                                      :type    "clojure.lang.ExceptionInfo"
                                      :data    {:status-code 400 :api-error true :error-code :llm-not-configured}}})]
      (is (str/includes? text "The AI provider isn't configured correctly. Ask your Metabase admin to check the AI settings."))))
  (testing "a provider failure the agent loop explained keeps the message it wrote for it"
    (doseq [code ["ai_provider_billing" "ai_provider_rate_limit" "ai_provider_auth" "ai_provider_unavailable"]]
      (let [text (dm-error-part-appended-text!
                  {:type :error :error {:message "Ask your administrator to check the AI provider." :error-code code}})]
        (is (str/includes? text "Ask your administrator to check the AI provider.") code))))
  (testing "a full conversation gets Slack copy that asks for a new thread, not the web copy"
    (let [text (dm-error-part-appended-text!
                {:type :error :error {:message    "This conversation has reached its maximum length and can't continue. Please start a new chat."
                                      :error-code "ai_provider_context_full"}})]
      (is (str/includes? text "This conversation has reached its maximum length and can't continue. Please start a new thread."))
      (is (not (str/includes? text "new chat")))
      (is (not (str/includes? text "Something went wrong")))))
  (testing "an unrecognized error keeps the generic copy and leaks nothing from the provider"
    (let [text (dm-error-part-appended-text!
                {:type :error :error {:message "upstream rejected key sk-ant-oops"}})]
      (is (str/includes? text "Something went wrong. Please try again."))
      (is (not (str/includes? text "sk-ant-oops"))))))

(deftest whitelabeled-provider-config-error-names-application-test
  (mt/with-premium-features #{:whitelabel}
    (mt/with-temporary-setting-values [application-name "Betamase"]
      (is (= "The AI provider isn't configured correctly. Ask your Betamase admin to check the AI settings."
             (#'slackbot.streaming/known-error-message {:error-code "llm-not-configured"}))))))

(deftest ^:synchronized slackbot-dm-posts-permission-copy-when-metabot-access-denied-test
  (testing "the 403 the agent loop's access check throws reaches the DM as access copy"
    (let [run-agent-loop (mt/original-fn #'agent/run-agent-loop)]
      (tu/with-slackbot-setup
        (let [event-body tu/base-dm-event]
          (tu/with-slackbot-mocks
            {}
            (fn [{:keys [append-text-calls stop-stream-calls]}]
              (mt/with-dynamic-fn-redefs [agent/run-agent-loop run-agent-loop
                                          metabot.scope/resolve-user-permissions
                                          (constantly {:permission/metabot :no})
                                          metabot.persistence/start-turn!
                                          (fn [& _] {:assistant-msg-id 1 :assistant-external-id "ext"})
                                          metabot.persistence/finalize-assistant-turn!
                                          (fn [& _] nil)]
                (mt/client :post 200 "metabot/slack/events"
                           (tu/slack-request-options event-body)
                           event-body)
                (u/poll {:thunk      #(pos? (count @stop-stream-calls))
                         :done?      true?
                         :timeout-ms 5000})
                (let [text (str/join "\n" @append-text-calls)]
                  (is (str/includes? text "You do not have permission to use the AI assistant."))
                  (is (not (str/includes? text "Something went wrong"))))))))))))

(deftest ^:synchronized slackbot-channel-posts-permission-copy-when-metabot-access-denied-test
  (testing "the visible channel reply flow posts access copy for the 403, not the generic line"
    (let [run-agent-loop (mt/original-fn #'agent/run-agent-loop)]
      (tu/with-slackbot-setup
        (let [event-body tu/base-mention-event]
          (tu/with-slackbot-mocks
            {}
            (fn [{:keys [post-calls]}]
              (mt/with-dynamic-fn-redefs [agent/run-agent-loop run-agent-loop
                                          metabot.scope/resolve-user-permissions
                                          (constantly {:permission/metabot :no})
                                          metabot.persistence/start-turn!
                                          (fn [& _] {:assistant-msg-id 1 :assistant-external-id "ext"})
                                          metabot.persistence/finalize-assistant-turn!
                                          (fn [& _] nil)]
                (mt/client :post 200 "metabot/slack/events"
                           (tu/slack-request-options event-body)
                           event-body)
                (u/poll {:thunk      #(pos? (count @post-calls))
                         :done?      true?
                         :timeout-ms 5000})
                (let [texts (keep :text @post-calls)]
                  (is (some #{"You do not have permission to use the AI assistant."} texts))
                  (is (not-any? #(str/includes? % "Something went wrong") texts)))))))))))

(deftest ^:synchronized slackbot-streaming-sets-ai-proxied-on-messages-test
  (testing "start-turn! receives ai-proxy? = true (and writes it to both user and assistant rows)
            for metabase/ prefixed provider"
    (tu/with-slackbot-setup
      (let [event-body tu/base-dm-event
            start-opts (atom [])]
        (tu/with-slackbot-mocks
          {:ai-text "Hello!"}
          (fn [{:keys [stop-stream-calls]}]
            (mt/with-temporary-setting-values [llm-metabot-provider "metabase/anthropic/claude-sonnet-4-6"]
              (mt/with-dynamic-fn-redefs [premium-features/token-status
                                          (constantly nil)
                                          metabot.persistence/start-turn!
                                          (fn [_conv-id _profile-id _user-message & {:as opts}]
                                            (swap! start-opts conj opts)
                                            {:assistant-msg-id 1 :assistant-external-id "ext"})
                                          metabot.persistence/finalize-assistant-turn!
                                          (fn [& _] nil)]
                (mt/client :post 200 "metabot/slack/events"
                           (tu/slack-request-options event-body)
                           event-body)
                (u/poll {:thunk      #(>= (count @stop-stream-calls) 1)
                         :done?      true?
                         :timeout-ms 5000})))
            (testing "start-turn! received ai-proxy? = true"
              (is (=? [{:ai-proxy? true}] @start-opts)))))))))

(deftest ^:synchronized slackbot-streaming-internal-metabot-test
  (tu/with-slackbot-setup
    (let [event-body tu/base-dm-event]
      (tu/with-slackbot-mocks
        {:ai-text "Hello!"}
        (fn [{:keys [ai-request-calls stop-stream-calls]}]
          (mt/client :post 200 "metabot/slack/events"
                     (tu/slack-request-options event-body)
                     event-body)
          (u/poll {:thunk #(pos? (count @stop-stream-calls))
                   :done? true?
                   :timeout-ms 5000})
          (is (= (t2/select-one :model/Metabot :entity_id metabot.config/internal-metabot-id)
                 (:metabot (last @ai-request-calls)))))))))

(deftest ^:synchronized slackbot-streaming-passes-assistant-message-id-test
  (testing "a turn passes the pk of its assistant message to the agent loop, for the turn's LLM call and tool call records"
    (tu/with-slackbot-setup
      (let [event-body tu/base-dm-event]
        (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
          (tu/with-slackbot-mocks
            {:ai-text "Hello!"}
            (fn [{:keys [ai-request-calls stop-stream-calls]}]
              (mt/client :post 200 "metabot/slack/events"
                         (tu/slack-request-options event-body)
                         event-body)
              (u/poll {:thunk      #(pos? (count @stop-stream-calls))
                       :done?      true?
                       :timeout-ms 5000})
              (let [{:keys [conversation-id tracking-opts]} (last @ai-request-calls)
                    assistant-msg-id (t2/select-one-pk :model/MetabotMessage
                                                       :conversation_id conversation-id
                                                       :role "assistant")]
                (is (some? assistant-msg-id))
                (is (= {:source     "slackbot"
                        :session-id conversation-id
                        :message-id assistant-msg-id}
                       tracking-opts))))))))))

(deftest ^:synchronized slackbot-streaming-seeds-state-from-db-test
  (testing "a turn seeds the agent loop with the state earlier turns in the thread persisted (BOT-522)"
    (tu/with-slackbot-setup
      (let [event-body tu/base-dm-event]
        (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
          (tu/with-slackbot-mocks
            {:ai-text "Hello!"}
            (fn [{:keys [ai-request-calls stop-stream-calls]}]
              (letfn [(send! []
                        (mt/client :post 200 "metabot/slack/events"
                                   (tu/slack-request-options event-body)
                                   event-body))
                      (wait! [n]
                        (u/poll {:thunk      #(>= (count @stop-stream-calls) n)
                                 :done?      true?
                                 :timeout-ms 5000}))]
                (send!)
                (wait! 1)
                (testing "the opening turn of a thread starts from an empty baseline"
                  (is (= {} (:state (last @ai-request-calls)))))
                ;; Stand in for the state a real first turn would have written: the mocked
                ;; agent loop produces no turn-state of its own. Taking the conversation id
                ;; from the captured opts keeps this independent of how it is derived.
                (t2/insert! :model/MetabotMessage
                            {:conversation_id (:conversation-id (last @ai-request-calls))
                             :role            "assistant"
                             :profile_id      "slackbot"
                             :total_tokens    0
                             :data            []
                             :data_version    2
                             :finished        true
                             :state           {:queries {"q1" {:database 1}}}})
                (send!)
                (wait! 2)
                (testing "the next turn in the same thread picks it up instead of {}"
                  (is (= {:queries {"q1" {:database 1}}}
                         (:state (last @ai-request-calls)))))))))))))

(deftest ^:synchronized slackbot-later-turn-sends-the-full-context-block-test
  (testing "a later turn in a Slack thread still sends the user information: Slack does not replay the full block"
    (let [run-agent-loop (mt/original-fn #'agent/run-agent-loop)
          first-event    (assoc-in tu/base-dm-event [:event :text] "How many orders do we have?")
          second-event   (update tu/base-dm-event :event assoc
                                 :text      "And last month?"
                                 :ts        "1234567890.000003"
                                 :event_ts  "1234567890.000003"
                                 :thread_ts "1234567890.000001")
          ;; What Slack holds once the first turn is answered: the first message and the bot's reply.
          earlier-thread {:ok       true
                          :messages [(:event first-event)
                                     {:ts "1234567890.000002" :bot_id "B123" :text "There are 18,760 orders."}]}
          thread         (atom {:ok true :messages []})
          requests       (atom [])]
      (tu/with-slackbot-setup
        (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
          (tu/with-slackbot-mocks
            {}
            (fn [{:keys [stop-stream-calls]}]
              (mt/with-dynamic-fn-redefs [agent/run-agent-loop         run-agent-loop
                                          slackbot.client/fetch-thread (fn [_ _] @thread)
                                          metabot.self/call-llm        (fn [_model _system parts _tools _tracking _opts]
                                                                         (swap! requests conj parts)
                                                                         (mut/mock-llm-response
                                                                          [{:type :text :text "There are 18,760 orders."}]))]
                (letfn [(send! [event n]
                          (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event) event)
                          (u/poll {:thunk      #(>= (count @stop-stream-calls) n)
                                   :done?      true?
                                   :timeout-ms 5000}))
                        (last-user-message [parts]
                          (:content (last (filter #(= :user (:role %)) parts))))]
                  (send! first-event 1)
                  (reset! thread earlier-thread)
                  (send! second-event 2)
                  (is (= 2 (count @requests)))
                  (let [[first-parts second-parts] @requests]
                    (testing "the first turn sends the full block"
                      (is (re-find #"(?s)^<context>\n.*information about the user.*</context>\nHow many orders do we have\?$"
                                   (last-user-message first-parts))))
                    (testing "the second turn replays the first message and sends the full block again"
                      (is (= ["How many orders do we have?" "And last month?"]
                             (map #(str/replace (:content %) #"(?s)^<context>.*</context>\n" "")
                                  (filter #(= :user (:role %)) second-parts))))
                      (is (re-find #"(?s)^<context>\n.*information about the user.*</context>\nAnd last month\?$"
                                   (last-user-message second-parts))))))))))))))

(deftest ^:synchronized slackbot-turn-stores-prompt-fingerprint-test
  (testing "a finished Slack turn holds the four prompt fingerprint values on its assistant row"
    (let [run-agent-loop (mt/original-fn #'agent/run-agent-loop)]
      (tu/with-slackbot-setup
        (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
          (tu/with-slackbot-mocks
            {}
            (fn [{:keys [stop-stream-calls]}]
              (mt/with-dynamic-fn-redefs [agent/run-agent-loop         run-agent-loop
                                          slackbot.client/fetch-thread (fn [_ _] {:ok true :messages []})
                                          metabot.self/call-llm        (fn [_model _system _parts _tools _tracking _opts]
                                                                         (mut/mock-llm-response
                                                                          [{:type :text :text "There are 18,760 orders."}]))]
                (let [before (or (t2/select-one-fn :id :model/MetabotMessage {:order-by [[:id :desc]]}) 0)]
                  (mt/client :post 200 "metabot/slack/events"
                             (tu/slack-request-options tu/base-dm-event) tu/base-dm-event)
                  (u/poll {:thunk      #(>= (count @stop-stream-calls) 1)
                           :done?      true?
                           :timeout-ms 5000})
                  (let [rows      #(t2/select :model/MetabotMessage :id [:> before] {:order-by [[:id :asc]]})
                        _         (u/poll {:thunk      #(some :finished (rows))
                                           :done?      some?
                                           :timeout-ms 5000})
                        user      (u/seek #(= :user (:role %)) (rows))
                        assistant (u/seek #(= :assistant (:role %)) (rows))
                        columns   [:prompt_template :prompt_template_hash :custom_instructions_hash :tools_hash]]
                    (is (=? {:profile_id               "slackbot"
                             :finished                 true
                             :prompt_template          "slackbot.selmer"
                             :prompt_template_hash     #"[0-9a-f]{64}"
                             :custom_instructions_hash nil
                             :tools_hash               #"[0-9a-f]{64}"}
                            assistant))
                    (testing "the user row holds NULL"
                      (is (some? user))
                      (is (every? nil? (vals (select-keys user columns)))))))))))))))

(defn- do-with-real-agent-loop!
  "Run `f` with the real agent loop behind the Slack mocks, against an LLM that `llm` stands in for: a function of
  no arguments that returns the response of one call. `thread` is an atom with what Slack returns for the thread.
  The context holds a fixed time, so that two runs render the same `<context>` block.

  Calls `f` with `:send!`, a function of an event that returns when its turn is stored; `:requests`, an atom with
  the system prompt, the parts and the canonical tool JSON of each LLM call; `:preloads`, an atom with each SQL dialect
  preload that memory kept; and `:rows`, a function that returns the message rows that the run stored."
  [{:keys [llm thread]} f]
  (let [run-agent-loop      (mt/original-fn #'agent/run-agent-loop)
        create-context      (mt/original-fn #'metabot.context/create-context)
        set-dialect-preload (mt/original-fn #'memory/set-dialect-preload)
        requests            (atom [])
        preloads            (atom [])
        turns               (atom 0)]
    (tu/with-slackbot-setup
      (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
        (tu/with-slackbot-mocks
          {}
          (fn [_]
            (let [before (or (t2/select-one-fn :id :model/MetabotMessage {:order-by [[:id :desc]]}) 0)
                  rows   #(t2/select :model/MetabotMessage :id [:> before] {:order-by [[:id :asc]]})]
              (mt/with-dynamic-fn-redefs [agent/run-agent-loop           run-agent-loop
                                          slackbot.client/fetch-thread   (fn [_ _] @thread)
                                          metabot.context/create-context (fn [context opts]
                                                                           (create-context
                                                                            (assoc context :current_time_with_timezone
                                                                                   "2026-01-05T10:00:00+01:00")
                                                                            opts))
                                          memory/set-dialect-preload     (fn [memory parts]
                                                                           (swap! preloads conj (vec parts))
                                                                           (set-dialect-preload memory parts))
                                          metabot.self/call-llm          (fn [_model system parts tools _tracking _opts]
                                                                           (swap! requests conj {:system system
                                                                                                 :parts  (vec parts)
                                                                                                 :tools  (prompt-fingerprint/canonical-tools-json
                                                                                                          (vals tools))})
                                                                           (llm))]
                (f {:requests requests
                    :preloads preloads
                    :rows     rows
                    :send!    (fn [event]
                                (let [n (swap! turns inc)]
                                  (try
                                    (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event) event)
                                    (catch Throwable _ nil))
                                  ;; the turn is stored once its assistant row is no longer a placeholder
                                  (u/poll {:thunk      #(count (filter (fn [row]
                                                                         (and (= :assistant (:role row))
                                                                              (some? (:finished row))))
                                                                       (rows)))
                                           :done?      #(>= % n)
                                           :timeout-ms 5000})))})))))))))

(defn- context-part
  "The `data-context` part of the stored `row`, when it is the first part of its data."
  [row]
  (let [part (first (:data row))]
    (when (= "data-context" (:type part))
      part)))

(defn- sent-context-block
  "The `<context>` block at the start of the last user message of the LLM `request`."
  [request]
  (second (re-find #"(?s)^(<context>.*</context>\n)"
                   (:content (last (filter #(= :user (:role %)) (:parts request)))))))

(deftest ^:synchronized slackbot-turn-stores-context-block-test
  (testing "a finished Slack turn stores the <context> block it sent as the first part of its assistant row"
    (do-with-real-agent-loop!
     {:thread (atom {:ok true :messages []})
      :llm    #(mut/mock-llm-response [{:type :text :text "There are 18,760 orders."}])}
     (fn [{:keys [send! requests preloads rows]}]
       (send! (assoc-in tu/base-dm-event [:event :text] "How many orders do we have?"))
       (let [assistant (u/seek #(= :assistant (:role %)) (rows))
             sent      (sent-context-block (first @requests))]
         (is (= 1 (count @requests)))
         (is (re-find #"information about the user" sent))
         (is (= {:type "data-context" :data {:block sent :full true}}
                (context-part assistant)))
         (testing "the user row holds no block"
           (is (= ["text"] (map :type (:data (u/seek #(= :user (:role %)) (rows)))))))
         (testing "a Slack turn sends no SQL dialect preload, so there is none to store"
           (is (= [[]] @preloads))))))))

(deftest ^:synchronized slackbot-turn-that-throws-stores-context-block-test
  (testing "a Slack turn whose loop throws still stores the <context> block, and the row keeps its error"
    (do-with-real-agent-loop!
     {:thread (atom {:ok true :messages []})
      ;; an Error, which the loop's own `catch Exception` lets through to the Slack handler
      :llm    #(throw (Error. "the loop broke"))}
     (fn [{:keys [send! requests rows]}]
       (mt/with-log-level [metabase.slackbot :fatal]
         (send! tu/base-dm-event))
       (let [assistant (u/seek #(= :assistant (:role %)) (rows))]
         (is (= 1 (count @requests)))
         (is (=? {:type "data-context" :data {:block (sent-context-block (first @requests)) :full true}}
                 (context-part assistant)))
         (is (re-find #"the loop broke" (str (:error assistant)))))))))

(deftest ^:synchronized slackbot-request-ignores-stored-context-block-test
  (testing "the request of a thread's second turn is the same with and without the stored data-context part"
    (let [first-event  (assoc-in tu/base-dm-event [:event :text] "How many orders do we have?")
          second-event (update tu/base-dm-event :event assoc
                               :text      "And last month?"
                               :ts        "1234567890.000003"
                               :event_ts  "1234567890.000003"
                               :thread_ts "1234567890.000001")
          ;; A stored tool call, so that the second turn has something to replay from the first turn's row.
          tool-part    {:type "tool-search" :toolCallId "stored-call" :state "output-available"
                        :input {} :output {:output "18,760"}}
          second-turn  (fn [strip-part?]
                         (let [thread (atom {:ok true :messages []})
                               result (atom nil)]
                           (do-with-real-agent-loop!
                            {:thread thread
                             :llm    #(mut/mock-llm-response [{:type :text :text "There are 18,760 orders."}])}
                            (fn [{:keys [send! requests rows]}]
                              (send! first-event)
                              (let [assistant (u/seek #(= :assistant (:role %)) (rows))
                                    data      (conj (vec (:data assistant)) tool-part)]
                                (is (some? (context-part assistant)))
                                (t2/update! :model/MetabotMessage :id (:id assistant)
                                            {:data (cond-> data strip-part? (-> rest vec))})
                                (is (= (not strip-part?)
                                       (some? (context-part (t2/select-one :model/MetabotMessage :id (:id assistant))))))
                                ;; The thread names the bot's message by the id its row holds, as Slack does: the
                                ;; second turn finds the row by it.
                                (reset! thread {:ok       true
                                                :messages [(:event first-event)
                                                           {:ts (:slack_msg_id assistant) :bot_id "B123"
                                                            :text "There are 18,760 orders."}]}))
                              (send! second-event)
                              (is (= 2 (count @requests)))
                              (reset! result (second @requests))))
                           @result))
          with-part    (second-turn false)
          without-part (second-turn true)]
      (is (some? with-part))
      (testing "the second turn read the first turn's row: its request replays the stored tool call"
        (is (str/includes? (pr-str (:parts with-part)) "stored-call")))
      (is (= ["How many orders do we have?" "And last month?"]
             (map #(str/replace (:content %) #"(?s)^<context>.*</context>\n" "")
                  (filter #(= :user (:role %)) (:parts with-part)))))
      (is (= with-part without-part)))))

(deftest ^:synchronized slackbot-turn-prompt-reads-back-from-the-app-db-test
  (let [instructions "Slack: answer in one line. Never mention the Q3 reorganization."]
    (do-with-real-agent-loop!
     {:thread (atom {:ok true :messages []})
      :llm    #(mut/mock-llm-response [{:type :text :text "There are 18,760 orders."}])}
     (fn [{:keys [send! requests rows]}]
       (mt/with-model-cleanup [:model/MetabotPromptSnapshot]
         (mt/with-premium-features #{:ai-controls}
           (mt/with-temporary-setting-values [metabot-chat-system-prompt instructions]
             (send! tu/base-dm-event)))
         (let [request   (first @requests)
               assistant (u/seek #(= :assistant (:role %)) (rows))
               replay    (prompt-snapshots/turn-prompt assistant)
               raw       (t2/select :metabot_prompt_snapshot :hash [:in [(:system_prompt_hash assistant)
                                                                         (:custom_instructions_hash assistant)]])]
           (is (= "slackbot.selmer" (:prompt_template assistant)))
           (is (str/includes? (:system request) instructions))
           (is (every? some? ((juxt :system_prompt_hash :tools_hash :custom_instructions_hash) assistant)))
           (if config/ee-available?
             (testing "the system prompt, the tools and the custom instructions of a Slack turn read back as they were sent"
               (is (= (:system request) (:system-prompt replay)))
               (is (= (:tools request) (:tools replay)))
               (is (= instructions (:custom-instructions replay)))
               (testing "the instance has an encryption key, and the table holds no plain custom instructions"
                 (is (= #{"system_prompt" "custom_instructions"} (set (map :kind raw))))
                 (is (not-any? #(str/includes? (str (:content %) (:encrypted_content %)) "reorganization")
                               raw))))
             (testing "OSS stores the hashes and no texts"
               (is (= {:system-prompt nil :tools nil :custom-instructions nil} replay))
               (is (empty? raw))))))))))

(deftest ^:synchronized slackbot-streaming-records-streamed-error-test
  (testing "an :error part the agent loop emits instead of throwing is still recorded on the row,
            so conversation-state does not later replay a failed turn's partial state (BOT-522)"
    (tu/with-slackbot-setup
      (let [event-body tu/base-dm-event
            finalized  (promise)]
        (tu/with-slackbot-mocks
          {:ai-text "Hello!"}
          (fn [_ctx]
            (mt/with-dynamic-fn-redefs [agent/run-agent-loop
                                        (fn [_opts]
                                          (reify clojure.lang.IReduceInit
                                            (reduce [_ rf init]
                                              (rf init {:type :error :error {:message "boom"}}))))
                                        metabot.persistence/finalize-assistant-turn!
                                        (fn [_msg-id _parts & {:as opts}]
                                          (deliver finalized opts)
                                          nil)]
              (mt/client :post 200 "metabot/slack/events"
                         (tu/slack-request-options event-body)
                         event-body)
              (let [opts (deref finalized 5000 ::timeout)]
                (is (not= ::timeout opts))
                (is (= {:message "boom"} (:error opts)))))))))))

(deftest ^:synchronized slackbot-streaming-persists-failed-conversations-test
  (testing "User row is persisted even if setup throws after it (BOT-1279). With placeholders,
            start-turn! inserts user + placeholder atomically before any setup runs."
    (tu/with-slackbot-setup
      (let [event-body tu/base-dm-event
            stored     (promise)]
        (tu/with-slackbot-mocks
          {:ai-text "Hello!"}
          (fn [_ctx]
            (mt/with-dynamic-fn-redefs [metabot.persistence/start-turn!
                                        (fn [_conv-id _profile-id _user-message & {:as opts}]
                                          (deliver stored opts)
                                          {:assistant-msg-id 1 :assistant-external-id "ext"})
                                        ;; Force setup to throw *after* start-turn! has run.
                                        slackbot.persistence/message-history
                                        (fn [& _] (throw (ex-info "boom" {})))]
              (mt/client :post 200 "metabot/slack/events"
                         (tu/slack-request-options event-body)
                         event-body)
              (let [opts (deref stored 5000 ::timeout)]
                (testing "start-turn! was called before the failure"
                  (is (not= ::timeout opts))
                  (is (some? (:slack-msg-id opts))))))))))))

(deftest ^:synchronized slackbot-streaming-never-writes-pii-columns-test
  (testing "Slack-originated rows leave ip_address/embedding_*/user_agent NULL regardless of analytics-pii-retention-enabled"
    (mt/with-premium-features #{:audit-app}
      (tu/with-slackbot-setup
        (let [event-body tu/base-dm-event]
          (doseq [flag-on? [true false]]
            (testing (str "with analytics-pii-retention-enabled=" flag-on?)
              (let [start-opts (atom [])]
                (tu/with-slackbot-mocks
                  {:ai-text "Hello!"}
                  (fn [{:keys [stop-stream-calls]}]
                    (mt/with-temporary-setting-values [analytics-pii-retention-enabled flag-on?]
                      (mt/with-dynamic-fn-redefs [metabot.persistence/start-turn!
                                                  (fn [_conv-id _profile-id _user-message & {:as opts}]
                                                    (swap! start-opts conj opts)
                                                    {:assistant-msg-id 1 :assistant-external-id "ext"})
                                                  metabot.persistence/finalize-assistant-turn!
                                                  (fn [& _] nil)]
                        (mt/client :post 200 "metabot/slack/events"
                                   (tu/slack-request-options event-body)
                                   event-body)
                        (u/poll {:thunk      #(>= (count @stop-stream-calls) 1)
                                 :done?      true?
                                 :timeout-ms 5000})))
                    (testing "start-turn! never received :hostname or :pii-info from the slackbot path"
                      (doseq [opts @start-opts]
                        (is (not (contains? opts :hostname)))
                        (is (not (contains? opts :pii-info)))))))))))))))

(deftest ^:synchronized slackbot-streaming-sets-ai-proxied-false-for-byok-test
  (testing "start-turn! receives ai-proxy? = false (and writes it to both user and assistant rows)
            for direct BYOK provider"
    (tu/with-slackbot-setup
      (let [event-body tu/base-dm-event
            start-opts (atom [])]
        (tu/with-slackbot-mocks
          {:ai-text "Hello!"}
          (fn [{:keys [stop-stream-calls]}]
            (mt/with-temporary-setting-values [llm-metabot-provider "anthropic/claude-haiku-4-5"]
              (mt/with-dynamic-fn-redefs [metabot.persistence/start-turn!
                                          (fn [_conv-id _profile-id _user-message & {:as opts}]
                                            (swap! start-opts conj opts)
                                            {:assistant-msg-id 1 :assistant-external-id "ext"})
                                          metabot.persistence/finalize-assistant-turn!
                                          (fn [& _] nil)]
                (mt/client :post 200 "metabot/slack/events"
                           (tu/slack-request-options event-body)
                           event-body)
                (u/poll {:thunk      #(>= (count @stop-stream-calls) 1)
                         :done?      true?
                         :timeout-ms 5000})))
            (testing "start-turn! received ai-proxy? = false"
              (is (=? [{:ai-proxy? false}] @start-opts)))))))))

;;; -------------------------------- BOT-2063: incomplete finish reasons --------------------------------

(defn- dm-turn-with-parts!
  "Run a DM turn whose agent loop emits `parts`, with the turn's own persistence stubbed out.

  Returns what the Slack client saw: `:appended` (every chunk of streamed text, joined with newlines),
  `:chunks` (every chunk of streamed text, as sent), `:task-updates` (every non-text chunk appended to
  the stream), `:blocks` (the finalized `stop-stream` blocks), `:deleted` (the ts of every deleted
  message) and `:posts` (the text of every posted message)."
  [parts]
  (tu/with-slackbot-setup
    (let [event-body   tu/base-dm-event
          task-updates (atom [])]
      (tu/with-slackbot-mocks
        {}
        (fn [{:keys [append-text-calls stop-stream-calls delete-calls post-calls]}]
          (mt/with-dynamic-fn-redefs [agent/run-agent-loop
                                      (fn [_opts]
                                        (reify clojure.lang.IReduceInit
                                          (reduce [_ rf init]
                                            (reduce rf init parts))))
                                      metabot.persistence/start-turn!
                                      (fn [& _] {:assistant-msg-id 1 :assistant-external-id "ext"})
                                      metabot.persistence/finalize-assistant-turn!
                                      (fn [& _] nil)
                                      ;; Text goes through the mocked `append-markdown-text`, so this sees
                                      ;; only the task updates.
                                      slackbot.client/append-stream
                                      (fn [_client _channel _stream-ts chunks]
                                        (swap! task-updates into chunks)
                                        {:ok true})]
            (mt/client :post 200 "metabot/slack/events"
                       (tu/slack-request-options event-body)
                       event-body)
            (u/poll {:thunk      #(pos? (count @stop-stream-calls))
                     :done?      true?
                     :timeout-ms 5000})
            {:appended     (str/join "\n" @append-text-calls)
             :chunks       @append-text-calls
             :task-updates @task-updates
             :blocks       (:blocks (first @stop-stream-calls))
             :deleted      (mapv :ts @delete-calls)
             :posts        (mapv :text @post-calls)}))))))

(deftest ^:synchronized slackbot-dm-separates-text-blocks-test
  (testing "two text blocks of one response show as two paragraphs, and the deltas of one block join with nothing"
    (let [{:keys [appended]} (dm-turn-with-parts! [{:type :text :id "t1" :text "First "}
                                                   {:type :text :id "t1" :text "point."}
                                                   {:type :text :id "t2" :text "Second point."}])]
      (is (= "First point.\n\nSecond point." appended))))
  (testing "an adapter that gives text no ids gets no separator"
    (let [{:keys [appended]} (dm-turn-with-parts! [{:type :text :text "First "}
                                                   {:type :text :text "point."}])]
      (is (= "First point." appended)))))

(deftest ^:synchronized slackbot-channel-separates-text-blocks-test
  (testing "the channel reply shows two text blocks of one response as two paragraphs"
    (tu/with-slackbot-setup
      (let [event-body tu/base-mention-event]
        (tu/with-slackbot-mocks
          {}
          (fn [{:keys [post-calls]}]
            (mt/with-dynamic-fn-redefs [agent/run-agent-loop
                                        (fn [_opts]
                                          (reify clojure.lang.IReduceInit
                                            (reduce [_ rf init]
                                              (reduce rf init [{:type :text :id "t1" :text "First point."}
                                                               {:type :reasoning :id "r1" :text "Next."}
                                                               {:type :text :id "t2" :text "Second point."}]))))
                                        metabot.persistence/start-turn!
                                        (fn [& _] {:assistant-msg-id 1 :assistant-external-id "ext"})
                                        metabot.persistence/finalize-assistant-turn!
                                        (fn [& _] nil)]
              (mt/client :post 200 "metabot/slack/events"
                         (tu/slack-request-options event-body)
                         event-body)
              (u/poll {:thunk      #(pos? (count @post-calls))
                       :done?      true?
                       :timeout-ms 5000})
              (is (some #{"First point.\n\nSecond point."} (keep :text @post-calls))))))))))

(deftest ^:synchronized slackbot-channel-separates-text-blocks-across-tool-test
  (testing "the channel reply shows text before and after a tool call as two paragraphs"
    (tu/with-slackbot-setup
      (let [event-body tu/base-mention-event]
        (tu/with-slackbot-mocks
          {}
          (fn [{:keys [post-calls]}]
            (mt/with-dynamic-fn-redefs [agent/run-agent-loop
                                        (fn [_opts]
                                          (reify clojure.lang.IReduceInit
                                            (reduce [_ rf init]
                                              (reduce rf init [{:type :text :id "t1" :text "Let me check."}
                                                               {:type :tool-input :id "call-1" :function "search"
                                                                :arguments {:term_queries ["orders"]}}
                                                               {:type :tool-output :id "call-1"
                                                                :result {:output "No results."}}
                                                               {:type :text :id "t2" :text "Done."}]))))
                                        metabot.persistence/start-turn!
                                        (fn [& _] {:assistant-msg-id 1 :assistant-external-id "ext"})
                                        metabot.persistence/finalize-assistant-turn!
                                        (fn [& _] nil)]
              (mt/client :post 200 "metabot/slack/events"
                         (tu/slack-request-options event-body)
                         event-body)
              (u/poll {:thunk      #(pos? (count @post-calls))
                       :done?      true?
                       :timeout-ms 5000})
              (is (= ["Let me check.\n\nDone."] (keep :text @post-calls))
                  "one message, with a paragraph break where the tool ran"))))))))

(defn- tool-call
  "The input and output parts of one successful `search` call with the id `id`."
  [id]
  [{:type :tool-input :id id :function "search" :arguments {:term_queries ["orders"]}}
   {:type :tool-output :id id :result {:output "No results."}}])

(defn- channel-reply-texts!
  "The text of each message that a channel reply posts when the agent loop yields `parts`."
  [parts]
  (let [texts (atom nil)]
    (tu/with-slackbot-setup
      (let [event-body tu/base-mention-event]
        (tu/with-slackbot-mocks
          {}
          (fn [{:keys [post-calls]}]
            (mt/with-dynamic-fn-redefs [agent/run-agent-loop
                                        (fn [_opts]
                                          (reify clojure.lang.IReduceInit
                                            (reduce [_ rf init]
                                              (reduce rf init parts))))
                                        metabot.persistence/start-turn!
                                        (fn [& _] {:assistant-msg-id 1 :assistant-external-id "ext"})
                                        metabot.persistence/finalize-assistant-turn!
                                        (fn [& _] nil)]
              (mt/client :post 200 "metabot/slack/events"
                         (tu/slack-request-options event-body)
                         event-body)
              (u/poll {:thunk      #(pos? (count @post-calls))
                       :done?      true?
                       :timeout-ms 5000})
              (reset! texts (vec (keep :text @post-calls))))))))
    @texts))

(deftest ^:synchronized slackbot-channel-break-around-tool-calls-test
  (testing "a tool call before any text adds no break"
    (is (= ["Done."]
           (channel-reply-texts! (concat (tool-call "c1")
                                         [{:type :text :id "t1" :text "Done."}])))))
  (testing "text that already ends with a break gets no second one"
    (is (= ["Let me check.\n\nDone."]
           (channel-reply-texts! (concat [{:type :text :id "t1" :text "Let me check.\n\n"}]
                                         (tool-call "c1")
                                         [{:type :text :id "t2" :text "Done."}])))))
  (testing "two tool calls in a row add one break"
    (is (= ["A.\n\nB."]
           (channel-reply-texts! (concat [{:type :text :id "t1" :text "A."}]
                                         (tool-call "c1")
                                         (tool-call "c2")
                                         [{:type :text :id "t2" :text "B."}]))))
    (testing "also when both calls are in one step"
      (is (= ["A.\n\nB."]
             (channel-reply-texts! [{:type :text :id "t1" :text "A."}
                                    (first (tool-call "c1"))
                                    (first (tool-call "c2"))
                                    (second (tool-call "c1"))
                                    (second (tool-call "c2"))
                                    {:type :text :id "t2" :text "B."}])))))
  (testing "text that ends with whitespace gets one clean break"
    (is (= ["A.\n\nB."]
           (channel-reply-texts! (concat [{:type :text :id "t1" :text "A.\n"}]
                                         (tool-call "c1")
                                         [{:type :text :id "t2" :text "B."}]))))
    (is (= ["A.\n\nB."]
           (channel-reply-texts! (concat [{:type :text :id "t1" :text "A.  "}]
                                         (tool-call "c1")
                                         [{:type :text :id "t2" :text "B."}])))))
  (testing "a tool call with no text after it leaves no trailing break"
    (is (= ["A."]
           (channel-reply-texts! (concat [{:type :text :id "t1" :text "A."}]
                                         (tool-call "c1")))))))

(defn- separated-texts
  "The text of each text part that [[slackbot.streaming/separate-text-blocks-xf]] gives for `parts`, joined."
  [parts]
  (->> (into [] (#'slackbot.streaming/separate-text-blocks-xf) parts)
       (filter #(= :text (:type %)))
       (map :text)
       str/join))

(deftest ^:parallel separate-text-blocks-xf-drops-blank-lines-at-block-start-test
  (testing "a block that starts with blank lines gets one separator, not two"
    (is (= "Answer.\n\nMore."
           (separated-texts [{:type :text :id "t1" :text "Answer."}
                             {:type :text :id "t2" :text "\n\nMore."}])))
    (testing "also when the blank lines are a part of their own"
      (is (= "Answer.\n\nMore."
             (separated-texts [{:type :text :id "t1" :text "Answer."}
                               {:type :text :id "t2" :text "\n\n"}
                               {:type :text :id "t2" :text "More."}])))))
  (testing "text after a tool call keeps its blank lines, because the DM break there can come after it"
    (is (= "A.\n\nB."
           (separated-texts (concat [{:type :text :id "t1" :text "A."}]
                                    (tool-call "c1")
                                    [{:type :text :id "t2" :text "\n\nB."}])))))
  (testing "an indent on the first line of a block stays"
    (is (= "A.\n\n    code"
           (separated-texts [{:type :text :id "t1" :text "A."}
                             {:type :text :id "t2" :text "\n    code"}]))))
  (testing "an indent that comes as a part of its own stays"
    (is (= "A.\n\n    code"
           (separated-texts [{:type :text :id "t1" :text "A."}
                             {:type :text :id "t2" :text "    "}
                             {:type :text :id "t2" :text "code"}]))))
  (testing "a part of only spaces, then a newline, leaves no blank line"
    (is (= "A.\n\nMore."
           (separated-texts [{:type :text :id "t1" :text "A."}
                             {:type :text :id "t2" :text "  "}
                             {:type :text :id "t2" :text "\nMore."}]))))
  (testing "a break inside one block stays"
    (is (= "A.\n\nB."
           (separated-texts [{:type :text :id "t1" :text "A."}
                             {:type :text :id "t1" :text "\n\nB."}])))
    (testing "also when it comes as a part of its own"
      (is (= "A.\n\nB."
             (separated-texts [{:type :text :id "t1" :text "A."}
                               {:type :text :id "t1" :text "\n\n"}
                               {:type :text :id "t1" :text "B."}]))))))

(deftest ^:parallel separate-text-blocks-xf-drops-blank-lines-at-block-end-test
  (testing "a block that ends with blank lines gets one separator, not two"
    (is (= "Answer.\n\nMore."
           (separated-texts [{:type :text :id "t1" :text "Answer.\n\n"}
                             {:type :text :id "t2" :text "More."}])))
    (testing "also when the blank lines are a part of their own"
      (is (= "Answer.\n\nMore."
             (separated-texts [{:type :text :id "t1" :text "Answer."}
                               {:type :text :id "t1" :text "\n"}
                               {:type :text :id "t1" :text "\n"}
                               {:type :text :id "t2" :text "More."}]))))
    (testing "also when the new block starts with blank lines too"
      (is (= "Answer.\n\nMore."
             (separated-texts [{:type :text :id "t1" :text "Answer.\n\n"}
                               {:type :text :id "t2" :text "\n\nMore."}]))))
    (testing "also with reasoning between the blocks"
      (is (= "Answer.\n\nMore."
             (separated-texts [{:type :text :id "t1" :text "Answer.\n\n"}
                               {:type :reasoning :id "r1" :text "Next."}
                               {:type :text :id "t2" :text "More."}])))))
  (testing "blank lines that no new block follows are sent unchanged"
    (testing "at the end of the stream"
      (is (= "Answer.\n\n"
             (separated-texts [{:type :text :id "t1" :text "Answer.\n\n"}]))))
    (testing "before a tool call, in front of it"
      (is (= [{:type :text :id "t1" :text "A."}
              {:type :text :id "t1" :text "\n\n"}
              {:type :tool-input :id "c1"}]
             (into [] (#'slackbot.streaming/separate-text-blocks-xf)
                   [{:type :text :id "t1" :text "A.\n\n"}
                    {:type :tool-input :id "c1"}])))))
  (testing "an early stop sends nothing after it"
    (is (= [{:type :text :id "t1" :text "A."}]
           (into [] (comp (#'slackbot.streaming/separate-text-blocks-xf) (take 1))
                 [{:type :text :id "t1" :text "A.\n\n"}
                  {:type :text :id "t2" :text "B."}])))))

(deftest ^:synchronized slackbot-channel-drops-blank-lines-at-block-end-test
  (testing "the channel reply shows a block that ends with blank lines, and the next block, with one break"
    (is (= ["Answer.\n\nMore."]
           (channel-reply-texts! [{:type :text :id "t1" :text "Answer.\n\n"}
                                  {:type :text :id "t2" :text "More."}])))))

(defn- context-texts
  "The mrkdwn text of every `context` block in `blocks`."
  [blocks]
  (for [block blocks
        :when (= "context" (:type block))
        element (:elements block)]
    (:text element)))

(def ^:private no-response-copy
  "I wasn't able to generate a response. Please try again.")

(deftest ^:synchronized slackbot-dm-length-reply-has-notice-block-test
  (testing "a truncated DM reply carries the notice as a block, and persists the reason (AC1, AC6)"
    (tu/with-slackbot-setup
      (let [event-body   tu/base-dm-event
            real-finalize (mt/original-fn #'metabot.persistence/finalize-assistant-turn!)
            assistant-pk (promise)]
        ;; Real persistence, so the row this asserts on is the one production would write.
        (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
          (tu/with-slackbot-mocks
            {}
            (fn [{:keys [append-text-calls stop-stream-calls]}]
              (mt/with-dynamic-fn-redefs [agent/run-agent-loop
                                          (fn [_opts]
                                            (reify clojure.lang.IReduceInit
                                              (reduce [_ rf init]
                                                (-> init
                                                    (rf {:type :text :text "Orders peaked in"})
                                                    (rf {:type :usage :finish-reason "length"
                                                         :model "m" :usage {:promptTokens 10 :completionTokens 5}})))))
                                          metabot.self/context-window-tokens (constantly 15)
                                          metabot.persistence/finalize-assistant-turn!
                                          (fn [msg-id parts & opts]
                                            (deliver assistant-pk msg-id)
                                            (apply real-finalize msg-id parts opts))]
                (mt/client :post 200 "metabot/slack/events"
                           (tu/slack-request-options event-body)
                           event-body)
                (u/poll {:thunk      #(pos? (count @stop-stream-calls))
                         :done?      true?
                         :timeout-ms 5000})
                (let [blocks   (:blocks (first @stop-stream-calls))
                      appended (str/join "\n" @append-text-calls)
                      pk       (deref assistant-pk 5000 ::timeout)]
                  (testing "the notice is a context block, ahead of the feedback buttons"
                    (is (= ["context" "context_actions"] (mapv :type blocks)))
                    (is (= ["_Response from Metabot was cut off because it hit the maximum length_"]
                           (context-texts blocks))))
                  (testing "and never reaches the streamed text `thread->history` replays to the model"
                    (is (str/includes? appended "Orders peaked in"))
                    (is (not (str/includes? appended "cut off"))))
                  (testing "the turn persists the reason and the full window, and stays a finished turn"
                    (is (not= ::timeout pk))
                    (is (=? {:finish_reason "length" :finished true :context_window_full true}
                            (t2/select-one :model/MetabotMessage :id pk)))))))))))))

(deftest ^:synchronized slackbot-dm-textless-content-filter-reply-test
  (testing "a filtered reply with no text drops the placeholder, says so, and explains why (AC6, AC7)"
    (let [{:keys [appended blocks deleted]}
          (dm-turn-with-parts! [{:type :usage :finish-reason "content-filter"}])]
      (is (some #{"placeholder-1"} deleted)
          "the _Thinking..._ placeholder is deleted rather than left standing")
      (is (not (str/includes? appended no-response-copy))
          "the copy is a block, never streamed text `thread->history` would replay to the model")
      (is (= ["_Response from Metabot was stopped by a content filter. Try rephrasing your question._"]
             (context-texts blocks))
          "the notice already says why the reply is empty, so the \"couldn't answer\" copy is not stacked on it"))))

(deftest ^:synchronized slackbot-dm-max-iterations-reply-has-notice-block-test
  (testing "a turn the agent loop stopped at its step limit says so"
    (let [{:keys [blocks]} (dm-turn-with-parts! [{:type :text :text "Working on it"}
                                                 {:type :finish :finish-reason :max-iterations}])]
      (is (= ["_Metabot paused after reaching its step limit for this response_"]
             (context-texts blocks))))))

(deftest ^:synchronized slackbot-dm-textless-stop-reply-test
  (testing "a reply with no text and no reason still drops the placeholder and says something (AC7)"
    (let [{:keys [appended blocks deleted]} (dm-turn-with-parts! [])]
      (is (some #{"placeholder-1"} deleted))
      (is (not (str/includes? appended no-response-copy))
          "the copy is a block, never streamed text `thread->history` would replay to the model")
      (is (= [(str "_" no-response-copy "_")] (context-texts blocks))
          "nothing stopped this turn early, so the \"couldn't answer\" copy is the only aside"))))

(deftest ^:synchronized slackbot-dm-whitespace-only-reply-test
  (testing "a reply of only whitespace is an empty reply, like the channel path, which trims first"
    (let [{:keys [blocks deleted]} (dm-turn-with-parts! [{:type :text :text "\n\n"}])]
      (is (some #{"placeholder-1"} deleted))
      (is (= [(str "_" no-response-copy "_")] (context-texts blocks))
          "whitespace is invisible in Slack, so the \"couldn't answer\" copy still shows"))))

(deftest ^:synchronized slackbot-dm-textless-reply-with-viz-has-no-fallback-test
  (testing "a reply that is only a visualization is not an empty reply -- no fallback copy (AC7)"
    (let [{:keys [appended blocks deleted]}
          (dm-turn-with-parts! [{:type :data :data-type "static_viz" :data {:entity_id 101}}])]
      (is (some #{"placeholder-1"} deleted))
      (is (not (str/includes? appended no-response-copy))
          "the chart is the answer, so claiming no response would contradict it")
      (is (= ["section" "image" "context_actions"] (mapv :type blocks))))))

(def ^:private search-tool-parts
  "A tool call and its result, which the DM path shows as a task update."
  [{:type :tool-input :id "call-1" :function "search" :arguments {:term_queries ["orders"]}}
   {:type :tool-output :id "call-1" :result {:output "No results."}}])

(deftest ^:synchronized slackbot-dm-tool-outcome-status-test
  (doseq [[outcome status] [[{:output "OK"} "complete"]
                            [{:output "OK" :error nil} "complete"]
                            [{:output "Invalid arguments: private detail"
                              :error  {:class :validation :code :invalid-arguments}} "error"]
                            [{:output "Card 123 not found: private detail"
                              :error  {:class :recoverable :code :test/not-found}} "error"]
                            [{:output "This call failed (:internal)"
                              :error  {:class :unrecoverable :code :internal
                                       :user-message "Private detail"}} "error"]]]
    (testing (pr-str outcome)
      (let [{:keys [appended task-updates]}
            (dm-turn-with-parts! [{:type :tool-input :id "call-1" :function "static_viz"
                                   :arguments {:entity_id 123}}
                                  {:type :tool-output :id "call-1" :result outcome}])]
        (is (= [{:type "task_update" :id "call-1" :title "Running query" :status "in_progress"}
                {:type "task_update" :id "call-1" :title "Running query" :status status}]
               task-updates))
        (is (= "\n\n" appended))))))

(deftest ^:synchronized slackbot-dm-drops-blank-lines-at-block-end-test
  (testing "the DM stream shows a block that ends with blank lines, and the next block, with one break"
    (let [{:keys [chunks]} (dm-turn-with-parts! [{:type :text :id "t1" :text "Answer.\n\n"}
                                                 {:type :text :id "t2" :text "More."}])]
      (is (= "Answer.\n\nMore." (str/join chunks))
          (pr-str chunks)))))

(deftest ^:synchronized slackbot-dm-textless-reply-with-tool-progress-has-no-fallback-test
  (testing "a reply that showed tool progress is not an empty reply -- no fallback copy"
    (let [{:keys [appended blocks task-updates deleted]} (dm-turn-with-parts! search-tool-parts)]
      (is (= [["task_update" "in_progress"] ["task_update" "complete"]]
             (mapv (juxt :type :status) task-updates))
          "the user watched the tool run")
      (is (some #{"placeholder-1"} deleted))
      (is (not (str/includes? appended no-response-copy))
          "claiming no response would contradict the progress the user just watched")
      (is (empty? (context-texts blocks))
          "nor as a block")))
  (testing "a step-limited turn that only ran tools keeps its notice, still without the fallback"
    (let [{:keys [appended blocks]}
          (dm-turn-with-parts! (conj search-tool-parts {:type :finish :finish-reason :max-iterations}))]
      (is (= ["_Metabot paused after reaching its step limit for this response_"]
             (context-texts blocks)))
      (is (not (str/includes? appended no-response-copy))))))

(deftest ^:synchronized slackbot-dm-error-part-suppresses-finish-reason-notice-test
  (testing "a turn that errored shows only the error copy, never a second notice about the reason"
    (let [{:keys [appended blocks]}
          (dm-turn-with-parts! [{:type :error :error {:message    "nope"
                                                      :error-code "permission_denied"}}
                                {:type :usage :finish-reason "length"}])]
      (is (str/includes? appended "You do not have permission to use the AI assistant."))
      (is (empty? (context-texts blocks))
          "the error is the whole story; web reload treats such a turn as errored too"))))

;;; ------------------------------------------------ Flush throttle tests ------------------------------------------------

(defn- make-test-callbacks
  "Create streaming callbacks with mocked Slack client functions.
   Returns the callbacks map plus atoms tracking append calls."
  []
  (let [append-calls (atom [])
        client       {:token "xoxb-test"}]
    (mt/with-dynamic-fn-redefs
      [slackbot.client/start-stream         (fn [_ opts]
                                              {:stream_ts "s1" :channel (:channel opts) :thread_ts (:thread_ts opts)})
       slackbot.client/append-stream        (constantly {:ok true})
       slackbot.client/append-markdown-text (fn [_ _ _ text]
                                              (swap! append-calls conj text)
                                              {:ok true})
       slackbot.client/delete-message       (constantly {:ok true})]
      (let [cbs (#'slackbot.streaming/make-streaming-callbacks
                 client {:channel "C1" :thread-ts "t1" :team-id "T1" :user-id "U1"})]
        {:cbs          cbs
         :append-calls append-calls}))))

(deftest on-text-respects-batch-size-test
  (testing "on-text does not flush until pending text reaches min-text-batch-size"
    (let [{:keys [cbs append-calls]} (make-test-callbacks)
          {:keys [on-text request-flush! slack-writer]} cbs
          batch-size @#'slackbot.streaming/min-text-batch-size]
      ;; Send text just under the threshold — should not trigger a flush
      (on-text (apply str (repeat (dec batch-size) "a")))
      (await slack-writer)
      (is (= 0 (count @append-calls))
          "No flush should occur when text is under the batch size threshold")
      ;; Push over the threshold
      (on-text "ab")
      (await slack-writer)
      (is (= 1 (count @append-calls))
          "Flush should occur once text crosses the batch size threshold")
      ;; Force-flush to clean up
      (request-flush! true)
      (await slack-writer))))

(deftest flush-throttle-test
  (testing "rapid flushes are throttled by min-flush-interval-ns"
    (let [{:keys [cbs append-calls]} (make-test-callbacks)
          {:keys [on-text request-flush! slack-writer]} cbs
          batch-size @#'slackbot.streaming/min-text-batch-size
          big-text   (apply str (repeat (inc batch-size) "x"))]
      ;; First flush should go through immediately (last-flush-at starts at 0)
      (on-text big-text)
      (await slack-writer)
      (is (= 1 (count @append-calls)) "First flush should succeed immediately")
      ;; Second flush right after should be throttled
      (on-text big-text)
      (await slack-writer)
      (is (= 1 (count @append-calls)) "Second flush should be throttled")
      ;; Force flush bypasses throttle
      (request-flush! true)
      (await slack-writer)
      (is (= 2 (count @append-calls)) "Force flush should bypass throttle"))))

(deftest viz-prefetch-replacement-test
  (let [prefetch (atom {})
        on-data  (#'slackbot.streaming/make-viz-prefetch-callback prefetch)
        viz      (fn [id replaces] {:type "adhoc_viz" :value {:query_id id :title id :replaces replaces}})]
    (doseq [failure [:query :upload nil]]
      (testing (str "Replacement failure: " (pr-str failure))
        (reset! prefetch {})
        (mt/with-dynamic-fn-redefs [slackbot.streaming/generate-viz-output
                                    (fn [{{:keys [query_id]} :value}]
                                      (case (when (= query_id "rewrite") failure)
                                        :query  (throw (ex-info "query failed" {}))
                                        :upload {:type :image, :content (byte-array [0])}
                                        {:type :table, :content []}))
                                    channel.slack/upload-file!
                                    (fn [& _] (throw (ex-info "upload failed" {})))]
          (try
            (on-data 1 (viz "original" nil))
            (on-data 2 (viz "unrelated" nil))
            (on-data 3 (viz "rewrite" "original"))
            (is (= [1 2 3] (sort (keys @prefetch))))
            (let [{:keys [blocks errors]} (#'slackbot.streaming/collect-viz-blocks @prefetch)]
              (is (= (if failure ["original" "unrelated"] ["unrelated" "rewrite"])
                     (mapv #(get-in % [:text :text]) blocks)))
              (is (= (if failure [(str (name failure) " failed")] []) (mapv ex-message errors))))
            (finally
              (#'slackbot.streaming/cancel-prefetched-viz! prefetch))))))))

(deftest viz-prefetch-replacement-chain-test
  (let [prefetch (atom {})
        on-data  (#'slackbot.streaming/make-viz-prefetch-callback prefetch)
        viz      (fn [id replaces] {:type "adhoc_viz" :value {:query_id id :title id :replaces replaces}})]
    (mt/with-dynamic-fn-redefs [slackbot.streaming/generate-viz-output (constantly {:type :table, :content []})]
      (try
        (on-data 1 (viz "original" nil))
        (on-data 2 (viz "first rewrite" "original"))
        (on-data 3 (viz "final rewrite" "first rewrite"))
        (let [{:keys [blocks errors]} (#'slackbot.streaming/collect-viz-blocks @prefetch)]
          (is (= ["final rewrite"] (mapv #(get-in % [:text :text]) blocks)))
          (is (empty? errors)))
        (finally
          (#'slackbot.streaming/cancel-prefetched-viz! prefetch))))))
