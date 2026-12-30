(ns metabase.slackbot.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.analytics.prometheus-test :as prometheus-test]
   [metabase.app-db.encryption-test-util :as encryption-tu]
   [metabase.channel.settings :as channel.settings]
   [metabase.metabot.agent.core :as agent]
   [metabase.server.settings :as server.settings]
   [metabase.slackbot.api :as slackbot]
   [metabase.slackbot.client :as slackbot.client]
   [metabase.slackbot.persistence :as slackbot.persistence]
   [metabase.slackbot.query :as slackbot.query]
   [metabase.slackbot.settings :as slackbot.settings]
   [metabase.slackbot.streaming :as slackbot.streaming]
   [metabase.slackbot.test-util :as tu]
   [metabase.sso.settings :as sso-settings]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once
  (fixtures/initialize :test-users)
  (encryption-tu/with-encrypted-app-db-fixture tu/test-encryption-key))

(deftest manifest-endpoint-test
  (testing "GET /api/slack/manifest with metabot-v3 feature"
    (mt/with-temporary-setting-values [site-url "https://localhost:3000"]
      (testing "with site-url configured"
        (testing "admins can access manifest"
          (let [response (mt/user-http-request :crowberto :get 200 "slack/manifest")]
            (is (map? response))
            (is (contains? response :display_information))
            (is (contains? response :features))
            (is (contains? response :oauth_config))
            (is (contains? response :settings))
            (let [scopes (set (get-in response [:oauth_config :scopes :bot]))]
              (is (contains? scopes "reactions:read"))
              (is (contains? scopes "reactions:write")))))
        (testing "non-admins cannot access manifest"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 "slack/manifest"))))))
    (mt/with-temporary-setting-values [site-url nil]
      (testing "without site-url configured"
        (testing "raises a 503 error"
          (is (= "You must configure a site-url for Slack integration to work."
                 (mt/user-http-request :crowberto :get 503 "slack/manifest"))))))))

(deftest ^:synchronized events-endpoint-test
  (testing "POST /api/metabot/slack/events"
    (tu/with-slackbot-setup
      (testing "handles URL verification challenge"
        (let [body {:type "url_verification"
                    :token "Jhj5dZrVaK7ZwHHjRyZWbDl"
                    :challenge "3eZbrw1aBm2rZgRNFdxV2595E9CY3gmdALWMmHkvFXO7tYXAYM8P"}
              response (mt/client :post 200 "metabot/slack/events"
                                  (tu/slack-request-options body)
                                  body)]
          (is (= "3eZbrw1aBm2rZgRNFdxV2595E9CY3gmdALWMmHkvFXO7tYXAYM8P" response))))
      (testing "handles 'unknown' events with ack message"
        (let [body {:type "event_callback"
                    :event {:type "team_rename"
                            :event_ts "1234567890.000001"}}
              response (mt/client :post 200 "metabot/slack/events"
                                  (tu/slack-request-options body)
                                  body)]
          (is (= "ok" response))))
      (testing "handles message.im events"
        (let [body     (-> tu/base-dm-event
                           (assoc-in [:event :channel] "D123")
                           (assoc-in [:event :text] "Hello from DM"))
              response (mt/client :post 200 "metabot/slack/events"
                                  (tu/slack-request-options body)
                                  body)]
          (is (= "ok" response))))
      (testing "rejects requests without valid signature"
        (is (= "Slack request signature is not valid."
               (mt/client :post 401 "metabot/slack/events"
                          {:request-options {:headers {"x-slack-signature" "v0=invalid"
                                                       "x-slack-request-timestamp" "1234567890"}}}
                          {:type "url_verification"
                           :challenge "test"})))))))

(deftest ^:synchronized interactive-endpoint-test
  (testing "POST /api/metabot/slack/interactive acknowledges a payload it does not handle with an empty 200"
    (tu/with-slackbot-setup
      (let [body {:payload (json/encode {:type "shortcut"})}]
        (is (nil? (mt/client :post 200 "metabot/slack/interactive"
                             (tu/slack-request-options body)
                             body)))))))

(deftest ^:synchronized feature-flag-test
  (testing "POST /api/metabot/slack/events"
    (testing "ack events even when metabot-v3 feature is disabled to prevent Slack retries"
      (tu/with-slackbot-setup
        (mt/with-dynamic-fn-redefs [slackbot.settings/unobfuscated-metabot-slack-signing-secret (constantly tu/test-signing-secret)]
          (let [body     (assoc-in tu/base-dm-event [:event :channel] "D123")
                response (mt/client :post 200 "metabot/slack/events"
                                    (tu/slack-request-options body)
                                    body)]
            (is (= "ok" response) "Should ACK the event with 200 OK")))))))

(deftest ^:synchronized edited-message-ignored-test
  (testing "POST /events ignores edited messages"
    (tu/with-slackbot-setup
      (doseq [[desc event-mod] [["with :edited key" {:edited {:user "U123" :ts "123"}}]
                                ["with message_changed subtype" {:subtype "message_changed"}]]]
        (testing desc
          (let [event-body (update tu/base-dm-event :event merge {:text "Edited message"} event-mod)]
            (tu/with-slackbot-mocks
              {:ai-text "Should not be called"}
              (fn [{:keys [post-calls ephemeral-calls]}]
                (let [response (mt/client :post 200 "metabot/slack/events"
                                          (tu/slack-request-options event-body)
                                          event-body)]
                  (is (= "ok" response))
                  (Thread/sleep 200)
                  (is (= 0 (count @post-calls)))
                  (is (= 0 (count @ephemeral-calls))))))))))))

(deftest ^:synchronized message-deleted-ignored-test
  (testing "POST /events ignores message_deleted events"
    (tu/with-slackbot-setup
      (let [event-body (update tu/base-dm-event :event merge {:subtype "message_deleted"})
            ignored    (atom false)]
        (mt/with-dynamic-fn-redefs [slackbot/ignore-event  (fn [_] (reset! ignored true))
                                    slackbot/process-async (fn [& _] (throw (ex-info "process-async should not be called" {})))]
          (tu/with-slackbot-mocks
            {:ai-text "Should not be called"}
            (fn [{:keys [post-calls]}]
              (let [response (mt/client :post 200 "metabot/slack/events"
                                        (tu/slack-request-options event-body)
                                        event-body)]
                (is (= "ok" response))
                (is @ignored "Event should have been routed to ignore-event")
                (is (= 0 (count @post-calls)))))))))))

(deftest ^:synchronized slackbot-disabled-setting-test
  (testing "POST /events acks but does not process when slack-connect-enabled is false"
    (tu/with-slackbot-setup
      (mt/with-temporary-setting-values [sso-settings/slack-connect-enabled false]
        (doseq [[desc event-body]
                [["message.im event"  (assoc-in tu/base-dm-event [:event :channel] "D123")]
                 ["app_mention event" tu/base-mention-event]]]
          (testing desc
            (tu/with-slackbot-mocks
              {:ai-text "Should not be called"}
              (fn [{:keys [post-calls delete-calls ephemeral-calls]}]
                (let [response (mt/client :post 200 "metabot/slack/events"
                                          (tu/slack-request-options event-body)
                                          event-body)]
                  (is (= "ok" response))
                  (Thread/sleep 200)
                  (is (= 0 (count @post-calls)) "No messages should be posted")
                  (is (= 0 (count @delete-calls)) "No messages should be deleted")
                  (is (= 0 (count @ephemeral-calls)) "No ephemeral messages should be sent"))))))))))

(deftest ^:synchronized user-message-triggers-response-test
  (testing "POST /events with user message triggers AI response via Slack streaming"
    (tu/with-slackbot-setup
      (let [mock-ai-text "Here is your answer"
            event-body   tu/base-dm-event]
        (tu/with-slackbot-mocks
          {:ai-text mock-ai-text}
          (fn [{:keys [stream-calls append-text-calls stop-stream-calls
                       add-reaction-calls remove-reaction-calls]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options event-body)
                                      event-body)]
              (is (= "ok" response))
              (u/poll {:thunk #(>= (count @stop-stream-calls) 1)
                       :done? true?
                       :timeout-ms 5000})
              (testing "stream was started"
                (is (= 1 (count @stream-calls)))
                (is (= "C123" (:channel (first @stream-calls)))))
              (testing "AI response was streamed"
                (is (some #(= mock-ai-text %) @append-text-calls)))
              (testing "stream was stopped"
                (is (= 1 (count @stop-stream-calls))))
              (testing "no reactions are added for DMs"
                (is (empty? @add-reaction-calls))
                (is (empty? @remove-reaction-calls))))))))))

(deftest ^:synchronized app-mention-triggers-response-test
  (testing "POST /events with app_mention uses visible channel reply (not streaming)"
    (tu/with-slackbot-setup
      (let [mock-ai-text "Here is your answer"
            channel-id   "C-MENTION-TEST"
            event-body   (assoc-in tu/base-mention-event [:event :channel] channel-id)]
        (tu/with-slackbot-mocks
          {:ai-text mock-ai-text}
          (fn [{:keys [post-calls stream-calls stop-stream-calls]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options event-body)
                                      event-body)]
              (is (= "ok" response))
              ;; Poll on the slack_msg_id backfill rather than the post call. The backfill runs after
              ;; post-thread-reply returns, so waiting on post-calls alone races the DB update in CI.
              (u/poll {:thunk      #(t2/select-one :model/MetabotMessage
                                                   :channel_id channel-id :role "assistant"
                                                   :slack_msg_id [:not= nil])
                       :done?      some?
                       :timeout-ms 5000})
              (testing "a single threaded reply is posted with the answer"
                (is (= 1 (count @post-calls)))
                (is (str/includes? (:text (first @post-calls)) mock-ai-text))
                (is (= "1234567890.000001" (:thread_ts (first @post-calls)))))
              (testing "streaming APIs are not used for app mentions"
                (is (empty? @stream-calls))
                (is (empty? @stop-stream-calls)))
              (testing "assistant message in DB has slack_msg_id backfilled"
                (let [msg (t2/select-one :model/MetabotMessage :channel_id channel-id :role "assistant")]
                  (is (some? (:slack_msg_id msg))))))))))))

