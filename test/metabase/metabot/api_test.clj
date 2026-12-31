(ns metabase.metabot.api-test
  (:require
   [clojure.core.async :as a]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [compojure.response]
   [java-time.api :as t]
   [metabase.api.common :as mb.api]
   [metabase.api.macros :as api.macros]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.llm.settings :as llm.settings]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.agent.core :as agent]
   [metabase.metabot.agent.prompt-fingerprint :as prompt-fingerprint]
   [metabase.metabot.ai :as metabot.ai]
   [metabase.metabot.api :as api]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.context :as metabot.context]
   [metabase.metabot.conversation-title :as conversation-title]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.feedback :as metabot.feedback]
   [metabase.metabot.persistence :as metabot.persistence]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self :as metabot.self]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.self.core :as self.core]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.test-util :as mut]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.test-util :as search.tu]
   [metabase.server.streaming-response :as sr]
   [metabase.server.test-util :as server.tu]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.test.server.handler :as test.server.handler]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private test-provider "openrouter/anthropic/claude-haiku-4-5")

(deftest agent-streaming-metabot-resolution-test
  (mt/with-temporary-setting-values [metabot-enabled? true
                                     embedded-metabot-enabled? true]
    (doseq [[request-id entity-id profile-id]
            [["metabotmetabotmetabot" "metabotmetabotmetabot" :internal]
             ["embeddedmetabotmetabo" "embeddedmetabotmetabo" :embedding_next]
             ["b5716059-ad40-4d83-a4e1-673af020b2d8" "metabotmetabotmetabot" :internal]
             ["c61bf5f5-1025-47b6-9298-bf1827105bb6" "embeddedmetabotmetabo" :embedding_next]
             [nil "metabotmetabotmetabot" :internal]]]
      (testing (str "Metabot request id " request-id)
        (let [received (atom nil)
              received-context (atom nil)
              create-context (mt/original-fn #'metabot.context/create-context)]
          (mt/with-model-cleanup [:model/MetabotMessage
                                  [:model/MetabotConversation :created_at]]
            (mt/with-dynamic-fn-redefs [metabot.context/create-context (fn [ctx opts]
                                                                         (reset! received-context opts)
                                                                         (create-context ctx opts))
                                        agent/run-agent-loop (fn [opts]
                                                               (reset! received opts)
                                                               [])
                                        conversation-title/ensure-title! (constantly {:status :missing})]
              (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                    (cond-> {:message "Hello"
                                             :context {}
                                             :conversation_id (str (random-uuid))}
                                      request-id (assoc :metabot_id request-id)))
              (is (= (t2/select-one :model/Metabot :entity_id entity-id)
                     (:metabot @received)))
              (is (= (:metabot @received) (:metabot @received-context)))
              (is (= profile-id (:profile-id @received))))))))))

(deftest agent-streaming-unknown-metabot-test
  (let [conversation-id (str (random-uuid))]
    (is (= "Unknown Metabot."
           (mt/user-http-request :rasta :post 400 "metabot/agent-streaming"
                                 {:metabot_id "nonexistent-entity-id"
                                  :message "Hello"
                                  :context {}
                                  :conversation_id conversation-id})))
    (is (not (t2/exists? :model/MetabotConversation :id conversation-id)))))

(deftest feedback-metabot-id-test
  (mt/with-temp [:model/Metabot {:keys [id entity_id]} {:name "Feedback Metabot"}]
    (mt/with-temporary-setting-values [metabot-enabled? false
                                       embedded-metabot-enabled? true]
      (mt/with-dynamic-fn-redefs [metabot.feedback/persist-feedback! (constantly nil)
                                  metabot.feedback/persist-source-feedback! (constantly nil)]
        (doseq [metabot-id [nil id entity_id]
                [endpoint feedback] [["feedback" {:positive true}]
                                     ["source-feedback" {:positive true :source_id 42 :source_type "table"}]]]
          (is (nil? (mt/user-http-request :rasta :post 204 (str "metabot/" endpoint)
                                          (cond-> (assoc feedback :message_id "test-message")
                                            metabot-id (assoc :metabot_id metabot-id))))))))))

(deftest native-agent-streaming-test
  (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                     metabot.settings/llm-metabot-provider test-provider]
    (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
      (with-redefs [config/is-dev? true]
        (let [conversation-id (str (random-uuid))
              question        {:role "user" :content "Test native streaming"}]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                              (mut/mock-llm-response
                                                               [{:type :start :id "msg-1"}
                                                                {:type :text :text "Hello from native agent!"}
                                                                {:type  :usage       :usage {:promptTokens 10 :completionTokens 5}
                                                                 :model "test-model" :id    "msg-1"
                                                                 :finish-reason "length"}]))
                                      metabot.self/context-window-tokens (constantly 1000)
                                      conversation-title/ensure-title! (constantly {:status :ready
                                                                                    :title  "Orders by Month"})]
            (testing "Native agent streaming request"
              (mt/with-model-cleanup [:model/MetabotMessage
                                      [:model/MetabotConversation :created_at]]
                (let [response (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                     {:message         (:content question)
                                                      :context         {}
                                                      :conversation_id conversation-id
                                                      :state           {}})
                      lines    (->> (str/split-lines response)
                                    (filter #(str/starts-with? % "data: ")))
                      events   (->> lines
                                    (remove #(= "data: [DONE]" %))
                                    (mapv #(json/decode+kw (subs % 6))))
                      conv     (t2/select-one :model/MetabotConversation :id conversation-id)
                      messages (t2/select :model/MetabotMessage :conversation_id conversation-id
                                          {:order-by [[:id :asc]]})]
                  (testing "response is an SSE stream of typed events ending with [DONE]"
                    (is (= "data: [DONE]" (last lines)))
                    (is (= ["start" "data-conversation-title" "start-step"] (mapv :type (take 3 events))))
                    (is (= ["finish-step" "finish"] (mapv :type (take-last 2 events))))
                    (is (=? {:type "data-conversation-title" :data "Orders by Month"}
                            (second events)))
                    (let [text-deltas (filter #(= "text-delta" (:type %)) events)]
                      (is (= "Hello from native agent!"
                             (apply str (map :delta text-deltas)))))
                    (is (=? {:finishReason "length"
                             :messageMetadata {:usage               {:inputTokens 10 :outputTokens 5 :totalTokens 15}
                                               :contextTokens       15
                                               :contextWindowTokens 1000}}
                            (u/seek #(= "finish" (:type %)) events))
                        "finish event carries accumulated and final-call context usage"))
                  (testing "the finish event carries the server's elapsed time, and the stored reply gives the same number"
                    (let [elapsed (get-in (u/seek #(= "finish" (:type %)) events) [:messageMetadata :elapsedMs])
                          reply   (u/seek #(= :assistant (:role %)) messages)]
                      (is (nat-int? elapsed))
                      (is (= elapsed (metabot.persistence/elapsed-ms (:created_at reply) (:finished_at reply))))
                      (is (= elapsed (:elapsedMs (u/seek #(= "agent" (:role %))
                                                         (metabot.persistence/messages->client-messages messages)))))))
                  (is (=? {:user_id (mt/user->id :rasta)}
                          conv))
                  ;; Native agent stores parts in the v2 at-rest format
                  (is (=? [{:total_tokens 0
                            :role         :user
                            :data         [{:type "text" :text (:content question)}]
                            :data_version 2}
                           {:total_tokens  pos-int?
                            :role          :assistant
                            ;; the <context> block sent before the user's message comes first, so the
                            ;; next turn can send that message again with the same bytes
                            :data          [{:type "data-context"
                                             :data {:block #"(?s)<context>.*</context>\n" :full true}}
                                            {:type "step-start"}
                                            {:type "text" :text "Hello from native agent!" :state "done"}]
                            :data_version  2
                            ;; the provider truncated this turn, so the row records why it stopped
                            :finished      true
                            :finish_reason "length"}]
                          messages))
                  (is (nil? (:context_window_full (second messages)))
                      "15 context tokens against a 1000-token window leave room, so the row is not full"))))))))))

(deftest native-agent-streaming-records-context-window-full-test
  (testing "a length stop whose context reached the streamed window is saved as full"
    (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider test-provider]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (let [conversation-id (str (random-uuid))]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                              (mut/mock-llm-response
                                                               [{:type :start :id "msg-1"}
                                                                {:type :text :text "cut o"}
                                                                {:type  :usage       :usage {:promptTokens 10 :completionTokens 5}
                                                                 :model "test-model" :id    "msg-1"
                                                                 :finish-reason "length"}]))
                                      metabot.self/context-window-tokens (constantly 15)
                                      conversation-title/ensure-title! (constantly {:status :ready
                                                                                    :title  "Orders by Month"})]
            (mt/with-model-cleanup [:model/MetabotMessage
                                    [:model/MetabotConversation :created_at]]
              (let [response (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                   {:message         "Test full window"
                                                    :context         {}
                                                    :conversation_id conversation-id
                                                    :state           {}})
                    finish   (->> (str/split-lines response)
                                  (filter #(str/starts-with? % "data: "))
                                  (remove #(= "data: [DONE]" %))
                                  (map #(json/decode+kw (subs % 6)))
                                  (u/seek #(= "finish" (:type %))))]
                (testing "the stream reports the same window the row is judged against"
                  (is (=? {:finishReason    "length"
                           :messageMetadata {:contextTokens 15 :contextWindowTokens 15}}
                          finish)))
                (is (=? {:finish_reason "length" :context_tokens 15 :context_window_full true}
                        (t2/select-one :model/MetabotMessage
                                       :conversation_id conversation-id :role "assistant")))))))))))

(deftest native-agent-streaming-elapsed-time-of-one-clock-test
  (testing "with the app database's clock two days behind this server's, the finish event's elapsed time holds no part
            of those days"
    (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider test-provider]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (let [conversation-id (str (random-uuid))
              app-db-now      (mt/original-fn #'metabot.db/app-db-now)
              start-turn!     (mt/original-fn #'metabot.persistence/start-turn!)]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                              (mut/mock-llm-response
                                                               [{:type :start :id "msg-1"}
                                                                {:type :text :text "Hello"}
                                                                {:type  :usage       :usage {:promptTokens 10 :completionTokens 5}
                                                                 :model "test-model" :id    "msg-1"}]))
                                      conversation-title/ensure-title! (constantly {:status :missing})
                                      ;; Both of the app database's times are two days behind: the time that it gives
                                      ;; now, and the `created_at` that it stamped. Two days are more than the
                                      ;; difference between any two zones, so no zone setting can hide them.
                                      metabot.db/app-db-now #(t/minus (app-db-now) (t/days 2))
                                      metabot.persistence/start-turn!
                                      (fn [& args]
                                        (let [turn       (apply start-turn! args)
                                              created-at (t/minus (:assistant-created-at turn) (t/days 2))]
                                          (t2/update! :model/MetabotMessage :id (:assistant-msg-id turn)
                                                      {:created_at created-at})
                                          (assoc turn :assistant-created-at created-at)))]
            (mt/with-model-cleanup [:model/MetabotMessage
                                    [:model/MetabotConversation :created_at]]
              (let [response (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                   {:message         "Test one clock"
                                                    :context         {}
                                                    :conversation_id conversation-id
                                                    :state           {}})
                    elapsed  (->> (str/split-lines response)
                                  (filter #(str/starts-with? % "data: "))
                                  (remove #(= "data: [DONE]" %))
                                  (map #(json/decode+kw (subs % 6)))
                                  (u/seek #(= "finish" (:type %)))
                                  :messageMetadata
                                  :elapsedMs)
                    reply    (t2/select-one :model/MetabotMessage :conversation_id conversation-id :role "assistant")]
                (is (nat-int? elapsed))
                (is (< elapsed 60000)
                    "a time of this server's clock in the number makes it two days")
                (is (= elapsed (metabot.persistence/elapsed-ms (:created_at reply) (:finished_at reply)))
                    "the stored reply gives the same number")))))))))

(deftest agent-streaming-offers-run-query-only-in-a-private-conversation-test
  (let [rasta (mt/user->id :rasta)]
    (mt/with-temporary-setting-values [llm.settings/llm-providers                       llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider             test-provider
                                       metabot.settings/metabot-query-execution-enabled? true]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (mt/with-temp [:model/MetabotConversation {own :id}    {:user_id rasta}
                       :model/MetabotConversation {joined :id} {:user_id rasta}
                       :model/MetabotMessage      _            {:conversation_id joined, :user_id (mt/user->id :lucky)}
                       :model/MetabotConversation {thread :id} {:user_id rasta, :slack_thread_ts "1.2"}]
          (mt/with-model-cleanup [:model/MetabotMessage]
            (let [offered? (fn [conversation-id]
                             (let [requests (atom [])]
                               (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                                           (fn [request]
                                                             (swap! requests conj request)
                                                             (mut/mock-llm-response [{:type :text :text "Done"}]))
                                                           conversation-title/ensure-title!
                                                           (constantly {:status :ready, :title "Orders"})]
                                 (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                       {:message         "How many orders?"
                                                        :context         {}
                                                        :conversation_id conversation-id
                                                        :state           {}}))
                               (contains? (set (map :tool-name (:tools (first @requests)))) "run_query")))]
              (testing "the user's own conversation offers run_query"
                (is (true? (offered? own))))
              (testing "a conversation someone else has written to does not"
                (is (false? (offered? joined))))
              (testing "a Slack thread does not"
                (is (false? (offered? thread)))))))))))

(deftest agent-streaming-sql-editor-request-follows-native-query-permission-test
  (mt/with-temp [:model/Database {other-db :id} {:engine :h2}]
    (mt/with-no-data-perms-for-all-users!
      (doseq [db-id [(mt/id) other-db]]
        (perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted)
        (perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :query-builder))
      (mt/with-temporary-setting-values [llm.settings/llm-providers           llm.tu/default-connections
                                         metabot.settings/llm-metabot-provider test-provider]
        (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
          (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
            (let [ask! (fn []
                         (let [requests (atom [])
                               response (mt/with-dynamic-fn-redefs
                                          [openrouter/openrouter
                                           (fn [request]
                                             (mut/mock-llm-response
                                              (if (= 1 (count (swap! requests conj request)))
                                                [{:type      :tool-input
                                                  :id        "t1"
                                                  :function  "create_sql_query"
                                                  :arguments {:database_id (mt/id)
                                                              :sql_query   "SELECT 1"
                                                              :title       "SQL editor"}}]
                                                [{:type :text :text "Done."}])))
                                           conversation-title/ensure-title!
                                           (constantly {:status :ready, :title "SQL editor"})]
                                          (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                                {:message         "Open the SQL editor"
                                                                 :context         {:capabilities ["permission:save_questions"
                                                                                                  "permission:write_sql_queries"]}
                                                                 :conversation_id (str (random-uuid))
                                                                 :state           {}}))]
                           {:sql-tool-offered? (contains? (set (map :tool-name (:tools (first @requests))))
                                                          "create_sql_query")
                            :sql-query-sent?   (str/includes? response "mbql.stage/native")}))]
              (testing "a user who may not write SQL on any database is offered no SQL tool and sent no SQL query"
                (let [{:keys [sql-tool-offered? sql-query-sent?]} (ask!)]
                  (is (false? sql-tool-offered?))
                  (is (false? sql-query-sent?))))
              (testing "a user who may write SQL only on another database is sent no SQL query for this one"
                (perms/set-database-permission! (perms-group/all-users) other-db
                                                :perms/create-queries :query-builder-and-native)
                (let [{:keys [sql-tool-offered? sql-query-sent?]} (ask!)]
                  (is (true? sql-tool-offered?) "native permission on another database keeps the SQL tools")
                  (is (false? sql-query-sent?))))
              (testing "a user who may write SQL on this database is sent the SQL query"
                (perms/set-database-permission! (perms-group/all-users) (mt/id)
                                                :perms/create-queries :query-builder-and-native)
                (is (true? (:sql-query-sent? (ask!))))))))))))

(deftest native-agent-streaming-context-overflow-error-test
  (testing "an OpenRouter 400 for a request over the window streams the \"full\" copy and error code"
    (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider test-provider]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (let [conversation-id (str (random-uuid))
              ;; OpenRouter's 400 body for a request over the window (probed 2026-10-09,
              ;; https://github.com/metabase/metabase/pull/83989).
              e               (ex-info "OpenRouter API error (HTTP 400)"
                                       {:api-error true
                                        :status    400
                                        :provider  "openrouter"
                                        :body      {:error {:message  "This endpoint's maximum context length is 200000 tokens."
                                                            :code     400
                                                            :metadata {:provider_name nil}}}})]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (throw e))
                                      conversation-title/ensure-title! (constantly {:status :ready
                                                                                    :title  "Orders by Month"})]
            (mt/with-model-cleanup [:model/MetabotMessage
                                    [:model/MetabotConversation :created_at]]
              (let [response (mt/with-log-level [metabase.metabot.agent.core :fatal]
                               (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                     {:message         "Test full context"
                                                      :context         {}
                                                      :conversation_id conversation-id
                                                      :state           {}}))
                    events   (->> (str/split-lines response)
                                  (filter #(str/starts-with? % "data: "))
                                  (remove #(= "data: [DONE]" %))
                                  (mapv #(json/decode+kw (subs % 6))))]
                (is (=? {:errorText "This conversation has reached its maximum length and can't continue. Please start a new chat."}
                        (u/seek #(= "error" (:type %)) events)))
                (is (=? {:finishReason    "error"
                         :messageMetadata {:errorCode "ai_provider_context_full"}}
                        (u/seek #(= "finish" (:type %)) events)))
                (testing "the conversation endpoint keeps the turn, so a reload still reads as full"
                  (is (=? [{:role "user"}
                           {:role   "agent"
                            :status {:type "errored" :error {:type "ai_provider_context_full" :message string?}}}]
                          (:messages (mt/user-http-request :rasta :get 200
                                                           (str "metabot/conversations/" conversation-id))))))))))))))

(def ^:private openrouter-error-chunks
  "Raw OpenRouter chunks for a generation the upstream model abandoned: OpenRouter reports that as
  `finish_reason \"error\"` rather than as an error event."
  [{:id      "gen-error-1"
    :model   "anthropic/claude-haiku-4-5"
    :choices [{:index 0 :delta {:role "assistant" :content "Here's what I fou"} :finish_reason nil}]}
   {:choices [{:index 0 :delta {} :finish_reason "error"}]}
   {:choices [] :usage {:prompt_tokens 12 :completion_tokens 3}}])

(deftest native-agent-streaming-openrouter-error-finish-persists-errored-turn-test
  (testing "a provider failure reported as a finish reason ends the stream as an error and persists as one"
    (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider test-provider]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (with-redefs [config/is-dev? true]
          (let [conversation-id (str (random-uuid))]
            (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                                (eduction (openrouter/openrouter->aisdk-chunks-xf)
                                                                          openrouter-error-chunks))
                                        metabot.self/context-window-tokens (constantly 1000)
                                        conversation-title/ensure-title! (constantly {:status :ready
                                                                                      :title  "Orders by Month"})]
              (mt/with-model-cleanup [:model/MetabotMessage
                                      [:model/MetabotConversation :created_at]]
                (let [response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                      {:message         "Test provider failure"
                                                       :context         {}
                                                       :conversation_id conversation-id
                                                       :state           {}})
                      events    (->> (str/split-lines response)
                                     (filter #(str/starts-with? % "data: "))
                                     (remove #(= "data: [DONE]" %))
                                     (mapv #(json/decode+kw (subs % 6))))
                      messages  (t2/select :model/MetabotMessage :conversation_id conversation-id)
                      assistant (u/seek #(= :assistant (:role %)) messages)]
                  (testing "the SSE stream carries an error event and finishes as an error"
                    (is (= 1 (count (filterv #(= "error" (:type %)) events))))
                    (is (=? {:type "finish" :finishReason "error"}
                            (u/seek #(= "finish" (:type %)) events))))
                  (testing "so the turn is persisted as errored, not as a clean stop"
                    ;; the error column is filled by api.clj's own seek over the finalized parts
                    (is (some? (:error assistant)))
                    (is (=? {:message string?} (json/decode+kw (:error assistant))))
                    (is (true? (:finished assistant)))
                    (is (nil? (:finish_reason assistant))
                        "an errored turn is not also an incomplete one"))
                  (testing "and the conversation endpoint drops the errored pair"
                    (is (= []
                           (:messages (mt/user-http-request :rasta :get 200
                                                            (str "metabot/conversations/" conversation-id)))))))))))))))

(def ^:private claude-hidden-thinking-events
  "Claude wire events of a reply whose thinking streams as empty deltas until its summary."
  (concat [{:type    "message_start"
            :message {:id "msg-1" :model "claude-opus-5-6" :usage {:input_tokens 10 :output_tokens 0}}}
           {:type "content_block_start" :index 0 :content_block {:type "thinking"}}]
          (repeat 3 {:type "content_block_delta" :index 0 :delta {:type "thinking_delta" :thinking ""}})
          [{:type "content_block_delta" :index 0 :delta {:type "thinking_delta" :thinking "Counted the orders."}}
           {:type "content_block_delta" :index 0 :delta {:type "signature_delta" :signature "sig"}}
           {:type "content_block_stop" :index 0}
           {:type "content_block_start" :index 1 :content_block {:type "text"}}
           {:type "content_block_delta" :index 1 :delta {:type "text_delta" :text "There are 42 orders."}}
           {:type "content_block_stop" :index 1}
           {:type "message_delta" :delta {:stop_reason "end_turn"} :usage {:input_tokens 10 :output_tokens 5}}
           {:type "message_stop"}]))

(deftest native-agent-streaming-empty-thinking-keepalive-test
  (testing "each empty thinking event reaches the client as an SSE comment, before the summary of the thinking"
    (mt/with-temporary-setting-values [llm.settings/llm-providers            llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider test-provider]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter            (fn [_]
                                                                       (eduction (claude/claude->aisdk-chunks-xf)
                                                                                 claude-hidden-thinking-events))
                                    conversation-title/ensure-title! (constantly {:status :ready, :title "Orders"})]
          (mt/with-model-cleanup [:model/MetabotMessage
                                  [:model/MetabotConversation :created_at]]
            (let [response         (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                         {:message         "How many orders are there?"
                                                          :context         {}
                                                          :conversation_id (str (random-uuid))
                                                          :state           {}})
                  [before summary] (split-with #(not (str/includes? % "reasoning-delta")) (str/split-lines response))]
              (is (= 3 (count (filter #{": keepalive"} before))))
              (is (str/includes? (first summary) "Counted the orders.")))))))))

(def ^:private openrouter-midstream-overflow-chunks
  "Raw OpenRouter chunks for an overflow streamed after the 200: a first chunk of text, then OpenRouter's documented
  mid-stream error event.

  The event is the Chat Completions example at https://openrouter.ai/docs/api_reference/errors-and-debugging, with
  `error.code` 400, `error.message` \"Provider returned error\" and `error.metadata.error_type`
  \"context_length_exceeded\" in place of the example's rate-limit values."
  [{:id      "gen-abc123"
    :object  "chat.completion.chunk"
    :created 1234567890
    :model   "anthropic/claude-haiku-4.5"
    :choices [{:index 0 :delta {:role "assistant" :content "Here's what I fou"} :finish_reason nil}]}
   {:id       "gen-abc123"
    :object   "chat.completion.chunk"
    :created  1234567890
    :model    "anthropic/claude-haiku-4.5"
    :provider "Anthropic"
    :error    {:code 400 :message "Provider returned error" :metadata {:error_type "context_length_exceeded"}}
    :choices  [{:index 0 :delta {:content ""} :finish_reason "error"}]}])

(deftest native-agent-streaming-openrouter-midstream-context-overflow-test
  (testing "an overflow OpenRouter streams after its 200 streams the \"full\" copy and error code"
    (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider test-provider]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (let [conversation-id (str (random-uuid))]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                              (eduction (openrouter/openrouter->aisdk-chunks-xf)
                                                                        openrouter-midstream-overflow-chunks))
                                      conversation-title/ensure-title! (constantly {:status :ready
                                                                                    :title  "Orders by Month"})]
            (mt/with-model-cleanup [:model/MetabotMessage
                                    [:model/MetabotConversation :created_at]]
              (let [response (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                   {:message         "Test full context"
                                                    :context         {}
                                                    :conversation_id conversation-id
                                                    :state           {}})
                    events   (->> (str/split-lines response)
                                  (filter #(str/starts-with? % "data: "))
                                  (remove #(= "data: [DONE]" %))
                                  (mapv #(json/decode+kw (subs % 6))))]
                (is (=? {:errorText "This conversation has reached its maximum length and can't continue. Please start a new chat."}
                        (u/seek #(= "error" (:type %)) events)))
                (is (=? {:finishReason    "error"
                         :messageMetadata {:errorCode "ai_provider_context_full"}}
                        (u/seek #(= "finish" (:type %)) events)))
                (testing "the conversation endpoint keeps the turn, so a reload still reads as full"
                  (is (=? [{:role "user"}
                           {:role   "agent"
                            :status {:type "errored" :error {:type "ai_provider_context_full" :message string?}}}]
                          (:messages (mt/user-http-request :rasta :get 200
                                                           (str "metabot/conversations/" conversation-id))))))))))))))

(deftest emits-title-event-inline-when-ready-during-stream-test
  (testing "when the title becomes ready while streaming, the real title event is injected inline before the finish event"
    (let [conversation-id (str (random-uuid))
          title-future    (java.util.concurrent.CompletableFuture.)
          start-line      (self.core/format-sse-event {:type "start" :messageId "msg-1"})
          text-line       (self.core/format-sse-event {:type "text-delta" :id "txt-1" :delta "Hello"})
          finish-line     (self.core/format-sse-event {:type "finish"})
          title-line      (self.core/format-sse-event {:type "data-conversation-title" :data "Orders by Month"})
          lines           (reify clojure.lang.IReduceInit
                            (reduce [_ rf init]
                              (let [result (rf init start-line)]
                                (if (reduced? result)
                                  @result
                                  (do
                                    (.complete title-future "Orders by Month")
                                    (reduce rf result [text-line finish-line self.core/done-sse-line]))))))]
      (is (= [start-line text-line title-line finish-line self.core/done-sse-line]
             (into [] (#'api/inject-title-events-xf
                       {:status :pending :future title-future}
                       conversation-id)
                   lines))))))

(deftest stops-looking-up-the-title-once-the-job-settles-without-one-test
  (testing "a title job that finishes without a title is looked up once, not once per streamed line"
    (let [conversation-id (str (random-uuid))
          title-future    (doto (java.util.concurrent.CompletableFuture.) (.complete nil))
          lookups         (atom 0)
          lines           (mapv #(self.core/format-sse-event {:type "text-delta" :id "txt-1" :delta %})
                                ["a" "b" "c" "d"])]
      (mt/with-dynamic-fn-redefs [metabot.persistence/conversation-title (fn [_] (swap! lookups inc) nil)]
        (is (= lines
               (into [] (#'api/inject-title-events-xf
                         {:status :pending :future title-future}
                         conversation-id)
                     lines)))
        (is (= 1 @lookups))))))

(deftest conversation-title-generation-persists-title-test
  (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :rasta)}]
    (let [generate-title! #(#'conversation-title/generate! conversation-id {:audience :internal} "Show orders by month")
          stored-title    #(t2/select-one-fn :title :model/MetabotConversation :id conversation-id)]
      (mt/with-dynamic-fn-redefs [metabot.ai/call-llm! (constantly {:title "\"Orders by Month!\""})]
        (is (= "Orders by Month" (generate-title!)))
        (is (= "Orders by Month" (stored-title))))
      (mt/with-dynamic-fn-redefs [metabot.ai/call-llm! (constantly {:title "Different title"})]
        (is (nil? (generate-title!)))
        (is (= "Orders by Month" (stored-title)))))))

(deftest conversation-title-generation-skips-existing-title-test
  (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :rasta)
                                                                   :title   "Existing Title"}]
    (mt/with-dynamic-fn-redefs
      [metabot.ai/call-llm! (fn [& _]
                              (throw (ex-info "should not generate" {})))]
      (is (= {:status :ready :title "Existing Title"}
             (conversation-title/ensure-title! conversation-id {:audience :internal} "Show orders by month")))
      (is (= {:status "ready" :title "Existing Title"}
             (conversation-title/title-status conversation-id))))))

(deftest conversation-title-generation-tracks-one-in-flight-job-test
  (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :rasta)}]
    (let [gate       (promise)
          call-count (atom 0)]
      (mt/with-dynamic-fn-redefs
        [metabot.ai/call-llm! (fn [& _]
                                (swap! call-count inc)
                                @gate
                                {:title "Recovered Title"})]
        (let [future-1 (conversation-title/submit! conversation-id {:audience :internal} "Show orders by month")
              future-2 (conversation-title/submit! conversation-id {:audience :internal} "Use a different prompt")]
          (is (some? future-1))
          (is (identical? future-1 future-2))
          (is (= {:status "pending" :title nil}
                 (conversation-title/title-status conversation-id)))
          (deliver gate :continue)
          (is (= "Recovered Title"
                 (.get ^java.util.concurrent.Future future-1
                       5 java.util.concurrent.TimeUnit/SECONDS)))
          (is (= 1 @call-count))
          (is (= {:status "ready" :title "Recovered Title"}
                 (conversation-title/title-status conversation-id))))))))

(defn ^:private sse-event
  "Format an SSE event as a string for a mock LLM server."
  ^String [data]
  (str "data: " (json/encode data) "\n\n"))

(defn- fake-openrouter-handler
  "A fake OpenRouter (Chat Completions) server: an async ring handler that streams SSE text deltas, one every
  10 ms, while `cnt` is positive. It decrements `cnt` after each delta, and stops when its consumer disconnects.

  When it stops with `cnt` still positive, it delivers the remaining `cnt` to the optional `:stopped-early` promise."
  [cnt & {:keys [stopped-early]}]
  (let [chat-id (str "chatcmpl-" (random-uuid))]
    (fn [req respond _raise]
      (respond
       (compojure.response/render
        (sr/streaming-response {:content-type "text/event-stream; charset=utf-8"} [os llm-canceled-chan]
          (try
            (let [write!    (fn [^String s]
                              (.write os (.getBytes s "UTF-8"))
                              (.flush os))
                  canceled? #(some? (a/poll! llm-canceled-chan))]
              ;; First chunk: role assignment (empty content to establish assistant role)
              (write! (sse-event {:id      chat-id
                                  :model   "anthropic/claude-haiku-4-5"
                                  :choices [{:index         0
                                             :delta         {:role "assistant" :content ""}
                                             :finish_reason nil}]}))
              ;; Stream text content chunks slowly, stop early if the consumer disconnects
              (loop []
                (when (and (pos? @cnt) (not (canceled?)))
                  (write! (sse-event {:id      chat-id
                                      :model   "anthropic/claude-haiku-4-5"
                                      :choices [{:index         0
                                                 ;; pad past Jetty's 8 KB buffer so .flush reaches the client mid-stream
                                                 :delta         {:content (str "chunk-" @cnt " " (apply str (repeat 512 \x)))}
                                                 :finish_reason nil}]}))
                  (swap! cnt dec)
                  (Thread/sleep 10)
                  (recur)))
              (when-not (canceled?)
                ;; Finish reason
                (write! (sse-event {:id      chat-id
                                    :model   "anthropic/claude-haiku-4-5"
                                    :choices [{:index         0
                                               :delta         {}
                                               :finish_reason "stop"}]}))
                ;; Usage (separate final chunk, as OpenRouter does)
                (write! (sse-event {:id      chat-id
                                    :model   "anthropic/claude-haiku-4-5"
                                    :choices []
                                    :usage   {:prompt_tokens     10
                                              :completion_tokens 50}}))
                (write! "data: [DONE]\n\n")))
            (catch Exception _e nil)
            ;; A write after the disconnect can throw before `canceled?` turns true. So the `finally` reports the
            ;; early stop, which covers both paths.
            (finally
              (when (and stopped-early (pos? @cnt))
                (deliver stopped-early @cnt)))))
        req)))))

(defn- do-with-closed-agent-stream!
  "Start a native-agent turn against the fake LLM at `llm-url`, read one byte of the response, and close the
  client. Wait up to 3 s for `finalize-assistant-turn!`, then call `f` with `:stored-parts`, `:stored-kwargs`
  (the finalize arguments, nil if it did not run) and the `:conversation-id`."
  [llm-url f]
  (let [stored-parts  (atom nil)
        stored-kwargs (atom nil)]
    (mt/test-helpers-set-global-values!
      (search.tu/with-index-disabled
        ;; the fake LLM server is on localhost, which the network policy refuses on a hosted instance
        (mt/with-temp-env-var-value! [mb-llm-allowed-networks "allow-all"]
          (mt/with-temporary-setting-values [llm.settings/llm-providers [(llm.tu/connection "openrouter" {:base-url llm-url})]
                                             metabot.settings/llm-metabot-provider test-provider]
            (let [real-llm-request self.core/request]
              (with-redefs [scope/resolve-user-permissions               (constantly scope/all-yes-permissions)
                            conversation-title/ensure-title!             (constantly {:status :missing})
                            ;; The fake LLM server gzips whenever the caller accepts it, and clj-http
                            ;; wraps the body in a GZIPInputStream. Closing mid-stream causes ZLIB errors.
                            self.core/request                            (fn [auth req]
                                                                           (real-llm-request auth (assoc req :decompress-body false)))
                            metabot.context/create-context               (fn [ctx & _] ctx)
                            metabot.persistence/finalize-assistant-turn! (fn [_pk parts & kwargs]
                                                                           (reset! stored-parts parts)
                                                                           (reset! stored-kwargs (apply hash-map kwargs)))
                            sr/async-cancellation-poll-interval-ms       5]
                (mt/with-model-cleanup [:model/MetabotMessage
                                        [:model/MetabotConversation :created_at]]
                  (let [conversation-id (str (random-uuid))
                        response (mt/user-real-request-full-response
                                  :rasta :post 202 "metabot/agent-streaming"
                                  {:request-options {:as              :stream
                                                     :decompress-body false}}
                                  {:message         "Test closure"
                                   :context         {}
                                   :conversation_id conversation-id
                                   :state           {}})]
                    (.read ^java.io.InputStream (:body response)) ;; start the handler
                    ;; Close the underlying client, not the body stream: closing the body would
                    ;; make clj-http drain the (now chunked) response to completion, which looks
                    ;; like a normal finish rather than a disconnect. Closing the client aborts
                    ;; the connection, which is what the server's cancel loop detects.
                    (.close ^java.io.Closeable (:http-client response))
                    (u/poll {:thunk       #(deref stored-parts)
                             :done?       some?
                             :interval-ms 10
                             :timeout-ms  3000})
                    (f {:stored-parts    @stored-parts
                        :stored-kwargs   @stored-kwargs
                        :conversation-id conversation-id})))))))))))

(deftest closing-connection-native-agent-test
  (testing "When the client closes a native-agent streaming connection, the
            pipeline tears down and the partial turn is persisted as aborted."
    ;; We set up a fake OpenRouter-compatible (Chat Completions) SSE server that
    ;; streams text-delta events. The Metabase server connects to it via the
    ;; full native-agent pipeline:
    ;;   openrouter-raw → sse-reducible → openrouter->aisdk-chunks-xf → tool-executor-xf
    ;;   → lite-aisdk-xf → agent loop → parts->aisdk-sse-xf → streaming-writer-rf → client
    ;; The test client reads one byte and closes. The streaming-writer-rf's poll
    ;; of `canceled-chan` flips the `canceled?` volatile and returns `reduced`,
    ;; the agent loop unwinds, and `finalize-assistant-turn!` is called from the
    ;; `finally` with `:finished? false`, UPDATEing the placeholder row inserted
    ;; by `start-turn!`.
    (let [cnt (atom 30)]
      (server.tu/with-test-server [llm-url (fake-openrouter-handler cnt)]
        (testing "Closing stream body tears down the pipeline and persists the aborted turn"
          (do-with-closed-agent-stream!
           llm-url
           (fn [{:keys [stored-parts stored-kwargs conversation-id]}]
             (is (some? stored-parts)
                 "finalize-assistant-turn! was called even though the client disconnected")
             (is (false? (:finished? stored-kwargs))
                 "the finalized turn is marked :finished? false — the cancel was detected")
             (is (=? {:prompt-template          "internal_v2.selmer"
                      :prompt-template-hash     #"[0-9a-f]{64}"
                      :custom-instructions-hash nil
                      :tools-hash               #"[0-9a-f]{64}"}
                     (:prompt-fingerprint stored-kwargs))
                 "the aborted turn stores its prompt fingerprint")
             (is (= 2 (count (t2/select :model/MetabotMessage
                                        :conversation_id conversation-id)))
                 "start-turn! inserted exactly user + placeholder; no extra row from finalize"))))))))

(deftest closing-connection-stops-upstream-llm-test
  (testing "When the client closes a native-agent streaming connection during a long LLM stream, Metabase drops
            its connection to the LLM, so the LLM stops sending and the turn finalizes at once"
    ;; Before the workaround for https://github.com/dakrone/clj-http/issues/627, a close of the LLM response body
    ;; read the rest of the chunked stream. The turn then finalized only when the LLM finished (about 20 s here).
    (let [total-chunks  2000
          cnt           (atom total-chunks)
          stopped-early (promise)]
      (server.tu/with-test-server [llm-url (fake-openrouter-handler cnt :stopped-early stopped-early)]
        (do-with-closed-agent-stream!
         llm-url
         (fn [{:keys [stored-parts stored-kwargs]}]
           (is (some? stored-parts)
               "finalize-assistant-turn! ran within 3 s of the disconnect")
           (is (false? (:finished? stored-kwargs))
               "the finalized turn is marked :finished? false")
           (let [remaining (deref stopped-early 2000 nil)]
             (is (some? remaining)
                 "the fake LLM saw the disconnect and stopped before it sent all its chunks")
             (is (< (- total-chunks (or remaining 0)) 300)
                 "the fake LLM saw the disconnect long before it sent all its chunks"))))))))

(deftest turn-longer-than-async-response-timeout-finishes-test
  (testing "A turn that outlasts MB_JETTY_ASYNC_RESPONSE_TIMEOUT streams its finish event and finalizes as finished"
    (let [turn-started (promise)
          release      (promise)
          finished     (promise)
          slow-turn    (reify clojure.lang.IReduceInit
                         (reduce [_ rf init]
                           (deliver turn-started true)
                           (deref release 5000 nil)
                           (reduce rf init [{:type :start :id "msg-1"} {:type :text :text "Done"}])))]
      (mt/with-temp-env-var-value! [mb-jetty-async-response-timeout 100]
        (mt/with-dynamic-fn-redefs
          [agent/run-agent-loop                         (constantly slow-turn)
           metabot.context/create-context               (fn [ctx & _] ctx)
           metabot.self/context-window-tokens           (constantly 1000)
           metabot.persistence/finalize-assistant-turn! (fn [_ _ & {:keys [finished?]}] (deliver finished finished?))]
          (let [handler (bound-fn [req respond _raise]
                          (respond (compojure.response/render
                                    (if (= "/control" (:uri req))
                                      (sr/streaming-response {:content-type "text/plain"} [os _]
                                        (deref release 5000 nil)
                                        (.write os (.getBytes "done" "UTF-8")))
                                      (#'api/native-agent-streaming-request {:profile-id "internal"
                                                                             :message    {:role "user" :content "Hi"}
                                                                             :context    {}}))
                                    req)))]
            (server.tu/with-test-server [url handler]
              (try
                (let [turn (future (:body (server.tu/request url :get "/")))]
                  (is (true? (deref turn-started 5000 ::timed-out)))
                  (is (= "" (:body (server.tu/request url :get "/control")))
                      "the timeout cuts a plain stream that started after the turn")
                  (deliver release true)
                  (let [lines  (->> (deref turn 5000 "")
                                    str/split-lines
                                    (filter #(str/starts-with? % "data: ")))
                        events (->> lines
                                    (remove #(= "data: [DONE]" %))
                                    (mapv #(json/decode+kw (subs % 6))))]
                    (is (= "data: [DONE]" (last lines)))
                    (is (= "finish" (:type (last events))))
                    (is (true? (deref finished 5000 ::timed-out)))))
                (finally
                  (deliver release true))))))))))

(deftest turn-through-real-routes-outlasts-async-response-timeout-test
  (testing "The real route and middleware let a long turn finish and persist the assistant as finished"
    (let [turn-started (promise)
          release      (promise)
          slow-turn    (reify clojure.lang.IReduceInit
                         (reduce [_ rf init]
                           (deliver turn-started true)
                           (deref release 5000 nil)
                           (reduce rf init [{:type :start :id "msg-1"} {:type :text :text "Done"}])))
          real-handler (test.server.handler/test-handler)
          handler      (fn [req respond raise]
                         (if (= "/control" (:uri req))
                           (respond (compojure.response/render
                                     (sr/streaming-response {:content-type "text/plain"} [os _]
                                       (deref release 5000 nil)
                                       (.write os (.getBytes "done" "UTF-8")))
                                     req))
                           (real-handler req respond raise)))]
      (mt/with-temp-env-var-value! [mb-jetty-async-response-timeout 100]
        (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                           metabot.settings/llm-metabot-provider test-provider
                                           metabot.settings/metabot-chat-turn-async-timeout-ms 2000]
          (mt/with-dynamic-fn-redefs [agent/run-agent-loop           (constantly slow-turn)
                                      metabot.context/create-context (fn [ctx & _] ctx)
                                      metabot.self/context-window-tokens (constantly 1000)
                                      conversation-title/ensure-title! (constantly {:status :missing})]
            (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :rasta)}]
              (server.tu/with-test-server [url handler]
                (let [options (client/build-request-map (mt/user->credentials :rasta)
                                                        {:message "Hi" :context {} :conversation_id conversation-id}
                                                        nil)
                      turn    (future (server.tu/request url :post "/api/metabot/agent-streaming" options))]
                  (try
                    (is (true? (deref turn-started 5000 ::timed-out)))
                    (is (= "" (:body (server.tu/request url :get "/control")))
                        "the server timeout has elapsed while the turn is still running")
                    (is (=? {:finished nil}
                            (t2/select-one [:model/MetabotMessage :finished]
                                           :conversation_id conversation-id :role :assistant)))
                    (deliver release true)
                    (let [{:keys [status body]} (deref turn 5000 nil)]
                      (is (= 202 status))
                      (is (str/includes? (or body "") "\"type\":\"finish\""))
                      (is (str/ends-with? (or body "") "data: [DONE]\n\n")))
                    (is (true? (t2/select-one-fn :finished :model/MetabotMessage
                                                 :conversation_id conversation-id :role :assistant)))
                    (finally
                      (deliver release true)
                      (deref turn 5000 nil))))))))))))

(deftest thrown-during-agent-setup-persists-as-errored-test
  (testing "A throwable escaping the agent loop (e.g. permission/setup throw before
            the reducible is constructed) finalizes the placeholder with
            :finished? true + a structured :error payload — distinguishable from
            both a successful turn (error nil) and a client abort (finished false)."
    (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider test-provider]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (let [stored-parts  (atom nil)
              stored-kwargs (atom nil)]
          (mt/with-dynamic-fn-redefs
            [;; Pre-reducible throw: this is the exact escape path the new
             ;; catch covers. The agent loop's own (catch Exception) is
             ;; inside the reify, so a throw from `run-agent-loop` itself
             ;; bypasses it entirely.
             agent/run-agent-loop
             (fn [_opts]
               (throw (ex-info "agent setup exploded"
                               {:status 503 :provider :test})))
             metabot.persistence/finalize-assistant-turn!
             (fn [_pk parts & kwargs]
               (reset! stored-parts parts)
               (reset! stored-kwargs (apply hash-map kwargs)))]
            (mt/with-model-cleanup [:model/MetabotMessage
                                    [:model/MetabotConversation :created_at]]
              (let [response (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                   {:message         "go"
                                                    :context         {}
                                                    :conversation_id (str (random-uuid))
                                                    :state           {}})]
                (u/poll {:thunk       #(deref stored-kwargs)
                         :done?       some?
                         :interval-ms 10
                         :timeout-ms  3000})
                (is (some? @stored-kwargs)
                    "finalize-assistant-turn! is called from the finally even when setup threw")
                (is (true? (:finished? @stored-kwargs))
                    "a thrown turn is :finished? true — `finished=false` is reserved for client aborts")
                (is (nil? (:prompt-fingerprint @stored-kwargs))
                    "a turn that failed before the agent built its prompt has no prompt fingerprint")
                (is (=? {:message #"(?i)agent setup exploded"
                         :type    "clojure.lang.ExceptionInfo"
                         :data    {:status 503 :provider :test}}
                        (:error @stored-kwargs))
                    "the throwable becomes a structured error payload")
                (testing "the failure is streamed to the client as a well-formed AI SDK error tail rather than a silent close"
                  (is (some #(str/includes? % "\"type\":\"error\"")
                            (str/split-lines response)))
                  (is (re-find #"(?i)agent setup exploded" response))
                  (is (str/includes? response "\"finishReason\":\"error\"")
                      "the errored stream is closed with a finish event")
                  (is (re-find #"\"messageMetadata\":\{\"elapsedMs\":\d+\}" response)
                      "that finish event carries the server's elapsed time")
                  (is (some? (:finished-at @stored-kwargs))
                      "the time it counts to goes into the row")
                  (is (str/includes? response "data: [DONE]")
                      "the stream terminates with [DONE]"))))))))))

(deftest metabot-provider-without-api-key-is-configured-test
  (mt/with-premium-features #{:metabase-ai-managed}
    (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider "metabase/anthropic/claude-sonnet-4-6"
                                       llm.settings/llm-proxy-base-url      "https://proxy.example.com"
                                       llm.settings/llm-anthropic-api-key    nil
                                       llm.settings/llm-openai-api-key       nil
                                       llm.settings/llm-openrouter-api-key   nil]
      (is (true? (metabot.settings/llm-metabot-configured?))))))

(deftest endpoints-require-authentication-test
  (testing "Metabot v3 endpoints require authentication"
    (testing "/agent-streaming"
      (is (= "Unauthenticated"
             (mt/client :post 401 "metabot/agent-streaming"
                        {:message "Test"
                         :context {}
                         :conversation_id (str (random-uuid))
                         :state {}}))))
    (testing "/feedback"
      (is (= "Unauthenticated"
             (mt/client :post 401 "metabot/feedback"
                        {:metabot_id 1
                         :message_id "x"
                         :positive   true}))))
    (testing "/source-feedback"
      (is (= "Unauthenticated"
             (mt/client :post 401 "metabot/source-feedback"
                        {:metabot_id  1
                         :message_id  "x"
                         :source_id   1
                         :source_type "table"
                         :positive    true}))))))

(deftest ^:parallel source-feedback-refuses-unsupported-source-type-test
  (testing "POST /metabot/source-feedback refuses a source type other than a table, card or model"
    (is (=? {:errors {:source_type some?}}
            (mt/user-http-request :rasta :post 400 "metabot/source-feedback"
                                  {:message_id  (str (random-uuid))
                                   :source_id   42
                                   :source_type "dashboard"
                                   :positive    true})))))

(deftest source-feedback-returns-no-content-test
  (testing "POST /metabot/source-feedback returns 204 after persisting feedback"
    (let [conversation-id (str (random-uuid))
          external-id     (str (random-uuid))
          user-id         (mt/user->id :rasta)]
      (try
        (t2/insert! :model/MetabotConversation {:id conversation-id :user_id user-id})
        (let [message-id (first (t2/insert-returning-pks!
                                 :model/MetabotMessage
                                 {:conversation_id conversation-id
                                  :role            "assistant"
                                  :profile_id      "gpt-x"
                                  :external_id     external-id
                                  :total_tokens    5
                                  :data            [{:type "text" :text "hi"}]
                                  :data_version    2}))]
          (is (nil? (mt/user-http-request :rasta :post 204 "metabot/source-feedback"
                                          {:metabot_id  1
                                           :message_id  external-id
                                           :source_id   42
                                           :source_type "table"
                                           :positive    true})))
          (is (some? (t2/select-one :model/MetabotSourceFeedback
                                    :message_id  message-id
                                    :user_id     user-id
                                    :source_id   42
                                    :source_type "table"))))
        (finally
          (t2/delete! :model/MetabotSourceFeedback :user_id user-id :source_id 42 :source_type "table")
          (t2/delete! :model/MetabotMessage :conversation_id conversation-id)
          (t2/delete! :model/MetabotConversation :id conversation-id))))))

(deftest metabot-enabled-setting-test
  (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                     metabot.settings/llm-metabot-provider test-provider]
    (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
      (let [base-request {:message         "Test"
                          :context         {}
                          :conversation_id (str (random-uuid))
                          :state           {}}]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                            (mut/mock-llm-response
                                                             [{:type :start :id "msg-1"}
                                                              {:type :text :text "Hello"}
                                                              {:type  :usage       :usage {:promptTokens 1 :completionTokens 1}
                                                               :model "test-model" :id    "msg-1"}]))]
          (testing "Regular metabot is blocked when metabot-enabled is false"
            (mt/with-temporary-setting-values [metabot-enabled? false]
              (mt/with-model-cleanup [:model/MetabotMessage
                                      [:model/MetabotConversation :created_at]]
                (mt/user-http-request :rasta :post 403 "metabot/agent-streaming"
                                      base-request))))
          (testing "Regular metabot works when metabot-enabled is true"
            (mt/with-temporary-setting-values [metabot-enabled? true]
              (mt/with-model-cleanup [:model/MetabotMessage
                                      [:model/MetabotConversation :created_at]]
                (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                      (assoc base-request :conversation_id (str (random-uuid)))))))
          (testing "Embedded metabot is blocked when embedded-metabot-enabled? is false"
            (mt/with-temporary-setting-values [embedded-metabot-enabled? false]
              (mt/with-model-cleanup [:model/MetabotMessage
                                      [:model/MetabotConversation :created_at]]
                (mt/user-http-request :rasta :post 403 "metabot/agent-streaming"
                                      (assoc base-request
                                             :metabot_id metabot.config/embedded-metabot-id
                                             :conversation_id (str (random-uuid)))))))
          (testing "Embedded metabot works when embedded-metabot-enabled? is true"
            (mt/with-temporary-setting-values [embedded-metabot-enabled? true]
              (mt/with-model-cleanup [:model/MetabotMessage
                                      [:model/MetabotConversation :created_at]]
                (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                      (assoc base-request
                                             :metabot_id metabot.config/embedded-metabot-id
                                             :conversation_id (str (random-uuid)))))))
          (testing "Regular metabot still works when only embedded is disabled"
            (mt/with-temporary-setting-values [metabot-enabled?          true
                                               embedded-metabot-enabled? false]
              (mt/with-model-cleanup [:model/MetabotMessage
                                      [:model/MetabotConversation :created_at]]
                (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                      (assoc base-request :conversation_id (str (random-uuid)))))))
          (testing "Embedded metabot still works when only regular is disabled"
            (mt/with-temporary-setting-values [metabot-enabled?          false
                                               embedded-metabot-enabled? true]
              (mt/with-model-cleanup [:model/MetabotMessage
                                      [:model/MetabotConversation :created_at]]
                (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                      (assoc base-request
                                             :metabot_id metabot.config/embedded-metabot-id
                                             :conversation_id (str (random-uuid))))))))))))

(defn- streamed-start-event
  "Parse a raw agent-streaming SSE response body and return the `start` event."
  [response]
  (->> (str/split-lines response)
       (filter #(str/starts-with? % "data: "))
       (remove #(= "data: [DONE]" %))
       (map #(json/decode+kw (subs % 6)))
       (u/seek #(= "start" (:type %)))))

(defn- streamed-message-id
  [response]
  (:messageId (streamed-start-event response)))

(defn- streamed-user-message-id
  [response]
  (get-in (streamed-start-event response) [:messageMetadata :userMessageId]))

(def ^:private error-mock-parts
  [{:type :start :id "msg-1"}
   {:type :error :error {:message "boom"}}])

(defn- with-mock-streaming-provider!
  "Runs `thunk` with the LLM provider mocked. Each provider call consumes the next
  parts vector from `responses`, falling back to `mut/default-streaming-parts` once exhausted."
  ([thunk] (with-mock-streaming-provider! [] thunk))
  ([responses thunk]
   (mut/do-with-mock-streaming-provider! responses (fn [_sent] (thunk)))))

(deftest agent-streaming-rejects-unknown-profile-test
  (testing "agent-streaming rejects an unregistered profile, and an eval-only one where evals don't run, before starting a turn"
    (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider test-provider]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (doseq [profile-id ["no_such_profile" "internal-sql"]]
          (testing profile-id
            (let [title-calls     (atom 0)
                  llm-calls       (atom 0)
                  conversation-id (str (random-uuid))]
              (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (swap! llm-calls inc) (mut/mock-llm-response []))
                                          conversation-title/ensure-title! (fn [& _] (swap! title-calls inc) {:status :ready :title "x"})]
                (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
                  (is (=? #"Unknown profile.*"
                          (mt/user-http-request :rasta :post 400 "metabot/agent-streaming"
                                                {:message         "hello"
                                                 :context         {}
                                                 :conversation_id conversation-id
                                                 :state           {}
                                                 :profile_id      profile-id})))
                  (testing "nothing was persisted and no LLM call was made"
                    (is (nil? (t2/select-one :model/MetabotConversation :id conversation-id)))
                    (is (empty? (t2/select :model/MetabotMessage :conversation_id conversation-id)))
                    (is (zero? @title-calls))
                    (is (zero? @llm-calls))))))))))))

(deftest agent-streaming-rejects-stale-parent-message-id-test
  (testing "agent-streaming accepts nil/matching parent_message_id, rejects one that no longer matches the leaf"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    {:message         "first"
                                                     :context         {}
                                                     :conversation_id conversation-id
                                                     :state           {}})
              stale-id        (streamed-message-id first-response)]
          (is (string? stale-id))
          (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                {:message            "second"
                                 :context            {}
                                 :conversation_id    conversation-id
                                 :state              {}
                                 :parent_message_id  stale-id})
          (mt/user-http-request :rasta :post 409 "metabot/agent-streaming"
                                {:message            "third"
                                 :context            {}
                                 :conversation_id    conversation-id
                                 :state              {}
                                 :parent_message_id  stale-id}))))))

(deftest agent-streaming-rejects-missing-parent-message-id-for-existing-conversation-test
  (testing "agent-streaming rejects an omitted parent_message_id once the conversation already has a leaf"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))]
          (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                {:message         "first"
                                 :context         {}
                                 :conversation_id conversation-id
                                 :state           {}})
          (mt/user-http-request :rasta :post 409 "metabot/agent-streaming"
                                {:message         "second"
                                 :context         {}
                                 :conversation_id conversation-id
                                 :state           {}}))))))

(defn- agent-request
  [conversation-id message & {:as extra}]
  (merge {:message         message
          :context         {}
          :conversation_id conversation-id
          :state           {}}
         extra))

(defn- conversation-rows
  [conversation-id]
  (t2/select [:model/MetabotMessage :id :external_id :role :deleted_at :deleted_by_user_id]
             :conversation_id conversation-id
             {:order-by [[:created_at :asc] [:id :asc]]}))

(deftest agent-streaming-start-event-carries-user-message-id-test
  (testing "the start event's messageMetadata.userMessageId is the persisted user row's external_id"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              response        (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    (agent-request conversation-id "hello"))
              user-message-id (streamed-user-message-id response)]
          (is (string? user-message-id))
          (is (= user-message-id
                 (t2/select-one-fn :external_id :model/MetabotMessage
                                   :conversation_id conversation-id :role "user"))))))))

(deftest agent-streaming-honors-client-minted-message-ids-test
  (testing "rows persist under client-sent ids, the start event echoes them, and a retry honors its fresh assistant id"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              user-id         (str (random-uuid))
              assistant-id    (str (random-uuid))
              response        (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    (agent-request conversation-id "first"
                                                                   :user_message_id user-id
                                                                   :assistant_message_id assistant-id))]
          (is (= assistant-id (streamed-message-id response)))
          (is (= user-id (streamed-user-message-id response)))
          (is (= {:user user-id :assistant assistant-id}
                 (t2/select-fn->fn :role :external_id :model/MetabotMessage
                                   :conversation_id conversation-id)))
          (let [retry-assistant-id (str (random-uuid))]
            (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                  (agent-request conversation-id "first"
                                                 :retry_message_id user-id
                                                 :assistant_message_id retry-assistant-id))
            (is (= retry-assistant-id
                   (metabot.persistence/leaf-external-id conversation-id)))))))))

(deftest agent-streaming-rejects-taken-client-minted-id-test
  (testing "a client-sent id colliding with an existing message 409s"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    (agent-request conversation-id "first"))
              parent-id       (streamed-message-id first-response)]
          (mt/user-http-request :rasta :post 409 "metabot/agent-streaming"
                                (agent-request conversation-id "second"
                                               :parent_message_id parent-id
                                               :assistant_message_id parent-id)))))))

(deftest agent-streaming-rejects-malformed-client-minted-id-test
  (testing "a non-uuid client-sent id fails request validation"
    (mt/user-http-request :rasta :post 400 "metabot/agent-streaming"
                          (agent-request (str (random-uuid)) "first"
                                         :assistant_message_id "not-a-uuid"))))

(deftest agent-streaming-accepts-question-without-data-source-test
  (testing "a new question with no data source picked yet still gets an answer (#75195)"
    (with-mock-streaming-provider!
      (fn []
        (let [draft    {:database nil :type "query" :query {:source-table nil}}
              response (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                             (agent-request (str (random-uuid)) "Show me all orders"
                                                            :context {:user_is_viewing [{:type "adhoc" :query draft}]}))]
          (is (str/includes? response "\"delta\":\"hi\"")))))))

(deftest agent-streaming-replaces-trailing-failed-turn-test
  (testing "a resubmit whose parent points before a mid-stream-errored turn replaces the failed pair"
    (with-mock-streaming-provider!
      [mut/default-streaming-parts error-mock-parts mut/default-streaming-parts]
      (fn []
        (let [conversation-id (str (random-uuid))
              first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    (agent-request conversation-id "first"))
              parent-1        (streamed-message-id first-response)]
          (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                (agent-request conversation-id "second (fails)"
                                               :parent_message_id parent-1))
          (let [third-response (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                     (agent-request conversation-id "third"
                                                                    :parent_message_id parent-1))
                rows           (conversation-rows conversation-id)
                deleted        (filter :deleted_at rows)
                live           (remove :deleted_at rows)]
            (is (= [:user :assistant] (map :role deleted))
                "the failed turn's user + assistant rows are soft-deleted")
            (is (= #{(mt/user->id :rasta)} (into #{} (map :deleted_by_user_id) deleted)))
            (is (= [:user :assistant :user :assistant] (map :role live)))
            (is (= (streamed-message-id third-response)
                   (metabot.persistence/leaf-external-id conversation-id)))))))))

(deftest agent-streaming-replaces-trailing-aborted-turn-test
  (testing "resubmit whose parent points before an aborted turn replaces the aborted pair"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    (agent-request conversation-id "first"))
              parent-1        (streamed-message-id first-response)]
          (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                (agent-request conversation-id "second (aborted)"
                                               :parent_message_id parent-1))
          (t2/update! :model/MetabotMessage
                      :id (:id (last (filter #(= :assistant (:role %)) (conversation-rows conversation-id))))
                      {:finished false})
          (let [third-response (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                     (agent-request conversation-id "third"
                                                                    :parent_message_id parent-1))
                rows           (conversation-rows conversation-id)]
            (is (= [:user :assistant] (map :role (filter :deleted_at rows))))
            (is (= [:user :assistant :user :assistant] (map :role (remove :deleted_at rows))))
            (is (= (streamed-message-id third-response)
                   (metabot.persistence/leaf-external-id conversation-id)))))))))

(deftest agent-streaming-keeps-in-flight-turn-test
  (testing "resubmit whose parent points before still-streaming turn is rejected"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    (agent-request conversation-id "first"))
              parent-1        (streamed-message-id first-response)]
          (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                (agent-request conversation-id "second (in flight)"
                                               :parent_message_id parent-1))
          (is (= 1 (t2/update! :model/MetabotMessage
                               :id (:id (last (filter #(= :assistant (:role %)) (conversation-rows conversation-id))))
                               {:finished nil})))
          (mt/user-http-request :rasta :post 409 "metabot/agent-streaming"
                                (agent-request conversation-id "third"
                                               :parent_message_id parent-1))
          (is (empty? (filter :deleted_at (conversation-rows conversation-id)))))))))

(deftest agent-streaming-retry-test
  (testing "retry_message_id regenerates the response without inserting a new user row"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    (agent-request conversation-id "hello"))
              user-ext-id     (streamed-user-message-id first-response)
              retry-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    (agent-request conversation-id "hello"
                                                                   :retry_message_id user-ext-id))
              rows            (conversation-rows conversation-id)]
          (is (= 1 (count (remove :deleted_at (filter #(= :user (:role %)) rows))))
              "retry records no new user row")
          (is (= [:assistant] (map :role (filter :deleted_at rows)))
              "only the superseded response is soft-deleted")
          (is (= (streamed-message-id retry-response)
                 (metabot.persistence/leaf-external-id conversation-id)))
          (testing "the same prompt can be retried again"
            (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                  (agent-request conversation-id "hello"
                                                 :retry_message_id user-ext-id))
            (let [rows (conversation-rows conversation-id)]
              (is (= 1 (count (remove :deleted_at (filter #(= :user (:role %)) rows)))))
              (is (= 2 (count (filter :deleted_at rows)))))))))))

(deftest agent-streaming-rejects-non-user-retry-id-test
  (testing "retry_message_id pointing at an assistant (non-user) message 409s"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                    (agent-request conversation-id "hello"))
              assistant-ext   (streamed-message-id first-response)]
          (mt/user-http-request :rasta :post 409 "metabot/agent-streaming"
                                (agent-request conversation-id "hello"
                                               :retry_message_id assistant-ext)))))))

(deftest agent-streaming-serializes-concurrent-retries-test
  (testing "two concurrent retries of the same prompt leave exactly one live reply"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              user-ext-id     (streamed-user-message-id
                               (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                     (agent-request conversation-id "hello")))
              start           (java.util.concurrent.CountDownLatch. 1)
              retry!          (fn []
                                (.await start)
                                (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                      (agent-request conversation-id "hello"
                                                                     :retry_message_id user-ext-id)))
              f1              (future (retry!))
              f2              (future (retry!))]
          (.countDown start)
          @f1
          @f2
          (is (= 1 (->> (conversation-rows conversation-id)
                        (filter #(and (= :assistant (:role %)) (nil? (:deleted_at %))))
                        count))
              "the conversation lock serializes the retries, so exactly one live reply survives"))))))

(defn- input-messages
  "The `[role text]` of each message-shaped part in an LLM request's `:input`,
  in order — skips tool and preload parts. Lets a test assert the exact
  reconstructed turn sequence (roles, order, content) rather than substrings."
  [request]
  (keep (fn [part]
          (cond
            (:role part)           [(:role part) (:content part)]
            (= :text (:type part)) [:assistant (:text part)]))
        (:input request)))

(defn- with-captured-llm-requests!
  "Runs `thunk` with the provider mocked, appending each provider-call opts map
  to `requests` and replying with `reply-text`."
  [requests reply-text thunk]
  (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                     metabot.settings/llm-metabot-provider test-provider]
    (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
      (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                  (fn [opts]
                                    (swap! requests conj opts)
                                    (mut/mock-llm-response
                                     [{:type :start :id "msg-1"}
                                      {:type :text :text reply-text}
                                      {:type  :usage :usage {:promptTokens 1 :completionTokens 1}
                                       :model "test-model" :id "msg-1"}]))
                                  conversation-title/submit! (constantly nil)]
        (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
          (thunk))))))