(deftest ^:synchronized app-mention-long-answer-fits-slack-blocks-test
  (testing "POST /events with app_mention truncates a long answer so Slack accepts it (BOT-1606)"
    (tu/with-slackbot-setup
      (let [channel-id "C-LONG-ANSWER-TEST"
            event-body (assoc-in tu/base-mention-event [:event :channel] channel-id)]
        (tu/with-slackbot-mocks
          {:ai-text tu/oversized-answer}
          (fn [{:keys [post-calls]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options event-body)
                                      event-body)]
              (is (= "ok" response))
              (u/poll {:thunk      #(t2/select-one :model/MetabotMessage
                                                   :channel_id channel-id :role "assistant"
                                                   :slack_msg_id [:not= nil])
                       :done?      some?
                       :timeout-ms 5000})
              (is (= 1 (count @post-calls)))
              (let [blocks (:blocks (first @post-calls))]
                (testing "no block is over its limit -- unlike the untruncated answer"
                  (is (nil? (tu/oversized-block-error blocks)))
                  ;; The control has to name the block type the answer actually goes in, or it would
                  ;; assert a section rule no longer in play and pass whatever the code does.
                  (is (some? (tu/oversized-block-error [{:type "markdown" :text tu/oversized-answer}]))
                      "the answer really is past the limit, so the case under test is the real one"))
                (testing "the answer is cut to the limit, and the message says why"
                  (is (= tu/slack-markdown-text-limit
                         (count (:text (first blocks)))))
                  (is (some (fn [block]
                              (and (= "context" (:type block))
                                   (str/includes? (get-in block [:elements 0 :text])
                                                  "too long to post in Slack")))
                            blocks)))))))))))

(deftest ^:synchronized stream-start-failure-test
  (testing "When start-stream fails, falls back to a regular message"
    (tu/with-slackbot-setup
      (let [event-body tu/base-dm-event]
        (tu/with-slackbot-mocks
          {:ai-text "Here is your answer"}
          (fn [{:keys [post-calls stop-stream-calls]}]
            (mt/with-dynamic-fn-redefs
              [slackbot.client/start-stream (constantly nil)]
              (let [response (mt/client :post 200 "metabot/slack/events"
                                        (tu/slack-request-options event-body)
                                        event-body)]
                (is (= "ok" response))
                (u/poll {:thunk #(some (fn [m] (= "I wasn't able to generate a response. Please try again." (:text m)))
                                       @post-calls)
                         :done? true?
                         :timeout-ms 5000})
                (testing "fallback message is sent"
                  (is (some #(= "I wasn't able to generate a response. Please try again." (:text %))
                            @post-calls)))
                (testing "stop-stream is never called"
                  (is (= 0 (count @stop-stream-calls))))))))))))

;; Not ^:parallel: `with-prometheus-system!` redefs a process-global var.
(deftest ^:synchronized dm-response-undeliverable-metric-test
  (testing "a DM whose stream and plain-text fallback both fail is counted as undeliverable"
    (tu/with-slackbot-setup
      (mt/with-prometheus-system! [_ system]
        (let [event-body tu/base-dm-event]
          (tu/with-slackbot-mocks
            {:ai-text "Here is your answer"}
            (fn [_]
              ;; `post-thread-reply` delegates to `post-message`, so failing that fails the
              ;; fallback too -- the user ends up with nothing at all.
              (mt/with-dynamic-fn-redefs
                [slackbot.client/stop-stream  (constantly {:ok false :error "invalid_blocks"})
                 slackbot.client/post-message (constantly {:ok false :error "channel_not_found"})]
                (let [response (mt/client :post 200 "metabot/slack/events"
                                          (tu/slack-request-options event-body)
                                          event-body)]
                  (is (= "ok" response))
                  (u/poll {:thunk      #(mt/metric-value system :metabase-slackbot/responses-undeliverable)
                           :done?      pos?
                           :timeout-ms 5000})
                  (is (= 1.0 (mt/metric-value system :metabase-slackbot/responses-undeliverable))))))))))))