(deftest agent-streaming-reconstructs-prior-turn-for-the-llm-test
  (testing "a follow-up turn reconstructs the prior prompt + reply from the DB and sends them to the LLM"
    (let [requests (atom [])]
      (with-captured-llm-requests!
        requests "prior-assistant-reply"
        (fn []
          (let [conversation-id (str (random-uuid))
                first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                      (agent-request conversation-id "prior-user-prompt"))
                parent-id       (streamed-message-id first-response)]
            (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                  (agent-request conversation-id "follow-up-prompt"
                                                 :parent_message_id parent-id))
            (let [[sent-prompt] (input-messages (first @requests))
                  msgs          (input-messages (last @requests))]
              (is (= 2 (count @requests)))
              (is (=? [:user #"(?s)<context>.*</context>\nprior-user-prompt"] sent-prompt))
              (is (= [sent-prompt
                      [:assistant "prior-assistant-reply"]]
                     (take 2 msgs))
                  "prior turn replayed with the right roles, order, and content, the prompt as it was sent")
              (is (= 3 (count msgs))
                  "exactly prior user + prior assistant + new prompt — no duplicated turns")
              (is (= :user (first (nth msgs 2))))
              (is (str/includes? (second (nth msgs 2)) "follow-up-prompt")
                  "the new prompt is the final user message"))))))))

(deftest agent-streaming-retries-missing-title-on-follow-up-test
  (testing "a follow-up turn still attempts title generation from the first stored user prompt when the DB title is missing"
    (let [title-requests (atom [])]
      (with-mock-streaming-provider!
        (fn []
          (mt/with-dynamic-fn-redefs
            [conversation-title/ensure-title! (fn [& args]
                                                (swap! title-requests conj args)
                                                {:status :missing})]
            (let [conversation-id (str (random-uuid))
                  first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                        (agent-request conversation-id "first prompt"))
                  parent-id       (streamed-message-id first-response)]
              (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                    (agent-request conversation-id "follow-up prompt"
                                                   :parent_message_id parent-id))
              (is (= [[conversation-id "first prompt"]
                      [conversation-id "first prompt"]]
                     (mapv (fn [[conversation-id _audience message]]
                             [conversation-id message])
                           @title-requests))))))))))

(deftest agent-streaming-retry-excludes-superseded-reply-from-llm-test
  (testing "after a retry the regenerated call does not replay the superseded reply"
    (let [requests (atom [])]
      (with-captured-llm-requests!
        requests "superseded-reply"
        (fn []
          (let [conversation-id (str (random-uuid))
                first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                      (agent-request conversation-id "the-question"))
                user-ext-id     (streamed-user-message-id first-response)]
            (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                  (agent-request conversation-id "the-question"
                                                 :retry_message_id user-ext-id))
            (let [msgs (input-messages (last @requests))]
              (is (= 2 (count @requests)))
              (is (= 1 (count msgs))
                  "only the retried prompt is sent — the superseded reply is not replayed")
              (is (= :user (first (first msgs))))
              (is (str/includes? (second (first msgs)) "the-question")
                  "the retried prompt is still sent")
              (is (not-any? (fn [[_ text]] (str/includes? (str text) "superseded-reply")) msgs)
                  "the superseded reply is excluded from the reconstructed history"))))))))