(deftest ^:synchronized ai-request-error-stops-stream-test
  (testing "When the agent loop throws after the stream has started, the stream is stopped"
    (tu/with-slackbot-setup
      (let [event-body tu/base-dm-event]
        (tu/with-slackbot-mocks
          {:ai-text "unused"}
          (fn [{:keys [stop-stream-calls stream-calls append-text-calls]}]
            (mt/with-dynamic-fn-redefs
              [agent/run-agent-loop
               (fn [_opts]
                 (reify clojure.lang.IReduceInit
                   (reduce [_ rf init]
                     ;; Emit some text first (to force stream start), then throw
                     (let [big-text (apply str (repeat (inc @#'slackbot.streaming/min-text-batch-size) "x"))]
                       (rf init {:type :text :text big-text}))
                     (throw (ex-info "Agent loop error" {})))))]
              (let [response (mt/client :post 200 "metabot/slack/events"
                                        (tu/slack-request-options event-body)
                                        event-body)]
                (is (= "ok" response))
                (u/poll {:thunk #(>= (count @stop-stream-calls) 1)
                         :done? true?
                         :timeout-ms 5000})
                (testing "stream was started before the error"
                  (is (= 1 (count @stream-calls))))
                (testing "error message was appended to the stream"
                  (is (some #(str/includes? % "Something went wrong")
                            @append-text-calls)))
                (testing "stream was stopped during cleanup"
                  (is (= 1 (count @stop-stream-calls))))))))))))

(deftest ^:synchronized streaming-request-args-test
  (testing "POST /events passes correct arguments to agent/run-agent-loop"
    (tu/with-slackbot-setup
      (doseq [[desc event-body poll-key]
              [["DM message" (assoc-in tu/base-dm-event [:event :channel] "D-MY-DM-CHANNEL") :stop-stream-calls]
               ["app_mention in channel" (assoc-in tu/base-mention-event [:event :channel] "C-PUBLIC-CHANNEL") :post-calls]]]
        (testing desc
          (tu/with-slackbot-mocks
            {:ai-text "response"}
            (fn [{:keys [ai-request-calls] :as state}]
              (mt/client :post 200 "metabot/slack/events"
                         (tu/slack-request-options event-body)
                         event-body)
              (u/poll {:thunk      #(count @(get state poll-key))
                       :done?      pos?
                       :timeout-ms 5000})
              (is (= 1 (count @ai-request-calls)))
              (let [opts (first @ai-request-calls)]
                (is (=? {:profile-id :slackbot
                         :messages sequential?
                         :context {:slack_channel_id (get-in event-body [:event :channel])}}
                        opts))
                ;; Last message should be the user's request
                (let [last-msg (last (:messages opts))]
                  (if (= "im" (get-in event-body [:event :channel_type]))
                    (is (= (get-in event-body [:event :text])
                           (:content last-msg)))
                    (let [content (:content last-msg)]
                      (is (str/includes? content "Hello!") "user message is included in prompt")
                      (is (str/includes? content "Do not narrate the steps you took")
                          "channel response-style suffix is appended"))))))))))))

(deftest ^:synchronized slack-msg-id-stored-test
  (testing "User and bot messages are stored with their Slack ts as slack_msg_id"
    (tu/with-slackbot-setup
      (let [event-ts  "1709567890.000001"
            long-text (apply str (repeat 60 "x"))]
        (tu/with-slackbot-mocks
          {:ai-text long-text}
          (fn [{:keys [stop-stream-calls]}]
            (mt/with-model-cleanup [:model/MetabotMessage
                                    [:model/MetabotConversation :created_at]]
              (let [event (assoc-in tu/base-dm-event [:event :ts] event-ts)]
                (mt/client :post 200 "metabot/slack/events"
                           (tu/slack-request-options event) event)
                (u/poll {:thunk #(>= (count @stop-stream-calls) 1)
                         :done? true?
                         :timeout-ms 5000})
                (let [user-msg (t2/select-one :model/MetabotMessage :slack_msg_id event-ts :channel_id "C123")
                      bot-msg  (t2/select-one :model/MetabotMessage :slack_msg_id "stream123" :channel_id "C123")]
                  (testing "user message has event ts and channel_id"
                    (is (some? user-msg))
                    (is (= event-ts (:slack_msg_id user-msg)))
                    (is (= "C123" (:channel_id user-msg))))
                  (testing "bot message has stream ts, channel_id, and requester user_id"
                    (is (some? bot-msg))
                    (is (= "stream123" (:slack_msg_id bot-msg)))
                    (is (= "C123" (:channel_id bot-msg)))
                    (is (= (mt/user->id :rasta) (:user_id bot-msg)))))))))))))

(deftest ^:synchronized user-message-with-visualizations-test
  (testing "POST /events with visualizations uploads images and finalizes them in stop-stream blocks"
    (tu/with-slackbot-setup
      (let [mock-ai-text "Here are your charts"
            mock-data-parts [{:type "static_viz" :value {:entity_id 101}}
                             {:type "static_viz" :value {:entity_id 202}}
                             {:type "other_type" :value {:foo "bar"}}]
            event-body (update tu/base-dm-event :event merge
                               {:text      "Show me charts"
                                :channel   "C456"
                                :ts        "1234567890.000002"
                                :event_ts  "1234567890.000002"
                                :thread_ts "1234567890.000000"})]
        (tu/with-slackbot-mocks
          {:ai-text mock-ai-text
           :data-parts mock-data-parts}
          (fn [{:keys [stream-calls append-text-calls stop-stream-calls image-calls
                       generate-card-output-calls fake-png-bytes]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options event-body)
                                      event-body)]
              (is (= "ok" response))
              (u/poll {:thunk #(and (>= (count @stop-stream-calls) 1)
                                    (>= (count @image-calls) 2))
                       :done? true?
                       :timeout-ms 5000})
              (testing "streaming message flow works"
                (is (= 1 (count @stream-calls)))
                (is (= "C456" (:channel (first @stream-calls))))
                (is (some #(= mock-ai-text %) @append-text-calls))
                (is (= 1 (count @stop-stream-calls))))
              (testing "output generation called for each static_viz"
                (is (= 2 (count @generate-card-output-calls)))
                (is (= #{101 202} (set (map :card-id @generate-card-output-calls)))))
              (testing "rendered PNGs are uploaded to Slack"
                (is (= 2 (count @image-calls)))
                (is (= #{"card_101.png" "card_202.png"}
                       (set (map :filename @image-calls))))
                (is (every? #(= (vec fake-png-bytes) (vec (:image-bytes %)))
                            @image-calls)))
              (testing "stop-stream includes both image blocks and feedback controls"
                (let [blocks (:blocks (first @stop-stream-calls))]
                  (is (= ["section" "image" "section" "image" "context_actions"]
                         (mapv :type blocks)))
                  (is (= "feedback_buttons" (get-in blocks [4 :elements 0 :type]))))))))))))

(deftest ^:synchronized user-not-linked-sends-auth-message-test
  (testing "POST /events with unlinked user sends auth message (DM, no user mention prefix)"
    (tu/with-slackbot-setup
      (let [event-body (assoc-in tu/base-dm-event [:event :user] "U-UNKNOWN-USER")]
        (tu/with-slackbot-mocks
          {:ai-text "Should not be called"
           :user-id ::tu/no-user}
          (fn [{:keys [post-calls]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options event-body)
                                      event-body)]
              (is (= "ok" response))
              (u/poll {:thunk #(= 1 (count @post-calls))
                       :done? true?
                       :timeout-ms 5000})
              (testing "auth message posted as regular message, threaded using message ts"
                (is (=? [{:channel "C123"
                          :thread_ts "1234567890.000001"
                          :text #"(?i).*connect.*slack.*metabase.*"}]
                        @post-calls))))))))))

(deftest ^:synchronized app-mention-unlinked-user-test
  (testing "POST /events with app_mention from unlinked user sends ephemeral auth message"
    (tu/with-slackbot-setup
      (doseq [[desc thread-ts expected-thread-ts]
              [["top-level @mention (no thread)" nil nil]
               ["@mention in thread"             "1234567890.000001" "1234567890.000001"]]]
        (testing desc
          (let [event-body (cond-> (update tu/base-mention-event :event merge
                                           {:user     "U-UNKNOWN"
                                            :ts       "1234567890.000002"
                                            :event_ts "1234567890.000002"})
                             thread-ts (assoc-in [:event :thread_ts] thread-ts))]
            (tu/with-slackbot-mocks
              {:ai-text "Should not be called"
               :user-id ::tu/no-user}
              (fn [{:keys [post-calls ephemeral-calls]}]
                (is (= "ok" (mt/client :post 200 "metabot/slack/events"
                                       (tu/slack-request-options event-body) event-body)))
                (u/poll {:thunk #(= 1 (count @ephemeral-calls))
                         :done? true?
                         :timeout-ms 5000})
                (is (= 0 (count @post-calls)))
                (is (=? (cond-> {:channel "C123"
                                 :user    "U-UNKNOWN"
                                 :text    #"(?i).*connect.*slack.*metabase.*"}
                          expected-thread-ts (assoc :thread_ts expected-thread-ts))
                        (first @ephemeral-calls)))))))))))

(deftest slack-id->user-id-test
  (testing "slack-id->user-id only returns active users with sso_source 'slack'"
    (let [slack-id "U12345SLACK"]
      (tu/with-slackbot-setup
        (mt/with-temporary-setting-values [server.settings/slack-connect-signing-secret-version 0]
          (mt/with-temp [:model/User {active-slack-user-id :id}   {:email      "active-slack@example.com"
                                                                   :is_active  true
                                                                   :sso_source "slack"}
                         :model/User {inactive-slack-user-id :id} {:email      "inactive-slack@example.com"
                                                                   :is_active  false
                                                                   :sso_source "slack"}
                         :model/User {active-google-user-id :id}  {:email      "active-google@example.com"
                                                                   :is_active  true
                                                                   :sso_source "google"}]
            (testing "returns user ID for active user with sso_source 'slack'"
              (mt/with-temp [:model/AuthIdentity _ {:user_id     active-slack-user-id
                                                    :provider    "slack-connect"
                                                    :provider_id slack-id
                                                    :metadata    {:signing_secret_version 0}}]
                (is (= active-slack-user-id
                       (#'slackbot/slack-id->user-id slack-id)))))
            (testing "returns user ID for active user with sso_source 'google'"
              (mt/with-temp [:model/AuthIdentity _ {:user_id     active-google-user-id
                                                    :provider    "slack-connect"
                                                    :provider_id slack-id
                                                    :metadata    {:signing_secret_version 0}}]
                (is (= active-google-user-id
                       (#'slackbot/slack-id->user-id slack-id)))))
            (testing "returns nil for inactive user with sso_source 'slack'"
              (mt/with-temp [:model/AuthIdentity _ {:user_id     inactive-slack-user-id
                                                    :provider    "slack-connect"
                                                    :provider_id slack-id
                                                    :metadata    {:signing_secret_version 0}}]
                (is (nil? (#'slackbot/slack-id->user-id slack-id)))))
            (testing "returns nil for active user with different provider"
              (mt/with-temp [:model/AuthIdentity _ {:user_id     active-google-user-id
                                                    :provider    "google"
                                                    :provider_id slack-id}]
                (is (nil? (#'slackbot/slack-id->user-id slack-id)))))
            (testing "returns nil when no AuthIdentity exists"
              (is (nil? (#'slackbot/slack-id->user-id slack-id))))))))))

(deftest disconnect-slack-account-sends-auth-link-test
  (tu/with-slackbot-setup
    (mt/with-temporary-setting-values [server.settings/slack-connect-signing-secret-version 0]
      (mt/with-temp [:model/User {user-id :id} {}
                     :model/AuthIdentity _ {:user_id user-id
                                            :provider "slack-connect"
                                            :provider_id "U-DISCONNECT"
                                            :metadata {:signing_secret_version 0}}]
        (is (= user-id (#'slackbot/slack-id->user-id "U-DISCONNECT")))
        (mt/user-http-request user-id :delete 204 (str "user/" user-id "/slack"))
        (let [post-calls (atom [])]
          (mt/with-dynamic-fn-redefs [slackbot.client/post-message (fn [_ payload] (swap! post-calls conj payload))]
            (is (nil? (#'slackbot/require-authenticated-slack-user!
                       {} (assoc (:event tu/base-dm-event) :user "U-DISCONNECT"))))
            (is (=? [{:text #"Connect your Slack account to Metabase.*"
                      :blocks [{:type "section"} {:type "actions"}]}]
                    @post-calls))))))))

(deftest whitelabeled-auth-link-names-application-test
  (mt/with-premium-features #{:whitelabel}
    (mt/with-temporary-setting-values [application-name "Betamase"]
      (let [post-calls (atom [])]
        (mt/with-dynamic-fn-redefs [slackbot.client/post-message (fn [_ payload] (swap! post-calls conj payload))]
          (#'slackbot/send-auth-link {} (:event tu/base-dm-event))
          (is (=? [{:text (str "Connect your Slack account to Betamase. Once linked, I can use your permissions to "
                               "query data on your behalf.")}]
                  @post-calls)))))))

(deftest slack-id->user-id-signing-secret-version-test
  (testing "slack-id->user-id respects signing secret version"
    (let [slack-id "U12345VERSION"]
      (tu/with-slackbot-setup
        (mt/with-temp [:model/User {user-id :id} {:email     "version-test@example.com"
                                                  :is_active true}]
          (testing "identity with current version is accepted"
            (mt/with-temporary-setting-values [server.settings/slack-connect-signing-secret-version 1]
              (mt/with-temp [:model/AuthIdentity _ {:user_id     user-id
                                                    :provider    "slack-connect"
                                                    :provider_id slack-id
                                                    :metadata    {:signing_secret_version 1}}]
                (is (= user-id (#'slackbot/slack-id->user-id slack-id))))))
          (testing "identity with old version is rejected after rotation"
            (mt/with-temporary-setting-values [server.settings/slack-connect-signing-secret-version 2]
              (mt/with-temp [:model/AuthIdentity _ {:user_id     user-id
                                                    :provider    "slack-connect"
                                                    :provider_id slack-id
                                                    :metadata    {:signing_secret_version 1}}]
                (is (nil? (#'slackbot/slack-id->user-id slack-id))))))
          (testing "legacy identity with no version is accepted before any rotation"
            (mt/with-temporary-setting-values [server.settings/slack-connect-signing-secret-version 0]
              (mt/with-temp [:model/AuthIdentity _ {:user_id     user-id
                                                    :provider    "slack-connect"
                                                    :provider_id slack-id}]
                (is (= user-id (#'slackbot/slack-id->user-id slack-id))))))
          (testing "legacy identity with no version is rejected after rotation"
            (mt/with-temporary-setting-values [server.settings/slack-connect-signing-secret-version 1]
              (mt/with-temp [:model/AuthIdentity _ {:user_id     user-id
                                                    :provider    "slack-connect"
                                                    :provider_id slack-id}]
                (is (nil? (#'slackbot/slack-id->user-id slack-id)))))))))))

(deftest slack-id->user-id-slack-connect-disabled-test
  (testing "slack-id->user-id returns nil while Slack Connect is disabled"
    (tu/with-slackbot-setup
      (mt/with-temporary-setting-values [server.settings/slack-connect-signing-secret-version 0]
        (mt/with-temp [:model/User {user-id :id} {}
                       :model/AuthIdentity _ {:user_id     user-id
                                              :provider    "slack-connect"
                                              :provider_id "U-DISABLED"}]
          (is (= user-id (#'slackbot/slack-id->user-id "U-DISABLED")))
          (mt/with-temporary-setting-values [sso-settings/slack-connect-enabled false]
            (is (nil? (#'slackbot/slack-id->user-id "U-DISABLED")))))))))

(deftest ^:synchronized channel-message-without-mention-no-auth-test
  (testing "POST /events with channel message (no @mention) from unlinked user should NOT send auth message"
    (tu/with-slackbot-setup
      (let [event-body (update tu/base-dm-event :event merge
                               {:text         "Hello everyone!"
                                :user         "U-UNKNOWN-USER"
                                :channel_type "channel"})]
        (tu/with-slackbot-mocks
          {:ai-text "Should not be called"
           :user-id ::tu/no-user}
          (fn [{:keys [post-calls ephemeral-calls stream-calls ai-request-calls]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options event-body)
                                      event-body)]
              (is (= "ok" response))
              (Thread/sleep 500)
              (testing "no streaming session should start"
                (is (= 0 (count @stream-calls))))
              (testing "no AI requests should be made"
                (is (= 0 (count @ai-request-calls))))
              (testing "no regular messages posted"
                (is (= 0 (count @post-calls))))
              (testing "no ephemeral auth messages sent"
                (is (= 0 (count @ephemeral-calls)))))))))))

(deftest ^:synchronized channel-message-without-mention-linked-user-test
  (testing "POST /events with channel message from linked user should be silently ignored"
    (tu/with-slackbot-setup
      (let [event-body (update tu/base-dm-event :event merge
                               {:text         "Hello team!"
                                :channel_type "channel"})]
        (tu/with-slackbot-mocks
          {:ai-text "Should not be called"}
          (fn [{:keys [post-calls ephemeral-calls stream-calls ai-request-calls]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options event-body)
                                      event-body)]
              (is (= "ok" response))
              (Thread/sleep 500)
              (testing "no streaming session should start"
                (is (= 0 (count @stream-calls))))
              (testing "no AI requests should be made"
                (is (= 0 (count @ai-request-calls))))
              (testing "no messages posted"
                (is (= 0 (count @post-calls))))
              (testing "no ephemeral messages"
                (is (= 0 (count @ephemeral-calls)))))))))))

(deftest ^:synchronized channel-file-share-without-mention-ignored-test
  (testing "POST /events with file_share in channel without @mention is ignored"
    (tu/with-slackbot-setup
      (let [event-body (update tu/base-dm-event :event merge
                               {:subtype      "file_share"
                                :text         "Here's my data"
                                :channel_type "channel"
                                :files        [tu/slack-csv-file]})]
        (tu/with-slackbot-mocks
          {:ai-text "Should not be called"}
          (fn [{:keys [post-calls ephemeral-calls stream-calls ai-request-calls]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options event-body)
                                      event-body)]
              (is (= "ok" response))
              (Thread/sleep 200)
              (testing "no streaming session should start"
                (is (= 0 (count @stream-calls))))
              (testing "no AI requests should be made"
                (is (= 0 (count @ai-request-calls))))
              (testing "no messages posted"
                (is (= 0 (count @post-calls))))
              (testing "no ephemeral messages"
                (is (= 0 (count @ephemeral-calls)))))))))))

(deftest authorize-delete-request-test
  (testing "authorize-delete-request"
    (testing "returns :ignored when channel-id is nil"
      (is (= :ignored (:status (#'slackbot/authorize-delete-request "U123" nil "ts123")))))
    (testing "returns :ignored when message-ts is nil"
      (is (= :ignored (:status (#'slackbot/authorize-delete-request "U123" "C123" nil)))))
    (testing "returns :ignored for unknown Slack user"
      (mt/with-dynamic-fn-redefs [slackbot/slack-id->user-id (constantly nil)]
        (is (= {:status        :ignored
                :reason        :unlinked-user
                :slack-user-id "U-UNKNOWN"
                :channel-id    "C123"
                :message-ts    "ts123"}
               (#'slackbot/authorize-delete-request "U-UNKNOWN" "C123" "ts123")))))
    (testing "returns :ignored when response is not tracked in the DB"
      (mt/with-dynamic-fn-redefs [slackbot/slack-id->user-id               (constantly (mt/user->id :rasta))
                                  slackbot.persistence/response-owner-user-id (constantly nil)]
        (is (= :ignored (:status (#'slackbot/authorize-delete-request "U123" "C123" "ts123"))))))
    (testing "returns :ignored when the requester is not the response owner"
      (mt/with-dynamic-fn-redefs [slackbot/slack-id->user-id               (constantly (mt/user->id :rasta))
                                  slackbot.persistence/response-owner-user-id (constantly (mt/user->id :crowberto))]
        (is (= :ignored (:status (#'slackbot/authorize-delete-request "U123" "C123" "ts123"))))))
    (testing "returns :authorized when the requester owns the response"
      (let [user-id (mt/user->id :rasta)]
        (mt/with-dynamic-fn-redefs [slackbot/slack-id->user-id               (constantly user-id)
                                    slackbot.persistence/response-owner-user-id (constantly user-id)]
          (is (= {:status          :authorized
                  :channel-id      "C123"
                  :message-ts      "ts123"
                  :request-user-id user-id}
                 (#'slackbot/authorize-delete-request "U123" "C123" "ts123"))))))))

(deftest ^:synchronized handle-delete-reaction-test
  (testing "reaction_added with a delete emoji replaces the bot response with a removed notice"
    (tu/with-slackbot-setup
      (let [owner-id   (mt/user->id :rasta)
            channel-id "C123"
            message-ts "1709567890.333333"
            event-body {:type  "event_callback"
                        :event {:type     "reaction_added"
                                :event_ts "1709567890.333334"
                                :user     "U123"
                                :reaction "wastebasket"
                                :item     {:type    "message"
                                           :channel channel-id
                                           :ts      message-ts}}}]
        (tu/with-slackbot-mocks
          {:ai-text "not-called"
           :user-id owner-id}
          (fn [{:keys [update-calls]}]
            (mt/with-dynamic-fn-redefs
              [slackbot.persistence/response-owner-user-id (constantly owner-id)
               slackbot.persistence/soft-delete-response!  (constantly true)]
              (let [response (mt/client :post 200 "metabot/slack/events"
                                        (tu/slack-request-options event-body)
                                        event-body)]
                (is (= "ok" response))
                (u/poll {:thunk      #(>= (count @update-calls) 1)
                         :done?      true?
                         :timeout-ms 5000})
                (testing "Slack message is updated with a removed notice"
                  (is (= 1 (count @update-calls)))
                  (is (= channel-id (:channel (first @update-calls))))
                  (is (= message-ts (:ts (first @update-calls))))
                  (is (str/includes? (:text (first @update-calls)) "removed")))))))))))

(deftest ^:synchronized handle-delete-reaction-test-2
  (testing "reaction_added with a non-delete emoji is ignored"
    (tu/with-slackbot-setup
      (let [event-body {:type  "event_callback"
                        :event {:type     "reaction_added"
                                :event_ts "1709567890.000002"
                                :user     "U123"
                                :reaction "thumbsup"
                                :item     {:type    "message"
                                           :channel "C123"
                                           :ts      "1709567890.000001"}}}]
        (tu/with-slackbot-mocks
          {:ai-text "not-called"}
          (fn [{:keys [update-calls]}]
            (mt/client :post 200 "metabot/slack/events"
                       (tu/slack-request-options event-body)
                       event-body)
            (Thread/sleep 200)
            (is (= 0 (count @update-calls)) "non-delete emoji should produce no update")))))))

(deftest ^:synchronized handle-delete-reaction-test-3
  (testing "reaction_added with delete emoji from non-owner is ignored"
    (tu/with-slackbot-setup
      (let [event-body {:type  "event_callback"
                        :event {:type     "reaction_added"
                                :event_ts "1709567890.444445"
                                :user     "U-NOT-OWNER"
                                :reaction "x"
                                :item     {:type    "message"
                                           :channel "C123"
                                           :ts      "1709567890.444444"}}}]
        (tu/with-slackbot-mocks
          {:ai-text "not-called"}
          (fn [{:keys [update-calls]}]
            (mt/with-dynamic-fn-redefs
              [slackbot.persistence/response-owner-user-id (constantly (mt/user->id :crowberto))]
              (mt/client :post 200 "metabot/slack/events"
                         (tu/slack-request-options event-body)
                         event-body)
              (Thread/sleep 200)
              (is (= 0 (count @update-calls)) "delete from non-owner should produce no update"))))))))

(deftest put-slack-settings-test
  (let [creds {:slack-connect-client-id "id"
               :slack-connect-client-secret "secret"
               :metabot-slack-signing-secret "signing"}
        clear {:slack-connect-client-id      nil
               :slack-connect-client-secret  nil
               :metabot-slack-signing-secret nil}]
    (testing "set all credentials"
      (mt/with-temporary-setting-values [sso-settings/slack-connect-enabled false]
        (mt/with-temporary-raw-setting-values [slack-connect-client-id nil
                                               slack-connect-client-secret nil
                                               metabot-slack-signing-secret nil]
          (is (= {:ok true} (mt/user-http-request :crowberto :put 200 "metabot/slack/settings" creds))))))
    (testing "clear all credentials"
      (mt/with-temporary-setting-values [sso-settings/slack-connect-enabled true]
        (mt/with-temporary-raw-setting-values [slack-connect-client-id "x"
                                               slack-connect-client-secret "x"
                                               metabot-slack-signing-secret "x"]
          (is (= {:ok true} (mt/user-http-request :crowberto :put 200 "metabot/slack/settings" clear))))))
    (testing "partial credentials returns 400"
      (doseq [partial [(assoc creds :slack-connect-client-id nil)
                       (assoc creds :slack-connect-client-secret nil)
                       (assoc creds :metabot-slack-signing-secret nil)]]
        (is (= "Must provide client id, client secret and signing secret together."
               (mt/user-http-request :crowberto :put 400 "metabot/slack/settings" partial)))))
    (testing "non-admin returns 403"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 "metabot/slack/settings" creds))))))

(deftest put-slack-settings-signing-secret-version-test
  (testing "resaving the same signing secret does not increment the version"
    (mt/with-temporary-setting-values [sso-settings/slack-connect-enabled true
                                       server.settings/slack-connect-signing-secret-version 7]
      (mt/with-temporary-raw-setting-values [slack-connect-client-id "old-id"
                                             slack-connect-client-secret "old-secret"
                                             metabot-slack-signing-secret "same-signing-secret"]
        (is (= {:ok true}
               (mt/user-http-request :crowberto :put 200 "metabot/slack/settings"
                                     {:slack-connect-client-id "new-id"
                                      :slack-connect-client-secret "new-secret"
                                      :metabot-slack-signing-secret "same-signing-secret"})))
        (is (= 7
               (server.settings/slack-connect-signing-secret-version))))))
  (testing "resaving the obfuscated secrets keeps the stored secrets and the version"
    (mt/with-temporary-setting-values [sso-settings/slack-connect-enabled true
                                       server.settings/slack-connect-signing-secret-version 7]
      (mt/with-temporary-raw-setting-values [slack-connect-client-id "old-id"
                                             slack-connect-client-secret "old-secret"
                                             metabot-slack-signing-secret "old-signing-secret"]
        (is (= {:ok true}
               (mt/user-http-request :crowberto :put 200 "metabot/slack/settings"
                                     {:slack-connect-client-id "old-id"
                                      :slack-connect-client-secret "**********et"
                                      :metabot-slack-signing-secret "**********et"})))
        (is (= "old-secret" (sso-settings/unobfuscated-slack-connect-client-secret)))
        (is (= "old-signing-secret" (server.settings/unobfuscated-metabot-slack-signing-secret)))
        (is (= 7
               (server.settings/slack-connect-signing-secret-version))))))
  (testing "changing the signing secret increments the version"
    (mt/with-temporary-setting-values [sso-settings/slack-connect-enabled true
                                       server.settings/slack-connect-signing-secret-version 7]
      (mt/with-temporary-raw-setting-values [slack-connect-client-id "old-id"
                                             slack-connect-client-secret "old-secret"
                                             metabot-slack-signing-secret "old-signing-secret"]
        (is (= {:ok true}
               (mt/user-http-request :crowberto :put 200 "metabot/slack/settings"
                                     {:slack-connect-client-id "new-id"
                                      :slack-connect-client-secret "new-secret"
                                      :metabot-slack-signing-secret "new-signing-secret"})))
        (is (= 8
               (server.settings/slack-connect-signing-secret-version)))))))

(deftest feedback-modal-view-test
  (testing "positive feedback modal has no issue type dropdown"
    (let [view (#'slackbot/feedback-modal-view true {:conversation_id "c1"})]
      (is (= "metabot_feedback_modal" (:callback_id view)))
      (is (= 1 (count (:blocks view))))
      (is (= "freeform_feedback" (:block_id (first (:blocks view)))))))
  (testing "negative feedback modal has issue type dropdown and freeform input"
    (let [view (#'slackbot/feedback-modal-view false {:conversation_id "c1"})]
      (is (= 2 (count (:blocks view))))
      (is (= "issue_type" (:block_id (first (:blocks view)))))
      (is (= "freeform_feedback" (:block_id (second (:blocks view))))))))

(deftest handle-feedback-action-authenticated-test
  (testing "feedback action opens modal with correct private_metadata"
    (let [conversation-id "conv-123"
          open-view-calls (atom [])]
      (mt/with-dynamic-fn-redefs [slackbot/slack-id->user-id (constantly (mt/user->id :rasta))
                                  slackbot.client/open-view  (fn [_ params]
                                                               (swap! open-view-calls conj params)
                                                               {:ok true})]
        (let [action {:action_id "metabot_feedback"
                      :value     (json/encode {:conversation_id conversation-id :positive true})}]
          (#'slackbot/handle-feedback-action
           {:action        action
            :trigger-id    "trigger-abc"
            :slack-user-id "U123"
            :channel-id    "C123"
            :message-ts    "123.456"})
          (testing "modal was opened"
            (is (= 1 (count @open-view-calls)))
            (is (= "trigger-abc" (:trigger_id (first @open-view-calls))))
            (is (= "metabot_feedback_modal" (get-in (first @open-view-calls) [:view :callback_id]))))
          (testing "private_metadata includes channel_id and message_ts"
            (let [pm (json/decode (get-in (first @open-view-calls) [:view :private_metadata]) true)]
              (is (= conversation-id (:conversation_id pm)))
              (is (true? (:positive pm)))
              (is (= "C123" (:channel_id pm)))
              (is (= "123.456" (:message_ts pm))))))))))

(deftest handle-feedback-action-negative-test
  (testing "negative feedback action opens modal with issue type dropdown"
    (let [open-view-calls (atom [])]
      (mt/with-dynamic-fn-redefs [slackbot/slack-id->user-id (constantly (mt/user->id :rasta))
                                  slackbot.client/open-view  (fn [_ params]
                                                               (swap! open-view-calls conj params)
                                                               {:ok true})]
        (let [action {:action_id "metabot_feedback"
                      :value     (json/encode {:conversation_id "conv-123" :positive false})}]
          (#'slackbot/handle-feedback-action
           {:action        action
            :trigger-id    "trigger-abc"
            :slack-user-id "U123"
            :channel-id    "C123"
            :message-ts    "123.456"})
          (let [view (:view (first @open-view-calls))]
            (is (= 2 (count (:blocks view))) "negative modal should have issue_type and freeform blocks")
            (is (= "issue_type" (:block_id (first (:blocks view)))))))))))

(deftest handle-feedback-action-unauthenticated-test
  (testing "feedback action is silently skipped for unauthenticated user"
    (let [open-view-calls (atom [])]
      (mt/with-dynamic-fn-redefs [slackbot/slack-id->user-id (constantly nil)
                                  slackbot.client/open-view  (fn [_ params]
                                                               (swap! open-view-calls conj params)
                                                               {:ok true})]
        (let [action {:action_id "metabot_feedback"
                      :value     (json/encode {:conversation_id "conv-456" :positive false})}
              result (#'slackbot/handle-feedback-action
                      {:action        action
                       :trigger-id    "trigger-abc"
                       :slack-user-id "U-UNKNOWN"
                       :channel-id    "C123"
                       :message-ts    "123.456"})]
          (is (nil? result) "should return nil when user is not found")
          (testing "nothing was called"
            (is (= 0 (count @open-view-calls)))))))))

(defn- setup-slackbot-feedback!
  "Insert a `metabot_conversation` with `user-id` as originator and one
  assistant message with a fresh `external_id`. Returns `{:conv-id
  :external-id :message-id}`. Caller must `tear-down-slackbot-feedback!`."
  [user-id]
  (let [conv-id     (str (random-uuid))
        external-id (str (random-uuid))]
    (t2/insert! :model/MetabotConversation {:id conv-id :user_id user-id})
    (let [msg-id (first (t2/insert-returning-pks!
                         :model/MetabotMessage
                         {:conversation_id conv-id
                          :role            "assistant"
                          :profile_id      "slackbot"
                          :external_id     external-id
                          :total_tokens    5
                          :data            [{:type "text" :text "hi"}]
                          :data_version    2}))]
      {:conv-id conv-id :external-id external-id :message-id msg-id})))

(defn- tear-down-slackbot-feedback!
  [conv-id]
  (t2/delete! :model/MetabotMessage :conversation_id conv-id)
  (t2/delete! :model/MetabotConversation :id conv-id))

(defn- modal-submission-payload
  "Build a Slack view_submission payload for the feedback modal. Includes
  `:message_external_id` only when `external-id` is non-nil; that mirrors the
  legacy-button code path in production."
  [{:keys [conv-id external-id user-id positive issue-type freeform
           channel-id message-ts]
    :or   {channel-id "C123" message-ts "123.456"}}]
  {:type "view_submission"
   :view {:callback_id      "metabot_feedback_modal"
          :private_metadata (json/encode (cond-> {:conversation_id conv-id
                                                  :positive        positive
                                                  :user_id         user-id
                                                  :channel_id      channel-id
                                                  :message_ts      message-ts}
                                           external-id (assoc :message_external_id external-id)))
          :state            {:values (cond-> {:freeform_feedback {:freeform_input {:value freeform}}}
                                       issue-type
                                       (assoc :issue_type
                                              {:issue_type_select {:selected_option {:value issue-type}}}))}}})

(deftest handle-feedback-modal-submission-test
  (let [rasta-id (mt/user->id :rasta)]
    (testing "negative feedback with issue_type and freeform writes a row"
      (let [{:keys [conv-id message-id external-id]} (setup-slackbot-feedback! rasta-id)]
        (try
          (let [payload (modal-submission-payload {:conv-id     conv-id
                                                   :external-id external-id
                                                   :user-id     rasta-id
                                                   :positive    false
                                                   :issue-type  "not-factual"
                                                   :freeform    "The answer was wrong"})
                result  (#'slackbot/handle-feedback-modal-submission payload)]
            @result
            (testing "local metabot_feedback row is written under the submitter's user_id"
              (let [row (t2/select-one :model/MetabotFeedback :message_id message-id :user_id rasta-id)]
                (is (some? row))
                (is (false? (:positive row)))
                (is (= "not-factual" (:issue_type row)))
                (is (= "The answer was wrong" (:freeform_feedback row))))))
          (finally (tear-down-slackbot-feedback! conv-id)))))
    (testing "positive feedback with only freeform text submits"
      (let [{:keys [conv-id external-id message-id]} (setup-slackbot-feedback! rasta-id)]
        (try
          (let [payload (modal-submission-payload {:conv-id     conv-id
                                                   :external-id external-id
                                                   :user-id     rasta-id
                                                   :positive    true
                                                   :freeform    "Great response!"})
                result  (#'slackbot/handle-feedback-modal-submission payload)]
            @result
            (is (some? (t2/select-one :model/MetabotFeedback :message_id message-id :user_id rasta-id))))
          (finally (tear-down-slackbot-feedback! conv-id)))))
    (testing "positive feedback with nil freeform is stored as nil locally"
      (let [{:keys [conv-id external-id message-id]} (setup-slackbot-feedback! rasta-id)]
        (try
          (let [payload (modal-submission-payload {:conv-id     conv-id
                                                   :external-id external-id
                                                   :user-id     rasta-id
                                                   :positive    true
                                                   :freeform    nil})
                result  (#'slackbot/handle-feedback-modal-submission payload)]
            @result
            (let [row (t2/select-one :model/MetabotFeedback :message_id message-id :user_id rasta-id)]
              (is (some? row))
              (is (nil? (:freeform_feedback row)))))
          (finally (tear-down-slackbot-feedback! conv-id)))))
    (testing "negative feedback with only issue type submits"
      (let [{:keys [conv-id external-id message-id]} (setup-slackbot-feedback! rasta-id)]
        (try
          (let [payload (modal-submission-payload {:conv-id     conv-id
                                                   :external-id external-id
                                                   :user-id     rasta-id
                                                   :positive    false
                                                   :issue-type  "ui-bug"
                                                   :freeform    nil})
                result  (#'slackbot/handle-feedback-modal-submission payload)]
            @result
            (is (some? (t2/select-one :model/MetabotFeedback :message_id message-id :user_id rasta-id))))
          (finally (tear-down-slackbot-feedback! conv-id)))))))

(deftest handle-feedback-modal-submission-multi-user-test
  (testing "two users in the same conversation can submit independent feedback on the same assistant message"
    (let [rasta-id (mt/user->id :rasta)
          lucky-id (mt/user->id :lucky)
          {:keys [conv-id external-id message-id]} (setup-slackbot-feedback! rasta-id)]
      (try
        ;; lucky becomes a participant by authoring a user-turn message in the thread
        (t2/insert! :model/MetabotMessage
                    {:conversation_id conv-id
                     :role            "user"
                     :profile_id      "slackbot"
                     :user_id         lucky-id
                     :total_tokens    0
                     :data            [{:type "text" :text "+1"}]
                     :data_version    2})
        (let [rasta-result (#'slackbot/handle-feedback-modal-submission
                            (modal-submission-payload {:conv-id     conv-id
                                                       :external-id external-id
                                                       :user-id     rasta-id
                                                       :positive    true
                                                       :freeform    "nice"}))
              lucky-result (#'slackbot/handle-feedback-modal-submission
                            (modal-submission-payload {:conv-id     conv-id
                                                       :external-id external-id
                                                       :user-id     lucky-id
                                                       :positive    false
                                                       :issue-type  "ui-bug"
                                                       :freeform    "not for me"}))]
          @rasta-result
          @lucky-result)
        (let [rows    (t2/select :model/MetabotFeedback :message_id message-id
                                 {:order-by [[:user_id :asc]]})
              by-user (into {} (map (juxt :user_id identity)) rows)]
          (is (= 2 (count rows)) "both submissions produce distinct rows")
          (is (true?  (:positive (get by-user rasta-id))))
          (is (= "nice" (:freeform_feedback (get by-user rasta-id))))
          (is (false? (:positive (get by-user lucky-id))))
          (is (= "ui-bug" (:issue_type (get by-user lucky-id))))
          (is (= "not for me" (:freeform_feedback (get by-user lucky-id)))))
        (finally (tear-down-slackbot-feedback! conv-id))))))

(deftest handle-feedback-modal-submission-unresolvable-external-id-test
  (testing "modal submission drops cleanly (no local write) when external_id cannot be resolved"
    (let [rasta-id (mt/user->id :rasta)
          payload  (modal-submission-payload {:conv-id     (str (random-uuid))
                                              :external-id nil
                                              :user-id     rasta-id
                                              :positive    true
                                              :freeform    "orphaned"
                                              :channel-id  "C-missing"
                                              :message-ts  "0.000"})
          result   (#'slackbot/handle-feedback-modal-submission payload)]
      (is (nil? result) "handler returns nil and does not schedule async work")
      (is (zero? (t2/count :model/MetabotFeedback :user_id rasta-id
                           {:where [:in :message_id
                                    ^:allow-subquery {:select [:id] :from [(t2/table-name :model/MetabotMessage)]
                                                      :where [:= :external_id "nothing-to-match"]}]}))
          "no feedback row written for unresolvable submissions"))))

(deftest handle-feedback-modal-submission-lurker-test
  (testing "modal submission from a non-participant is rejected locally"
    (let [rasta-id (mt/user->id :rasta)
          lucky-id (mt/user->id :lucky)
          {:keys [conv-id external-id message-id]} (setup-slackbot-feedback! rasta-id)]
      (try
        ;; lucky has authored no messages, so can-read? on the conversation rejects
        (let [result (#'slackbot/handle-feedback-modal-submission
                      (modal-submission-payload {:conv-id     conv-id
                                                 :external-id external-id
                                                 :user-id     lucky-id
                                                 :positive    true
                                                 :freeform    "lurking"}))]
          @result)
        (is (nil? (t2/select-one :model/MetabotFeedback :message_id message-id :user_id lucky-id))
            "no feedback row is written for a lurker")
        (finally (tear-down-slackbot-feedback! conv-id))))))

(deftest handle-feedback-modal-submission-resolves-via-channel-and-ts-fallback-test
  (testing "buttons predating :message_external_id still resolve via (channel_id, message_ts)"
    (let [rasta-id    (mt/user->id :rasta)
          conv-id     (str (random-uuid))
          external-id (str (random-uuid))
          channel-id  "C-FALLBACK"
          message-ts  "1700000000.123456"]
      (try
        (t2/insert! :model/MetabotConversation {:id conv-id :user_id rasta-id})
        (let [message-id (first (t2/insert-returning-pks!
                                 :model/MetabotMessage
                                 {:conversation_id conv-id
                                  :role            "assistant"
                                  :profile_id      "slackbot"
                                  :external_id     external-id
                                  :channel_id      channel-id
                                  :slack_msg_id    message-ts
                                  :total_tokens    5
                                  :data            [{:type "text" :text "hi"}]
                                  :data_version    2}))
              ;; external-id intentionally omitted from the button payload — only channel + ts are present
              payload    (modal-submission-payload {:conv-id     conv-id
                                                    :external-id nil
                                                    :user-id     rasta-id
                                                    :positive    true
                                                    :freeform    "from a legacy button"
                                                    :channel-id  channel-id
                                                    :message-ts  message-ts})
              result     (#'slackbot/handle-feedback-modal-submission payload)]
          @result
          (let [row (t2/select-one :model/MetabotFeedback :message_id message-id :user_id rasta-id)]
            (is (some? row) "fallback resolved the message and persisted feedback")
            (is (true? (:positive row)))
            (is (= "from a legacy button" (:freeform_feedback row)))))
        (finally (tear-down-slackbot-feedback! conv-id))))))

;; -------------------------------- conversation-permalink ---------------------------------------

(deftest conversation-permalink-returns-nil-when-slack-not-configured-test
  (testing "conversation-permalink does not call Slack when slack-configured? is false"
    (let [client-calls (atom 0)]
      (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?     (constantly false)
                                  slackbot.client/get-permalink          (fn [& _]
                                                                           (swap! client-calls inc)
                                                                           {:ok true :permalink "should-not-be-returned"})]
        (is (nil? (slackbot/conversation-permalink "C123" "1.0")))
        (is (zero? @client-calls)
            "no slack client call when not configured")))))

(deftest conversation-permalink-returns-nil-when-channel-or-ts-missing-test
  (testing "conversation-permalink short-circuits to nil when channel or ts is missing — no client call"
    (let [client-calls (atom 0)]
      (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?     (constantly true)
                                  channel.settings/unobfuscated-slack-app-token (constantly "xoxb-test")
                                  slackbot.client/get-permalink          (fn [& _]
                                                                           (swap! client-calls inc)
                                                                           {:ok true})]
        (is (nil? (slackbot/conversation-permalink nil "1.0")))
        (is (nil? (slackbot/conversation-permalink "C123" nil)))
        (is (zero? @client-calls))))))

(deftest conversation-permalink-happy-path-test
  (testing "conversation-permalink returns the Slack permalink string when ok is true"
    (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?     (constantly true)
                                channel.settings/unobfuscated-slack-app-token (constantly "xoxb-test")
                                slackbot.client/get-permalink (fn [_client {:keys [channel ts]}]
                                                                {:ok        true
                                                                 :permalink (format "https://slack.example/%s/%s" channel ts)})]
      (is (= "https://slack.example/C123/1.0"
             (slackbot/conversation-permalink "C123" "1.0"))))))

(deftest conversation-permalink-returns-nil-when-slack-says-not-ok-test
  (testing "conversation-permalink returns nil when Slack responds with {:ok false}"
    (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?     (constantly true)
                                channel.settings/unobfuscated-slack-app-token (constantly "xoxb-test")
                                slackbot.client/get-permalink          (fn [& _]
                                                                         {:ok false :error "channel_not_found"})]
      (is (nil? (slackbot/conversation-permalink "C123" "1.0"))))))

(deftest conversation-permalink-swallows-client-exception-test
  (testing "exceptions from the Slack client are caught — function returns nil rather than propagating"
    (mt/with-dynamic-fn-redefs [channel.settings/slack-configured?     (constantly true)
                                channel.settings/unobfuscated-slack-app-token (constantly "xoxb-test")
                                slackbot.client/get-permalink          (fn [& _]
                                                                         (throw (ex-info "slack down" {})))]
      (is (nil? (slackbot/conversation-permalink "C123" "1.0"))))))

;; -------------------------------- Visualization Integration Tests --------------------------------

(deftest ^:synchronized adhoc-viz-execution-test
  (testing "POST /events with adhoc_viz executes query and uploads image"
    (tu/with-slackbot-setup
      (let [mock-ai-text    "Here's your data"
            mock-query      {:database 1 :type "query" :query {:source-table 2}}
            mock-data-parts [{:type "adhoc_viz" :value {:query mock-query :display "bar"}}]
            event-body      (update tu/base-dm-event :event merge
                                    {:text "Show me sales data" :channel "C789"
                                     :ts "1234567890.000003" :event_ts "1234567890.000003"
                                     :thread_ts "1234567890.000000"})]
        (tu/with-slackbot-mocks
          {:ai-text mock-ai-text :data-parts mock-data-parts}
          (fn [{:keys [stop-stream-calls image-calls generate-adhoc-output-calls fake-png-bytes]}]
            (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event-body) event-body)
            (u/poll {:thunk #(and (>= (count @stop-stream-calls) 1) (>= (count @image-calls) 1))
                     :done? true? :timeout-ms 5000})
            (testing "generate-adhoc-output called with correct query and display"
              (is (= 1 (count @generate-adhoc-output-calls)))
              (is (= mock-query (:query (first @generate-adhoc-output-calls))))
              (is (= :bar (:display (first @generate-adhoc-output-calls)))))
            (testing "image uploaded with adhoc filename"
              (is (= 1 (count @image-calls)))
              (is (re-matches #"adhoc-\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}\.png" (:filename (first @image-calls))))
              (is (= (vec fake-png-bytes) (vec (:image-bytes (first @image-calls))))))
            (testing "stop-stream includes the uploaded image and feedback controls"
              (let [blocks (:blocks (first @stop-stream-calls))]
                (is (= ["section" "image" "context_actions"] (mapv :type blocks)))
                (is (re-matches #"FIMG-\d+" (get-in blocks [1 :slack_file :id])))))))))))

(deftest ^:synchronized adhoc-viz-default-display-test
  (testing "POST /events with adhoc_viz uses :table when display not specified"
    (tu/with-slackbot-setup
      (let [mock-query      {:database 1 :type "query" :query {:source-table 2}}
            mock-data-parts [{:type "adhoc_viz" :value {:query mock-query}}]
            event-body      (update tu/base-dm-event :event merge
                                    {:text "Show data" :ts "1234567890.000004" :event_ts "1234567890.000004"})]
        (tu/with-slackbot-mocks
          {:ai-text "Here's your table" :data-parts mock-data-parts}
          (fn [{:keys [generate-adhoc-output-calls stop-stream-calls]}]
            (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event-body) event-body)
            (u/poll {:thunk #(and (>= (count @stop-stream-calls) 1) (>= (count @generate-adhoc-output-calls) 1))
                     :done? true? :timeout-ms 5000})
            (testing "display defaults to :table"
              (is (= :table (:display (first @generate-adhoc-output-calls)))))))))))

(deftest ^:synchronized mixed-viz-types-test
  (testing "POST /events handles both static_viz and adhoc_viz in same response"
    (tu/with-slackbot-setup
      (let [mock-query      {:database 1 :type "query" :query {:source-table 2}}
            mock-data-parts [{:type "static_viz" :value {:entity_id 101}}
                             {:type "adhoc_viz" :value {:query mock-query :display "line"}}
                             {:type "static_viz" :value {:entity_id 202}}]
            event-body      (update tu/base-dm-event :event merge
                                    {:text "Show me everything" :channel "C456"
                                     :ts "1234567890.000005" :event_ts "1234567890.000005"
                                     :thread_ts "1234567890.000000"})]
        (tu/with-slackbot-mocks
          {:ai-text "Here's everything" :data-parts mock-data-parts}
          (fn [{:keys [image-calls stop-stream-calls generate-card-output-calls generate-adhoc-output-calls]}]
            (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event-body) event-body)
            (u/poll {:thunk #(>= (count @image-calls) 3) :done? true? :timeout-ms 5000})
            (testing "static_viz cards rendered"
              (is (= #{101 202} (set (map :card-id @generate-card-output-calls)))))
            (testing "adhoc_viz query rendered"
              (is (= 1 (count @generate-adhoc-output-calls)))
              (is (= :line (:display (first @generate-adhoc-output-calls)))))
            (testing "all images uploaded"
              (is (= 3 (count @image-calls))))
            (testing "stop-stream includes all uploaded image blocks"
              (let [blocks (:blocks (first @stop-stream-calls))]
                (is (= ["section" "image" "section" "image" "section" "image" "context_actions"]
                       (mapv :type blocks)))))))))))

(deftest ^:synchronized viz-error-posts-error-message-test
  (testing "posts error message when visualization generation fails"
    (tu/with-slackbot-setup
      (let [event-body (update tu/base-dm-event :event merge
                               {:text "Show me a chart" :channel "C456"
                                :ts "1234567890.000010" :event_ts "1234567890.000010"
                                :thread_ts "1234567890.000000"})]
        (tu/with-slackbot-mocks
          {:ai-text "Here's your chart" :data-parts [{:type "static_viz" :value {:entity_id 999999}}]}
          (fn [{:keys [post-calls stop-stream-calls]}]
            (mt/with-dynamic-fn-redefs
              [slackbot.query/generate-card-output (fn [_card-id & _]
                                                     (throw (ex-info "Unexpected render error" {})))]
              (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event-body) event-body)
              (let [error-msg "Query execution failed, please try again."]
                (u/poll {:thunk #(and (>= (count @stop-stream-calls) 1)
                                      (some (fn [m] (= error-msg (:text m))) @post-calls))
                         :done? true? :timeout-ms 5000})
                (is (some #(= error-msg (:text %)) @post-calls))))))))))

(deftest ^:synchronized viz-error-does-not-block-other-vizs-test
  (testing "a failing viz does not prevent subsequent vizs from rendering"
    (tu/with-slackbot-setup
      (let [fake-png   (byte-array [0x89 0x50 0x4E 0x47])
            event-body (update tu/base-dm-event :event merge
                               {:text "Show me charts" :channel "C456"
                                :ts "1234567890.000011" :event_ts "1234567890.000011"
                                :thread_ts "1234567890.000000"})]
        (tu/with-slackbot-mocks
          {:ai-text "Here are your charts"
           :data-parts [{:type "static_viz" :value {:entity_id 999999}}
                        {:type "static_viz" :value {:entity_id 123}}]}
          (fn [{:keys [post-calls image-calls stop-stream-calls]}]
            (mt/with-dynamic-fn-redefs
              [slackbot.query/generate-card-output (fn [card-id & _]
                                                     (if (= card-id 999999)
                                                       (throw (ex-info "Unexpected render error" {}))
                                                       {:type :image :content fake-png :card-name (str "Card " card-id)}))]
              (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event-body) event-body)
              (u/poll {:thunk #(and (>= (count @stop-stream-calls) 1) (>= (count @image-calls) 1))
                       :done? true? :timeout-ms 5000})
              (testing "error message posted for failing viz"
                (is (some #(= "Query execution failed, please try again." (:text %)) @post-calls)))
              (testing "second card still uploads"
                (is (= 1 (count @image-calls)))))))))))

(deftest ^:synchronized viz-caption-and-link-on-image-test
  (testing "image viz for static_viz uses the card name as caption, not the AI-provided caption"
    (tu/with-slackbot-setup
      (let [mock-data-parts [{:type "static_viz" :value {:entity_id 101 :title "AI-generated caption"}}]
            event-body      (update tu/base-dm-event :event merge
                                    {:text "Show revenue" :channel "C456"
                                     :ts "1234567890.000020" :event_ts "1234567890.000020"
                                     :thread_ts "1234567890.000000"})]
        (tu/with-slackbot-mocks
          {:ai-text "Here's your chart" :data-parts mock-data-parts}
          (fn [{:keys [image-calls stop-stream-calls]}]
            (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event-body) event-body)
            (u/poll {:thunk #(and (>= (count @stop-stream-calls) 1) (>= (count @image-calls) 1))
                     :done? true? :timeout-ms 5000})
            (let [img    (first @image-calls)
                  blocks (:blocks (first @stop-stream-calls))]
              (testing "filename uses slugified card name"
                (is (= "card_101.png" (:filename img))))
              (testing "caption block uses card name with link, not AI caption"
                (let [caption-text (get-in blocks [0 :text :text])]
                  (is (str/includes? caption-text "Card 101"))
                  (is (not (str/includes? caption-text "AI-generated caption")))
                  (is (str/includes? caption-text "/question/101"))))
              (testing "image block references the uploaded Slack file"
                (is (= (:file-id img) (get-in blocks [1 :slack_file :id])))))))))))

(deftest ^:synchronized viz-query-run-names-its-reply-test
  (testing "the query run of a chart in a Slack reply names the conversation and the assistant message (BOT-2381)"
    (tu/with-slackbot-setup
      (let [mock-query      {:database 1 :type "query" :query {:source-table 2}}
            mock-data-parts [{:type "adhoc_viz" :value {:query mock-query :title "Sales Data" :link "/question#abc123"}}]
            event-body      (update tu/base-dm-event :event merge
                                    {:text "Show sales" :ts "1234567890.000031" :event_ts "1234567890.000031"
                                     :thread_ts "1234567890.000030"})]
        (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
          (tu/with-slackbot-mocks
            {:ai-text "Here's your table" :data-parts mock-data-parts}
            (fn [{:keys [stop-stream-calls viz-links ai-request-calls]}]
              (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event-body) event-body)
              (u/poll {:thunk #(and (>= (count @stop-stream-calls) 1) (>= (count @viz-links) 1))
                       :done? true? :timeout-ms 5000})
              (let [{:keys [conversation-id]} (last @ai-request-calls)]
                (is (= [{:metabot-conversation-id conversation-id
                         :metabot-message-id      (t2/select-one-pk :model/MetabotMessage
                                                                    :conversation_id conversation-id
                                                                    :role "assistant")
                         :metabot-rerun?          false}]
                       @viz-links))))))))))

(deftest ^:synchronized table-viz-with-caption-test
  (testing "table viz posts include caption block with link"
    (tu/with-slackbot-setup
      (let [mock-query      {:database 1 :type "query" :query {:source-table 2}}
            mock-data-parts [{:type "adhoc_viz" :value {:query mock-query :title "Sales Data" :link "/question#abc123"}}]
            event-body      (update tu/base-dm-event :event merge
                                    {:text "Show sales" :ts "1234567890.000021" :event_ts "1234567890.000021"
                                     :thread_ts "1234567890.000000"})]
        (tu/with-slackbot-mocks
          {:ai-text "Here's your table" :data-parts mock-data-parts}
          (fn [{:keys [stop-stream-calls generate-adhoc-output-calls]}]
            (mt/client :post 200 "metabot/slack/events" (tu/slack-request-options event-body) event-body)
            (u/poll {:thunk #(and (>= (count @stop-stream-calls) 1) (>= (count @generate-adhoc-output-calls) 1))
                     :done? true? :timeout-ms 5000})
            (let [viz-blocks (:blocks (first @stop-stream-calls))]
              (testing "table viz is finalized in stop-stream blocks"
                (is (seq viz-blocks)))
              (testing "first block is caption with mrkdwn text"
                (let [caption-block (first viz-blocks)]
                  (is (= "section" (:type caption-block)))
                  (is (= "mrkdwn" (get-in caption-block [:text :type])))
                  (is (str/includes? (get-in caption-block [:text :text]) "Sales Data"))))
              (testing "feedback controls are appended after table blocks"
                (is (= "context_actions" (get-in viz-blocks [2 :type])))
                (is (= "feedback_buttons" (get-in viz-blocks [2 :elements 0 :type])))))))))))

;; -------------------------------- Metrics Tests --------------------------------

(deftest ^:synchronized dm-response-metrics-test
  (testing "Successful DM response increments prometheus counters and records duration"
    (mt/with-prometheus-system! [_ system]
      (tu/with-slackbot-setup
        (tu/with-slackbot-mocks
          {:ai-text "Hello!"}
          (fn [{:keys [stop-stream-calls]}]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options tu/base-dm-event) tu/base-dm-event)]
              (is (= "ok" response))
              (u/poll {:thunk #(>= (count @stop-stream-calls) 1) :done? true? :timeout-ms 5000})
              (testing "responses-generated counter is incremented for dm/success"
                (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-slackbot/responses-generated
                                                                {:source "dm" :result "success"}))))
              (testing "response-duration-ms histogram is recorded"
                (is (pos? (:sum (mt/metric-value system :metabase-slackbot/response-duration-ms {:source "dm"}))))))))))))

(deftest ^:synchronized channel-response-metrics-test
  (testing "Successful channel response increments prometheus counters"
    (mt/with-prometheus-system! [_ system]
      (tu/with-slackbot-setup
        (tu/with-slackbot-mocks
          {:ai-text "Hello!"}
          (fn [_]
            (let [response (mt/client :post 200 "metabot/slack/events"
                                      (tu/slack-request-options tu/base-mention-event) tu/base-mention-event)
                  response-generated #(mt/metric-value system :metabase-slackbot/responses-generated
                                                       {:source "channel" :result "success"})]
              (is (= "ok" response))
              (u/poll {:thunk response-generated, :done? pos?, :timeout-ms 5000})
              (testing "responses-generated counter is incremented for channel/success"
                (is (prometheus-test/approx= 1 (response-generated)))))))))))

(deftest ^:synchronized error-response-metrics-test
  (testing "Failed response increments error counter and records duration"
    (mt/with-prometheus-system! [_ system]
      (tu/with-slackbot-setup
        (tu/with-slackbot-mocks
          {:ai-text "Hello!"}
          (fn [_]
            (mt/with-dynamic-fn-redefs [slackbot.streaming/send-response (fn [& _] (throw (Exception. "boom")))]
              (let [response (mt/client :post 200 "metabot/slack/events"
                                        (tu/slack-request-options tu/base-dm-event) tu/base-dm-event)]
                (is (= "ok" response))
                (u/poll {:thunk #(prometheus-test/approx= 1 (mt/metric-value system :metabase-slackbot/responses-generated
                                                                             {:source "dm" :result "error"}))
                         :done? true? :timeout-ms 5000})
                (testing "responses-generated error counter is incremented"
                  (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-slackbot/responses-generated
                                                                  {:source "dm" :result "error"}))))
                (testing "response-duration-ms histogram is recorded even on error"
                  (is (pos? (:sum (mt/metric-value system :metabase-slackbot/response-duration-ms {:source "dm"})))))))))))))

(deftest ^:synchronized delete-response-metrics-test
  (testing "Deleting a response increments responses-deleted counter"
    (mt/with-prometheus-system! [_ system]
      (tu/with-slackbot-setup
        (let [channel-id "C123"
              message-ts "1234567890.000001"
              user-id    (mt/user->id :rasta)]
          (mt/with-dynamic-fn-redefs [slackbot.client/update-message (constantly {:ok true})
                                      slackbot.persistence/soft-delete-response! (constantly true)]
            (#'slackbot/replace-response-with-removed-notice!
             {:token "xoxb-test"} channel-id message-ts user-id)
            (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-slackbot/responses-deleted)))))))))