(deftest agent-streaming-reconstructs-state-from-db-test
  (testing "the loop is seeded from DB-reconstructed state — no client echo — and a retry rewinds it"
    (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                       metabot.settings/llm-metabot-provider test-provider]
      (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
        (let [seeded-states (atom [])
              turn-states   (atom [{:queries {"q_1" {:database 1}} :todos [{:id "a" :status "pending"}]}
                                   {:queries {"q_1" {:database 1} "q_2" {:database 2}} :todos [{:id "b" :status "done"}]}
                                   nil])]
          (mt/with-dynamic-fn-redefs
            [agent/run-agent-loop
             (fn [{:keys [state memory-atom]}]
               (swap! seeded-states conj state)
               (let [[turn-state] @turn-states]
                 (swap! turn-states subvec 1)
                 ;; mirror the real loop: populate the caller's atom so
                 ;; finalize can persist this turn's state
                 (some-> memory-atom
                         (reset! {:turn-state (or turn-state {})}))
                 (cond-> [{:type :start :id "msg-1"}
                          {:type :text :text "ok"}]
                   turn-state (conj {:type :data :data-type "state" :data turn-state}))))]
            (mt/with-model-cleanup [:model/MetabotMessage [:model/MetabotConversation :created_at]]
              (let [conversation-id (str (random-uuid))
                    turn-1-state    {:queries {"q_1" {:database 1}} :todos [{:id "a" :status "pending"}]}
                    first-response  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                          {:message         "make a query"
                                                           :context         {}
                                                           :conversation_id conversation-id})
                    parent-id       (streamed-message-id first-response)
                    user-ext-id     (streamed-user-message-id first-response)
                    second-response (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                          {:message           "another"
                                                           :context           {}
                                                           :conversation_id   conversation-id
                                                           :parent_message_id parent-id})
                    second-user-id  (streamed-user-message-id second-response)]
                (is (string? user-ext-id))
                (is (= {} (first @seeded-states))
                    "a new conversation seeds the loop with empty state")
                (is (= turn-1-state (second @seeded-states))
                    "the follow-up turn is seeded from the DB partial, normalized — no client echo")
                (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                      {:message          "another"
                                       :context          {}
                                       :conversation_id  conversation-id
                                       :retry_message_id second-user-id})
                (is (= turn-1-state (nth @seeded-states 2))
                    "retrying the last prompt rewinds state to before its superseded reply")
                (is (= turn-1-state (metabot.persistence/conversation-state
                                     (metabot.persistence/live-messages conversation-id)))
                    "reconstruction excludes the soft-deleted turn's state")))))))))

(deftest extract-usage-test
  (testing "takes last cumulative usage per model"
    (is (= {"gpt-4" {:prompt 250 :completion 50}}
           (metabot.persistence/extract-usage
            [{:type :text :text "hi"}
             {:type :usage :usage {:promptTokens 100 :completionTokens 20} :model "gpt-4"}
             {:type :tool-input :id "t1"}
             ;; second usage is cumulative (subsumes first)
             {:type :usage :usage {:promptTokens 250 :completionTokens 50} :model "gpt-4"}]))))
  (testing "handles multiple models independently"
    (is (= {"model-a" {:prompt 100 :completion 20}
            "model-b" {:prompt 200 :completion 40}}
           (metabot.persistence/extract-usage
            [{:type :usage :usage {:promptTokens 100 :completionTokens 20} :model "model-a"}
             {:type :usage :usage {:promptTokens 200 :completionTokens 40} :model "model-b"}]))))
  (testing "returns empty map when no usage parts"
    (is (= {} (metabot.persistence/extract-usage [{:type :text :text "hi"}]))))
  (testing "missing model defaults to unknown"
    (is (= {"unknown" {:prompt 50 :completion 10}}
           (metabot.persistence/extract-usage
            [{:type :usage :usage {:promptTokens 50 :completionTokens 10}}])))))

(defn- start-and-finalize-with-provider!
  "Helper: run start-turn! + finalize-assistant-turn! under `provider`, return the
  finalized assistant row."
  [provider]
  (binding [mb.api/*current-user-id* (mt/user->id :crowberto)]
    (let [conv-id (str (random-uuid))]
      (try
        (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                           metabot.settings/llm-metabot-provider provider]
          (let [{:keys [assistant-msg-id]} (metabot.persistence/start-turn!
                                            conv-id "internal"
                                            {:role "user" :content "hi"})]
            (metabot.persistence/finalize-assistant-turn!
             assistant-msg-id
             [{:type :start :id "msg-1"}
              {:type :text :text "Hello"}
              ;; SSE usage parts carry bare model names (from provider API response)
              {:type :usage :model "claude-sonnet-4-6" :usage {:promptTokens 100 :completionTokens 50}}
              {:type :data :data-type "state" :data {:step 1}}
              {:type :finish}])
            (t2/select-one :model/MetabotMessage :id assistant-msg-id)))
        (finally
          (t2/delete! :model/MetabotMessage :conversation_id conv-id)
          (t2/delete! :model/MetabotConversation :id conv-id))))))

(deftest start-turn-ai-proxy-test
  (testing "metabase/ provider prefix sets ai_proxied true and stores bare model names"
    (let [msg (start-and-finalize-with-provider! "metabase/anthropic/claude-sonnet-4-6")]
      (is (true? (:ai_proxied msg)))
      (is (= {"claude-sonnet-4-6" {:prompt 100 :completion 50}}
             (:usage msg))
          "usage keys should be bare model names, not metabase/anthropic/...")))
  (testing "BYOK provider (no metabase/ prefix) sets ai_proxied false"
    (let [msg (start-and-finalize-with-provider! "anthropic/claude-sonnet-4-6")]
      (is (false? (:ai_proxied msg)))
      (is (= {"claude-sonnet-4-6" {:prompt 100 :completion 50}}
             (:usage msg))))))

(deftest finalize-assistant-turn-data-part-filtering-test
  (testing "persistable data parts land in MetabotMessage.data; the turn-state lands on the row and is excluded from data"
    (binding [mb.api/*current-user-id* (mt/user->id :crowberto)]
      (let [conv-id (str (random-uuid))]
        (try
          (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                             metabot.settings/llm-metabot-provider "anthropic/claude-sonnet-4-6"]
            (let [{:keys [assistant-msg-id]} (metabot.persistence/start-turn!
                                              conv-id "internal"
                                              {:role "user" :content "hi"})]
              (metabot.persistence/finalize-assistant-turn!
               assistant-msg-id
               [{:type :start :id "msg-1"}
                {:type :text :text "Hi"}
                {:type :data :data-type "generated_entity" :version 1 :data {:type "card" :id "c1" :title "Q" :query {:id "q1" :query {}}}}
                {:type :data :data-type "todo_list" :version 1 :data [{:id "1" :content "x" :status "pending" :priority "low"}]}
                {:type :data :data-type "code_edit" :version 1 :data {:buffer_id "b" :value "v"}}
                {:type :data :data-type "transform_suggestion" :version 1 :data {}}
                {:type :data :data-type "adhoc_viz" :version 1 :data {:query {} :link "/q"}}
                {:type :data :data-type "static_viz" :version 1 :data {:entity_id 1}}
                {:type :data :data-type "state" :data {:todos [{:id "1"}]}}
                {:type :usage :model "claude-sonnet-4-6" :usage {:promptTokens 1 :completionTokens 1}}
                {:type :finish}]
               :turn-state {:todos [{:id "1"}]})
              (let [msg        (t2/select-one :model/MetabotMessage :id assistant-msg-id)
                    part-types (into #{} (map :type) (:data msg))
                    data-types (into #{}
                                     (keep #(when (str/starts-with? % "data-") (subs % 5)))
                                     part-types)]
                (is (= #{"generated_entity" "todo_list" "code_edit" "transform_suggestion" "adhoc_viz" "static_viz"}
                       data-types)
                    "all persistable data parts (not state) should be in :data")
                (is (contains? part-types "text")
                    "text parts survive")
                (is (not-any? part-types #{"start" "usage" "finish"})
                    "stream metadata is dropped")
                (is (= {:todos [{:id "1"}]} (:state msg))
                    "the turn's partial state lands on the message row"))))
          (finally
            (t2/delete! :model/MetabotMessage :conversation_id conv-id)
            (t2/delete! :model/MetabotConversation :id conv-id)))))))

(deftest parts->storable-content-tool-output-trimming-test
  (testing "drops transient result keys and structured-output fields outside the persisted subset"
    (is (= [{:type         "tool-search"
             :toolCallId   "call-1"
             :state        "output-available"
             :input        {:q "x"}
             :output       {:output "<result>XML</result>"}}]
           (metabot.persistence/parts->storable-content
            [{:type :tool-input :id "call-1" :function "search" :arguments {:q "x"}}
             {:type   :tool-output
              :id     "call-1"
              :result {:output            "<result>XML</result>"
                       :resources         [{:id 1 :name "Orders" :columns [{:field_values [1 2 3]}]}]
                       :structured-output {:result-type :search :data [{:id 1}]}
                       :data-parts        [{:type :data :data-type "generated_entity"}]}}])))))

(deftest parts->storable-content-structured-output-subset-test
  (testing "keeps the query-related subset of structured output, canonicalized to :structured_output"
    (let [query-map {:database 1 :type :native :native {:query "SELECT 1"}}]
      (is (= [{:type         "tool-create_sql_query"
               :toolCallId   "call-sql"
               :state        "output-available"
               :input        {}
               :output       {:output            "<result>...</result>"
                              :structured_output {:query-id      "qid-1"
                                                  :query-content "SELECT 1"
                                                  :query         query-map
                                                  :database      1}}}]
             (metabot.persistence/parts->storable-content
              [{:type :tool-input :id "call-sql" :function "create_sql_query" :arguments {}}
               {:type   :tool-output
                :id     "call-sql"
                :result {:output            "<result>...</result>"
                         :structured-output {:query-id      "qid-1"
                                             :query-content "SELECT 1"
                                             :query         query-map
                                             :database      1
                                             :resources     [{:field_values [1 2 3]}]
                                             :reactions     [:noop]}
                         :data-parts        [{:type :data}]}}]))))))

(deftest parts->storable-content-snake-alias-test
  (testing "reads the snake-case :structured_output alias when present"
    (is (= [{:type         "tool-search"
             :toolCallId   "call-snake"
             :state        "output-available"
             :input        {}
             :output       {:output            "<result>...</result>"
                            :structured_output {:query-id "qid-2" :query-content "SELECT 2"}}}]
           (metabot.persistence/parts->storable-content
            [{:type :tool-input :id "call-snake" :function "search" :arguments {}}
             {:type   :tool-output
              :id     "call-snake"
              :result {:output            "<result>...</result>"
                       :structured_output {:query-id      "qid-2"
                                           :query-content "SELECT 2"
                                           :extra-bloat   [1 2 3]}}}])))))

(deftest parts->storable-content-empty-result-test
  (testing "result with no :output key and no query-related structured output stores an empty map"
    (is (= [{:type         "tool-search"
             :toolCallId   "call-2"
             :state        "output-available"
             :input        {}
             :output       {}}]
           (metabot.persistence/parts->storable-content
            [{:type :tool-input :id "call-2" :function "search" :arguments {}}
             {:type   :tool-output
              :id     "call-2"
              :result {:structured-output {:some "data"}}}])))))

(defn- legacy-query
  "A legacy inner-query-style map suitable for [[upgrade-viewing-queries]]."
  []
  {:database (mt/id)
   :query    {:source-table (mt/id :orders)}
   :type     :query})

(defn- upgrade-viewing-queries
  "Decodes `items` the way the `/agent-streaming` endpoint does, then runs [[api/upgrade-viewing-queries]] on them."
  [items]
  (#'api/upgrade-viewing-queries (lib/normalize [:vector metabot.context/ViewingItemSchema] items)))

(deftest upgrade-viewing-queries-upgradable-types-test
  (doseq [item-type ["adhoc" "question" "metric" "model"]]
    (testing (str "upgrades query for type=" item-type)
      (let [result (upgrade-viewing-queries [{:type item-type :query (legacy-query)}])
            q      (:query (first result))]
        (is (= :mbql/query (:lib/type q)))
        (is (= (mt/id) (:database q)))))))

(deftest upgrade-viewing-queries-chart-configs-test
  (let [lq     (legacy-query)
        item   {:type          "adhoc"
                :query         lq
                :chart_configs [{:query lq}
                                {:query lq}]}
        result (first (upgrade-viewing-queries [item]))]
    (is (= :mbql/query (:lib/type (:query result))))
    (is (every? #(= :mbql/query (:lib/type (:query %)))
                (:chart_configs result)))))

(deftest upgrade-viewing-queries-missing-keys-test
  (testing "items without :query are unchanged"
    (let [item {:type "adhoc"}]
      (is (= [item] (upgrade-viewing-queries [item])))))
  (testing "items without :chart_configs keep no chart_configs"
    (let [result (first (upgrade-viewing-queries [{:type "question" :query (legacy-query)}]))]
      (is (nil? (:chart_configs result))))))

(deftest ^:parallel upgrade-viewing-queries-keeps-lib-uuids-test
  (testing "an MBQL 5 query keeps its :lib/uuids through the request decoder, so a ref to its aggregation still resolves (BOT-2410)"
    (let [q        (let [q (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                               (lib/aggregate (lib/count)))]
                     (lib/order-by q (lib/aggregation-ref q 0) :desc))
          agg-uuid (-> q :stages first :aggregation first second :lib/uuid)
          ;; the query as the frontend sends it: serialized, after a JSON round trip
          sent     (-> q lib/prepare-for-serialization json/encode json/decode+kw)
          body     (api.macros/decode-and-validate-params
                    :body
                    [:map [:context ::metabot.context/context]]
                    {:context {:user_is_viewing [{:type "adhoc" :query sent}]}})
          [item]   (#'api/upgrade-viewing-queries (get-in body [:context :user_is_viewing]))
          stage    (-> item :query :stages first)]
      (is (= agg-uuid (-> stage :aggregation first second :lib/uuid)))
      (is (= agg-uuid (-> stage :order-by first (nth 2) (nth 2))))
      (is (mr/validate :metabase.lib.schema/query (:query item))))))

(deftest upgrade-viewing-queries-mixed-items-test
  (let [lq (legacy-query)
        items [{:type "adhoc" :query lq}
               {:type "dashboard"}
               {:type "model" :query lq :chart_configs [{:query lq}]}]
        result (upgrade-viewing-queries items)]
    (is (=? [{:query {:lib/type :mbql/query}}
             {}
             {:query {:lib/type :mbql/query}
              :chart_configs [{:query {:lib/type :mbql/query}}]}]
            result))))

(deftest upgrade-viewing-queries-idempotence-test
  (let [mp meta/metadata-provider
        q (lib/query mp (lib.metadata/table mp (meta/id :orders)))
        items [{:type "adhoc" :query q}
               {:type "dashboard"}
               {:type "model" :query q :chart_configs [{:query q}]}]
        result (upgrade-viewing-queries items)]
    (is (=? [{:type "adhoc" :query q}
             {:type "dashboard"}
             {:type "model" :query q :chart_configs [{:query q}]}]
            result))))

(deftest ^:parallel upgrade-viewing-queries-native-test
  (testing "Native queries are properly adjusted"
    (let [mp (mt/metadata-provider)
          native (lib/native-query mp "select * from orders")
          ;; legacy MBQL, written by hand: this test is about upgrading it
          legacy {:database (mt/id), :type :native, :native {:query "select * from orders"}}
          items  [{:type "adhoc" :query legacy}
                  {:type "dashboard"}
                  {:type "model" :query legacy :chart_configs [{:query legacy}]}]
          result (upgrade-viewing-queries items)]
      (is (=? [{:type "adhoc" :query native}
               {:type "dashboard"}
               {:type "model" :query native :chart_configs [{:query native}]}]
              result)))))

(deftest streaming-request-metabot-test
  (testing "streaming requests include the resolved Metabot"
    (let [captured-args (atom nil)
          test-metabot-id metabot.config/embedded-metabot-id]
      (mt/with-model-cleanup [:model/MetabotMessage
                              [:model/MetabotConversation :created_at]]
        (mt/with-dynamic-fn-redefs [metabot.config/check-metabot-enabled! (constantly nil)
                                    api/check-conversation-access!        (constantly nil)
                                    metabot.persistence/leaf-external-id  (constantly nil)
                                    metabot.persistence/live-messages     (constantly [])
                                    metabot.persistence/history           (constantly [])
                                    metabot.persistence/start-turn!       (fn [& _]
                                                                            {:assistant-msg-id 1
                                                                             :assistant-external-id "ext-id"})
                                    conversation-title/ensure-title!      (constantly {:status :missing})
                                    api/native-agent-streaming-request    (fn [args]
                                                                            (reset! captured-args args)
                                                                            ;; Return a minimal streaming response
                                                                            nil)]
          (api/streaming-request {:metabot_id      test-metabot-id
                                  :profile_id      nil
                                  :message         "test message"
                                  :context         {}
                                  :conversation_id (str (random-uuid))
                                  :state           {}
                                  :debug           false}
                                 {:origin nil :referer nil :user-agent nil :ip-address nil})
          (is (= (t2/select-one :model/Metabot :entity_id test-metabot-id)
                 (:metabot @captured-args))))))))

(deftest streaming-request-ip-address-test
  (mt/with-model-cleanup [:model/MetabotMessage
                          [:model/MetabotConversation :created_at]]
    (let [request-body (fn [conversation-id & [parent-message-id]]
                         (cond-> {:metabot_id      metabot.config/embedded-metabot-id
                                  :profile_id      nil
                                  :message         "hi"
                                  :context         {}
                                  :conversation_id conversation-id
                                  :state           {}
                                  :debug           false}
                           parent-message-id (assoc :parent_message_id parent-message-id)))
          ip-for       (fn [conversation-id]
                         (:ip_address (t2/select-one :model/MetabotConversation :id conversation-id)))
          info-with-ip (fn [ip] {:origin nil :referer nil :user-agent nil :ip-address ip})]
      (mt/with-dynamic-fn-redefs [metabot.config/check-metabot-enabled! (constantly nil)
                                  conversation-title/ensure-title!      (constantly {:status :missing})
                                  api/native-agent-streaming-request    (constantly nil)]
        (mt/with-premium-features #{:audit-app}
          (mt/with-test-user :rasta
            (mt/with-temporary-setting-values [analytics-pii-retention-enabled true]
              (testing "first writer wins: initial call captures the IP, later calls do not overwrite it"
                (let [conversation-id (str (random-uuid))]
                  (api/streaming-request (request-body conversation-id) (info-with-ip "1.2.3.4"))
                  (is (= "1.2.3.4" (ip-for conversation-id)))
                  (api/streaming-request (request-body conversation-id
                                                       (metabot.persistence/leaf-external-id conversation-id))
                                         (info-with-ip "5.6.7.8"))
                  (is (= "1.2.3.4" (ip-for conversation-id)))))
              (testing "null IP on pre-feature rows is backfilled on next call"
                (let [conversation-id (str (random-uuid))]
                  (t2/insert! :model/MetabotConversation {:id conversation-id :user_id (mt/user->id :rasta)})
                  (api/streaming-request (request-body conversation-id) (info-with-ip "9.9.9.9"))
                  (is (= "9.9.9.9" (ip-for conversation-id))))))
            (mt/with-temporary-setting-values [analytics-pii-retention-enabled false]
              (testing "ip_address is NOT recorded when analytics-pii-retention-enabled is off"
                (let [conversation-id (str (random-uuid))]
                  (api/streaming-request (request-body conversation-id) (info-with-ip "1.2.3.4"))
                  (is (nil? (ip-for conversation-id))))))))))))

(deftest streaming-request-embedding-fields-test
  (mt/with-model-cleanup [:model/MetabotMessage
                          [:model/MetabotConversation :created_at]]
    (let [request-body (fn [conversation-id & [parent-message-id]]
                         (cond-> {:metabot_id      metabot.config/embedded-metabot-id
                                  :profile_id      nil
                                  :message         "hi"
                                  :context         {}
                                  :conversation_id conversation-id
                                  :state           {}
                                  :debug           false}
                           parent-message-id (assoc :parent_message_id parent-message-id)))
          info-with    (fn [embed-referrer]
                         {:origin     embed-referrer
                          :referer    embed-referrer
                          :user-agent nil
                          :ip-address nil})
          convo-for    (fn [conversation-id]
                         (t2/select-one :model/MetabotConversation :id conversation-id))]
      (mt/with-dynamic-fn-redefs [metabot.config/check-metabot-enabled! (constantly nil)
                                  conversation-title/ensure-title!      (constantly {:status :missing})
                                  api/native-agent-streaming-request    (constantly nil)]
        (mt/with-premium-features #{:audit-app}
          (mt/with-test-user :rasta
            (mt/with-temporary-setting-values [analytics-pii-retention-enabled true]
              (testing "flag on: hostname AND path are recorded"
                (let [conversation-id (str (random-uuid))]
                  (api/streaming-request (request-body conversation-id)
                                         (info-with "https://customer.example.com/dashboard"))
                  (let [convo (convo-for conversation-id)]
                    (is (= "customer.example.com" (:embedding_hostname convo)))
                    (is (= "/dashboard"           (:embedding_path     convo))))))
              (testing "first writer wins: hostname is not overwritten on later calls"
                (let [conversation-id (str (random-uuid))]
                  (api/streaming-request (request-body conversation-id)
                                         (info-with "https://host.example.com/page"))
                  (api/streaming-request (request-body conversation-id
                                                       (metabot.persistence/leaf-external-id conversation-id))
                                         (info-with "https://other.example.com/other"))
                  (let [convo (convo-for conversation-id)]
                    (is (= "host.example.com" (:embedding_hostname convo)))
                    (is (= "/page"            (:embedding_path     convo))))))
              (testing "missing embed referrer leaves both columns null"
                (let [conversation-id (str (random-uuid))]
                  (api/streaming-request (request-body conversation-id) (info-with nil))
                  (let [convo (convo-for conversation-id)]
                    (is (nil? (:embedding_hostname convo)))
                    (is (nil? (:embedding_path     convo)))))))
            (mt/with-temporary-setting-values [analytics-pii-retention-enabled false]
              (testing "flag off: hostname IS still recorded (ungated), path is NOT"
                (let [conversation-id (str (random-uuid))]
                  (api/streaming-request (request-body conversation-id)
                                         (info-with "https://customer.example.com/dashboard"))
                  (let [convo (convo-for conversation-id)]
                    (is (= "customer.example.com" (:embedding_hostname convo)))
                    (is (nil?                     (:embedding_path     convo)))))))))))))

(deftest agent-streaming-endpoint-captures-embed-referrer-test
  (testing "POST /metabot/agent-streaming captures x-metabase-embed-referrer as embedding_hostname/embedding_path"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                         metabot.settings/llm-metabot-provider test-provider]
        (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                              (mut/mock-llm-response
                                                               [{:type :start :id "msg-1"}
                                                                {:type :text :text "hi"}
                                                                {:type  :usage       :usage {:promptTokens 1 :completionTokens 1}
                                                                 :model "test-model" :id    "msg-1"}]))
                                      conversation-title/ensure-title! (constantly {:status :missing})]
            (mt/with-model-cleanup [:model/MetabotMessage
                                    [:model/MetabotConversation :created_at]]
              (testing "flag on: hostname AND path are recorded"
                (mt/with-temporary-setting-values [analytics-pii-retention-enabled true]
                  (let [conversation-id (str (random-uuid))
                        embed-referrer  "https://customer.example.com/dashboard"]
                    (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                          {:request-options {:headers {"x-metabase-embed-referrer" embed-referrer}}}
                                          {:message         "hello"
                                           :context         {}
                                           :conversation_id conversation-id
                                           :state           {}})
                    (let [convo (t2/select-one :model/MetabotConversation :id conversation-id)]
                      (is (= "customer.example.com" (:embedding_hostname convo)))
                      (is (= "/dashboard"           (:embedding_path     convo)))))))
              (testing "flag off: hostname recorded (ungated), path NOT recorded"
                (mt/with-temporary-setting-values [analytics-pii-retention-enabled false]
                  (let [conversation-id (str (random-uuid))
                        embed-referrer  "https://customer.example.com/dashboard"]
                    (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                          {:request-options {:headers {"x-metabase-embed-referrer" embed-referrer}}}
                                          {:message         "hello"
                                           :context         {}
                                           :conversation_id conversation-id
                                           :state           {}})
                    (let [convo (t2/select-one :model/MetabotConversation :id conversation-id)]
                      (is (= "customer.example.com" (:embedding_hostname convo)))
                      (is (nil?                     (:embedding_path     convo)))))))
              (testing "standard Referer header (no x-metabase-embed-referrer) leaves both columns null"
                (mt/with-temporary-setting-values [analytics-pii-retention-enabled true]
                  (let [conversation-id (str (random-uuid))]
                    (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                          {:request-options {:headers {"referer" "https://customer.example.com/dashboard"}}}
                                          {:message         "hello"
                                           :context         {}
                                           :conversation_id conversation-id
                                           :state           {}})
                    (let [convo (t2/select-one :model/MetabotConversation :id conversation-id)]
                      (is (nil? (:embedding_hostname convo)))
                      (is (nil? (:embedding_path     convo)))))))
              (testing "user-agent recorded only when flag is on"
                (mt/with-temporary-setting-values [analytics-pii-retention-enabled true]
                  (let [conversation-id (str (random-uuid))]
                    (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                          {:request-options {:headers {"user-agent" "Mozilla/5.0 (TestAgent)"}}}
                                          {:message         "hello"
                                           :context         {}
                                           :conversation_id conversation-id
                                           :state           {}})
                    (let [convo (t2/select-one :model/MetabotConversation :id conversation-id)]
                      (is (= "Mozilla/5.0 (TestAgent)" (:user_agent convo)))
                      (is (some? (:sanitized_user_agent convo))))))
                (mt/with-temporary-setting-values [analytics-pii-retention-enabled false]
                  (let [conversation-id (str (random-uuid))]
                    (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                          {:request-options {:headers {"user-agent" "Mozilla/5.0 (TestAgent)"}}}
                                          {:message         "hello"
                                           :context         {}
                                           :conversation_id conversation-id
                                           :state           {}})
                    (let [convo (t2/select-one :model/MetabotConversation :id conversation-id)]
                      (is (nil? (:user_agent           convo)))
                      (is (nil? (:sanitized_user_agent convo))))))))))))))

(deftest agent-streaming-returns-free-trial-limit-error-when-managed-provider-is-locked-test
  (mt/with-temporary-setting-values [llm.settings/llm-providers llm.tu/default-connections
                                     metabot.settings/llm-metabot-provider
                                     "metabase/anthropic/claude-sonnet-4-6"]
    (mt/with-dynamic-fn-redefs [premium-features/token-status             (constantly {:meters {:anthropic:claude-sonnet-4-6:tokens {:meter-value 1000000
                                                                                                                                     :is-locked   true}}})
                                metabot.config/check-metabot-enabled!     (constantly nil)
                                metabot.persistence/start-turn!           (fn [& _]
                                                                            (throw (ex-info "should not store messages" {})))
                                api/native-agent-streaming-request        (fn [& _]
                                                                            (throw (ex-info "should not call agent" {})))]
      (mt/user-http-request :rasta :post 402 "metabot/agent-streaming"
                            {:message         "test message"
                             :context         {}
                             :conversation_id (str (random-uuid))
                             :state           {}}))))

(defn- llm-request-for!
  "The last LLM request of one `metabot/agent-streaming` turn for `profile-id`, sent with `headers` and `context`."
  [profile-id headers context]
  (let [requests (atom [])]
    (with-captured-llm-requests!
      requests "ok"
      (fn []
        (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                              {:request-options {:headers headers}}
                              {:message         "show me orders as SQL"
                               :context         context
                               :conversation_id (str (random-uuid))
                               :profile_id      profile-id
                               :state           {}})))
    (last @requests)))

(defn- embedded-system-prompt-for!
  "The system prompt the LLM receives for an `embedding_next` turn sent with `headers` and `context`."
  [headers context]
  (:system (llm-request-for! "embedding_next" headers context)))

(deftest embedding-host-app-header-reaches-prompt-test
  (testing "SDK header: host-app Scope text, no hand-off"
    (let [s (embedded-system-prompt-for! {"x-metabase-client" "embedding-sdk-react"} {})]
      (is (str/includes? s "Never write SQL"))
      (is (not (str/includes? s "direct the user to the SQL editor")))))
  (testing "modular embedding header: host-app Scope text"
    (is (str/includes? (embedded-system-prompt-for! {"x-metabase-client" "embedding-simple"} {})
                       "Never write SQL")))
  (testing "full-app iframe header: the hand-off stays"
    (is (str/includes? (embedded-system-prompt-for! {"x-metabase-client" "embedding-iframe-full-app"} {})
                       "direct the user to the SQL editor")))
  (testing "a client-sent in_host_app is overridden by the server in both directions"
    (is (str/includes? (embedded-system-prompt-for! {} {:in_host_app true})
                       "direct the user to the SQL editor"))
    (is (str/includes? (embedded-system-prompt-for! {"x-metabase-client" "embedding-sdk-react"} {:in_host_app false})
                       "Never write SQL"))))

(deftest dialect-preload-gates-on-sql-tools-through-the-loop-test
  (testing "the loop hands its tools to the history builder, so the dialect skill is preloaded only where a tool can write SQL"
    (let [native-item {:type       "adhoc"
                       :sql_engine "postgres"
                       :query      {:database (mt/id) :type "native" :native {:query "SELECT 1"}}}
          preloaded?  (fn [request]
                        (boolean (some #(and (= :tool-input (:type %)) (= "load_skill" (:function %)))
                                       (:input request))))]
      (testing "the SQL profile with the write_sql_queries capability gets the preload"
        (is (preloaded? (llm-request-for! "sql" {} {:user_is_viewing [native-item]
                                                    :capabilities    ["permission:write_sql_queries"]}))))
      (testing "the embedded profile with the same native item, as a full-app embed, does not"
        (is (not (preloaded? (llm-request-for! "embedding_next"
                                               {"x-metabase-client" "embedding-iframe-full-app"}
                                               {:user_is_viewing [native-item]}))))))))

;;; ------------------------------------------- Prompt fingerprint -------------------------------------------

(def ^:private fingerprint-columns
  [:prompt_template :prompt_template_hash :custom_instructions_hash :tools_hash])

(defn- fingerprint-rows
  "The role, deletion and prompt fingerprint columns of the conversation's messages, oldest first."
  [conversation-id]
  (t2/select (into [:model/MetabotMessage :id :role :deleted_at :error :finished] fingerprint-columns)
             :conversation_id conversation-id
             {:order-by [[:created_at :asc] [:id :asc]]}))

(deftest agent-streaming-stores-prompt-fingerprint-test
  (testing "a finished web chat turn holds the four fingerprint values on its assistant row"
    (mt/with-premium-features #{:ai-controls}
      (mt/with-temporary-setting-values [metabot-chat-system-prompt "Answer in French."]
        (with-mock-streaming-provider!
          (fn []
            (let [conversation-id (str (random-uuid))]
              (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                    (agent-request conversation-id "hello"))
              (let [[user assistant] (fingerprint-rows conversation-id)]
                (is (=? {:role                     :assistant
                         :prompt_template          "internal_v2.selmer"
                         :prompt_template_hash     #"[0-9a-f]{64}"
                         :custom_instructions_hash (prompt-fingerprint/sha256-hex "Answer in French.")
                         :tools_hash               #"[0-9a-f]{64}"}
                        assistant))
                (testing "the user row holds NULL"
                  (is (= :user (:role user)))
                  (is (= {} (u/remove-nils (select-keys user fingerprint-columns)))))))))))))

(deftest agent-streaming-failed-setup-stores-no-prompt-fingerprint-test
  (testing "a turn that fails before the agent is initialized stores NULL, and the row still records the failure"
    (with-mock-streaming-provider!
      (fn []
        (let [conversation-id (str (random-uuid))
              calls           (atom 0)]
          (mt/with-dynamic-fn-redefs [agent/init-agent (fn [_]
                                                         (swap! calls inc)
                                                         (throw (ex-info "profile store down" {})))]
            (mt/with-log-level [metabase.metabot.agent.core :fatal]
              (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                    (agent-request conversation-id "hello"))))
          (is (= 1 @calls))
          (let [[_user assistant] (fingerprint-rows conversation-id)]
            (is (= {} (u/remove-nils (select-keys assistant fingerprint-columns))))
            (is (true? (:finished assistant)))
            (is (some? (:error assistant)))))))))

(deftest agent-streaming-retry-stores-the-new-prompt-fingerprint-test
  (testing "a retry writes the fingerprint of the new turn on the new assistant row"
    (mt/with-premium-features #{:ai-controls}
      (with-mock-streaming-provider!
        (fn []
          (let [conversation-id (str (random-uuid))
                first-response  (mt/with-temporary-setting-values [metabot-chat-system-prompt "Answer in French."]
                                  (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                                        (agent-request conversation-id "hello")))]
            (mt/with-temporary-setting-values [metabot-chat-system-prompt "Answer in Czech."]
              (mt/user-http-request :rasta :post 202 "metabot/agent-streaming"
                                    (agent-request conversation-id "hello"
                                                   :retry_message_id (streamed-user-message-id first-response))))
            (let [[superseded retried] (filter #(= :assistant (:role %)) (fingerprint-rows conversation-id))]
              (is (some? (:deleted_at superseded)))
              (is (nil? (:deleted_at retried)))
              (is (= (prompt-fingerprint/sha256-hex "Answer in French.") (:custom_instructions_hash superseded)))
              (is (= (prompt-fingerprint/sha256-hex "Answer in Czech.") (:custom_instructions_hash retried)))
              (is (= (select-keys superseded [:prompt_template :prompt_template_hash :tools_hash])
                     (select-keys retried [:prompt_template :prompt_template_hash :tools_hash]))))))))))
