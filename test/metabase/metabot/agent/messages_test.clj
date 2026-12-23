(ns metabase.metabot.agent.messages-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.lib.core :as lib]
   [metabase.metabot.agent.memory :as memory]
   [metabase.metabot.agent.messages :as messages]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.agent.user-context :as user-context]
   [metabase.metabot.persistence :as metabot.persistence]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.self.openai.chat-completions :as chat-completions]
   [metabase.test :as mt]))

;;; ──────────────────────────────────────────────────────────────────
;;; input-message->parts
;;; ──────────────────────────────────────────────────────────────────

(deftest ^:parallel input-message-user-test
  (testing "plain user message"
    (is (=? [{:role :user :content "Hello"}]
            (messages/input-message->parts {:role :user :content "Hello"}))))
  (testing "user message with string role"
    (is (=? [{:role :user :content "Hello"}]
            (messages/input-message->parts {:role "user" :content "Hello"})))))

(deftest ^:parallel input-message-assistant-test
  (testing "assistant with plain text"
    (is (=? [{:type :text :text "Hi there"}]
            (messages/input-message->parts {:role :assistant :content "Hi there"}))))
  (testing "assistant with tool_calls (OpenAI style)"
    (is (=? [{:type :text :text "Searching..."}
             {:type :tool-input :id "t1" :function "search" :arguments {:q "test"}}]
            (messages/input-message->parts
             {:role       :assistant
              :content    "Searching..."
              :tool_calls [{:id "t1" :name "search" :arguments "{\"q\":\"test\"}"}]}))))
  (testing "assistant with only tool_calls (no content)"
    (is (=? [{:type :tool-input :id "t1" :function "search" :arguments {}}]
            (messages/input-message->parts
             {:role       :assistant
              :tool_calls [{:id "t1" :name "search" :arguments "{}"}]}))))
  (testing "assistant with content blocks (Claude style)"
    (is (=? [{:type :text :text "Let me check..."}
             {:type :tool-input :id "t1" :function "search" :arguments {:q "test"}}]
            (messages/input-message->parts
             {:role    :assistant
              :content [{:type "text" :text "Let me check..."}
                        {:type "tool_use" :id "t1" :name "search" :input {:q "test"}}]}))))
  (testing "assistant with only content block tool_use (no text)"
    (is (=? [{:type :tool-input :id "t1" :function "search"}]
            (messages/input-message->parts
             {:role    :assistant
              :content [{:type "tool_use" :id "t1" :name "search" :input {:q "test"}}]}))))
  (testing "malformed tool_call arguments fall through"
    (is (=? [{:type :tool-input :id "t1" :function "search" :arguments "{bad-json"}]
            (messages/input-message->parts
             {:role       :assistant
              :tool_calls [{:id "t1" :name "search" :arguments "{bad-json"}]}))))
  (testing "map tool_call arguments get keyword argument names and string keys below them"
    (is (= {:query {"stages" [{"limit" 1}]}}
           (-> (messages/input-message->parts
                {:role       :assistant
                 :tool_calls [{:id "t1" :name "search" :arguments {"query" {:stages [{:limit 1}]}}}]})
               first
               :arguments)))))

(deftest ^:parallel input-message-tool-test
  (testing "tool result message"
    (is (=? [{:type :tool-output :id "t1" :result {:output "Found 42"}}]
            (messages/input-message->parts
             {:role :tool :tool_call_id "t1" :content "Found 42"}))))
  (testing "tool result with string role"
    (is (=? [{:type :tool-output :id "t1" :result {:output "results"}}]
            (messages/input-message->parts
             {:role "tool" :tool_call_id "t1" :content "results"}))))
  (testing "a failed tool result keeps its failure mark, and a result without one has no :error"
    (is (= [{:type   :tool-output
             :id     "t1"
             :result {:output "boom"
                      :error  {:class :recoverable :code ::messages/replayed-failure}}}]
           (messages/input-message->parts
            {:role :tool :tool_call_id "t1" :content "boom" :is_error true})))
    (is (= [{:type :tool-output :id "t1" :result {:output "Found 42"}}]
           (messages/input-message->parts
            {:role :tool :tool_call_id "t1" :content "Found 42"}))))
  (testing "a failed tool result with its class and code keeps them"
    (is (= [{:type   :tool-output
             :id     "t1"
             :result {:output "boom"
                      :error  {:class :unrecoverable :code :internal}}}]
           (messages/input-message->parts
            {:role :tool :tool_call_id "t1" :content "boom" :is_error true
             :error {:class :unrecoverable :code :internal}})))))

(deftest ^:parallel input-message-user-with-tool-results-test
  (testing "user message with tool_result content blocks"
    (is (=? [{:type :tool-output :id "t1" :result {:output "Result 1"}}
             {:type :tool-output :id "t2" :result {:output "Result 2"}}]
            (messages/input-message->parts
             {:role    :user
              :content [{:type "tool_result" :tool_use_id "t1" :content "Result 1"}
                        {:type "tool_result" :tool_use_id "t2" :content "Result 2"}]})))))

(deftest ^:parallel persisted-tool-call-replays-into-adapter-test
  (testing "a stored tool call replays with keyword argument names and string nested keys, and the adapter accepts it"
    (let [stored {:type       "tool-construct_notebook_query"
                  :toolCallId "call-1"
                  :state      "output-available"
                  :input      {:query {:stages [{:source-table 1}]} :limit 5}
                  :output     {:output "ok"}}
          parts  (into [] (mapcat messages/input-message->parts)
                       (metabot.persistence/tool-part->llm-messages stored))]
      (is (= {:query {"stages" [{"source-table" 1}]} :limit 5}
             (:arguments (first parts))))
      (is (=? {:messages [{:role "assistant" :tool_calls [{:id "call-1" :function {:arguments string?}}]}
                          {:role "tool" :tool_call_id "call-1"}]}
              (chat-completions/request-body {:model "some/model" :input parts}))))))

(deftest ^:parallel stored-failure-with-blank-text-replays-into-claude-test
  (testing (str "an old stored failure with blank `errorText` replays to Claude as a failure with text, "
                "because Anthropic rejects an `is_error` result with empty content")
    (doseq [error-text ["" "  "]]
      (testing (pr-str error-text)
        (let [rows    [{:id 1 :role :user :data [{:type "text" :text "look it up"}]}
                       {:id       2
                        :role     :assistant
                        :finished true
                        :data     [{:type       "tool-search"
                                    :toolCallId "c1"
                                    :state      "output-error"
                                    :input      {:q "x"}
                                    :errorText  error-text}]}]
              history (metabot.persistence/history rows)
              parts   (messages/build-message-history
                       {}
                       (memory/initialize (conj history {:role :user :content "and now?"}) {}))]
          (is (= [{:type        "tool_result"
                   :tool_use_id "c1"
                   :content     "Tool execution failed"
                   :is_error    true}]
                 (into []
                       (comp (filter #(= "user" (:role %)))
                             (filter (comp sequential? :content))
                             (mapcat :content)
                             (filter #(= "tool_result" (:type %))))
                       (claude/parts->claude-messages parts)))))))))

;;; ──────────────────────────────────────────────────────────────────
;;; build-message-history
;;; ──────────────────────────────────────────────────────────────────

(deftest ^:parallel build-message-history-test
  (testing "builds history from user messages only"
    (is (=? [{:role :user :content #(str/ends-with? % "Hello")}]
            (messages/build-message-history
             {}
             (memory/initialize [{:role :user :content "Hello"}] {}))))))

(deftest ^:parallel build-message-history-test-2
  (testing "includes assistant text from input"
    (is (=? [{:role :user :content "Hello"}
             {:type :text :text "Hi there"}]
            (messages/build-message-history
             {}
             (memory/initialize [{:role :user :content "Hello"}
                                 {:role :assistant :content "Hi there"}] {}))))))

(deftest ^:parallel build-message-history-test-3
  (testing "includes step parts from memory"
    (is (=? [{:role :user :content #(str/ends-with? % "Hello")}
             {:type :text :text "Response text"}]
            (messages/build-message-history
             {}
             (-> (memory/initialize [{:role :user :content "Hello"}] {})
                 (memory/add-step [{:type :text :text "Response text"}])))))))

(deftest ^:parallel build-message-history-test-4
  (testing "includes tool calls from steps"
    (is (=? [{:role :user :content #(str/ends-with? % "Search for revenue")}
             {:type :tool-input :id "t1" :function "search" :arguments {:query "revenue"}}]
            (messages/build-message-history
             {}
             (-> (memory/initialize [{:role :user :content "Search for revenue"}] {})
                 (memory/add-step [{:type      :tool-input
                                    :id        "t1"
                                    :function  "search"
                                    :arguments {:query "revenue"}}])))))))

(deftest ^:parallel build-message-history-test-5
  (testing "includes tool results from steps"
    (is (=? [{:role :user :content #(str/ends-with? % "Search")}
             {:type :tool-input :id "t1" :function "search"}
             {:type :tool-output :id "t1"}]
            (messages/build-message-history
             {}
             (-> (memory/initialize [{:role :user :content "Search"}] {})
                 (memory/add-step [{:type :tool-input :id "t1" :function "search" :arguments {:query "test"}}])
                 (memory/add-step [{:type :tool-output :id "t1" :result {:data []}}])))))))

(deftest ^:parallel build-message-history-test-6
  (testing "handles multiple iterations"
    (is (=? [{:role :user :content #(str/ends-with? % "Hello")}
             {:type :tool-input :id "t1"}
             {:type :tool-output :id "t1"}
             {:type :text :text "Found results"}]
            (messages/build-message-history
             {}
             (-> (memory/initialize [{:role :user :content "Hello"}] {})
                 (memory/add-step [{:type :tool-input :id "t1" :function "search" :arguments {}}])
                 (memory/add-step [{:type :tool-output :id "t1" :result {:data []}}])
                 (memory/add-step [{:type :text :text "Found results"}])))))))

(deftest ^:parallel build-message-history-test-7
  (testing "filters out non-message parts from steps"
    (is (=? [{:role :user :content #(str/ends-with? % "Hello")}
             {:type :text :text "Response"}]
            (messages/build-message-history
             {}
             (-> (memory/initialize [{:role :user :content "Hello"}] {})
                 (memory/add-step [{:type :start :messageId "m1"}
                                   {:type :text :text "Response"}
                                   {:type :usage :usage {:promptTokens 10}}])))))))

(deftest ^:parallel build-message-history-test-8
  (testing "merges consecutive assistant messages from input history"
    ;; Frontend may send separate text and tool_calls messages
    (is (=? [{:role :user :content "Hello"}
             {:type :text :text "I'll search for that."}
             {:type :tool-input :id "t1" :function "search"}
             {:type :tool-output :id "t1"}]
            (messages/build-message-history
             {}
             (memory/initialize [{:role :user :content "Hello"}
                                 {:role :assistant :content "I'll search for that."}
                                 {:role :assistant :tool_calls [{:id "t1" :name "search" :arguments "{}"}]}
                                 {:role :tool :tool_call_id "t1" :content "results"}]
                                {}))))))

;;; ──────────────────────────────────────────────────────────────────
;;; build-message-history — context injection
;;; ──────────────────────────────────────────────────────────────────

(defn- last-user-content
  "Return the :content of the last user message from build-message-history output."
  [parts]
  (->> parts (filter #(= :user (:role %))) last :content))

(deftest ^:parallel context-injection-basic-test
  (testing "injects <context> block into the last user message"
    (let [content (last-user-content
                   (messages/build-message-history
                    {}
                    (memory/initialize [{:role :user :content "Hello"}] {})))]
      (is (str/starts-with? content "<context>"))
      (is (str/ends-with? content "Hello"))
      (is (str/includes? content "Current date:"))
      (is (str/includes? content "first day of the week")))))

(deftest ^:parallel context-injection-skips-non-user-last-message-test
  (testing "does not inject when last message is not :user"
    (let [parts (messages/build-message-history
                 {}
                 (memory/initialize [{:role :user :content "Hello"}
                                     {:role :assistant :content "Reply"}] {}))]
      (is (= "Hello" (:content (first parts)))))))

(deftest ^:parallel context-injection-targets-last-user-only-test
  (testing "injects into last user message only, not earlier ones"
    (let [parts (messages/build-message-history
                 {}
                 (memory/initialize [{:role :user :content "First"}
                                     {:role :assistant :content "Reply"}
                                     {:role :user :content "Second"}] {}))]
      (is (= "First" (:content (first parts))))
      (let [last-user (last-user-content parts)]
        (is (str/starts-with? last-user "<context>"))
        (is (str/ends-with? last-user "Second"))))))

(deftest ^:parallel context-injection-does-not-affect-assistant-parts-test
  (testing "context injection does not affect non-user parts"
    (let [parts (messages/build-message-history
                 {:user_is_viewing [{:type "dashboard" :id 1 :name "Sales"}]}
                 (-> (memory/initialize [{:role :user :content "Hello"}] {})
                     (memory/add-step [{:type :text :text "Response"}])))]
      (is (= "Response" (:text (second parts)))))))

(deftest context-injection-first-day-of-week-test
  (testing "the first day of the week comes from the start-of-week setting, not from the context"
    (mt/with-temporary-setting-values [start-of-week :monday]
      (let [content (last-user-content
                     (messages/build-message-history
                      {:first_day_of_week "Friday"}
                      (memory/initialize [{:role :user :content "Hi"}] {})))]
        (is (str/includes? content "the first day of the week (index 1) is: Monday"))
        (is (not (str/includes? content "Friday"))))))
  (testing "at the default setting the first day of the week is Sunday"
    (let [content (last-user-content
                   (messages/build-message-history
                    {}
                    (memory/initialize [{:role :user :content "Hi"}] {})))]
      (is (str/includes? content "the first day of the week (index 1) is: Sunday")))))

(deftest ^:parallel context-injection-viewing-dashboard-test
  (testing "includes viewing context when user is viewing a dashboard"
    (let [content (last-user-content
                   (messages/build-message-history
                    {:user_is_viewing [{:type "dashboard" :id 1 :name "Sales"}]}
                    (memory/initialize [{:role :user :content "Hi"}] {})))]
      (is (str/includes? content "Sales")))))

(deftest ^:parallel context-injection-recent-views-test
  (testing "includes recent views in the injected context"
    (let [content (last-user-content
                   (messages/build-message-history
                    {:user_recently_viewed [{:type "question" :id 7 :name "Monthly Revenue"}]
                     :user_is_viewing      [{:type "dashboard" :id 1 :name "Sales"}]}
                    (memory/initialize [{:role :user :content "Hi"}] {})))]
      (is (str/includes? content "recently viewed"))
      (is (str/includes? content "Monthly Revenue"))
      (is (str/ends-with? content "Hi")))))

(deftest ^:parallel context-injection-viewing-native-query-test
  (testing "includes SQL and schema when user is viewing a native query"
    (let [mp (mt/metadata-provider)
          context {:user_is_viewing [{:type "adhoc",
                                      :query
                                      (lib/native-query mp "SELECT * FROM orders WHERE status = 'paid'")
                                      :sql_engine "postgres"
                                      :used_tables
                                      [{:description nil,
                                        :database_id 2,
                                        :name "orders",
                                        :fields
                                        [{:field_id "t23-0" :name "id" :display_name "ID" :base_type "type/Integer" :database_type "int4" :semantic_type "type/PK"}
                                         {:field_id "t24-0" :name "status" :display_name "Status" :base_type "type/Integer" :database_type "int4"}
                                         {:field_id "t25-0" :name "total" :display_name "Total" :base_type "type/Integer" :database_type "int4"}]
                                        :type :table
                                        :database_schema "public",
                                        :display_name "Orders"}],
                                      :id "6ef8bcf9-383d-449f-827f-501c4d9b3564"}
                                     {:type "code_editor",
                                      :buffers [{:id "qb", :source {:language "sql", :database_id 2}, :cursor {:line 0, :column 0}}],
                                      :id "f4f07783-9276-403f-af5f-b9e7bd96fc88"}]}
          content (last-user-content
                   (messages/build-message-history
                    context
                    (memory/initialize [{:role :user :content "Fix my query"}] {})))]
      (is (str/includes? content "SQL editor"))
      (is (str/includes? content "SELECT * FROM orders WHERE status = 'paid'"))
      (is (str/includes? content "public.orders"))
      (is (str/includes? content "id, status, total"))
      (is (str/ends-with? content "Fix my query")))))

(deftest ^:parallel build-system-message-test
  (testing "builds basic system message"
    (let [profile {:prompt-template "internal.selmer"
                   :model           "claude-sonnet-4-5-20250929"}]
      (is (=? {:role "system" :content #"(?s).*Metabot.*"}
              (messages/build-system-message {} profile {})))))
  (testing "handles empty context gracefully"
    (let [profile {:prompt-template "internal.selmer"
                   :model           "claude-sonnet-4-5-20250929"}]
      (is (=? {:content #(not (str/blank? %))}
              (messages/build-system-message {} profile {}))))))

(deftest build-system-message-excludes-user-context-test
  (testing "viewing context does not leak into the system message (it is injected into the last user message)"
    (let [context {:user_is_viewing [{:type "dashboard" :id 1 :name "Sales Dashboard"}]}
          profile {:prompt-template "internal.selmer"
                   :model           "claude-sonnet-4-5-20250929"}]
      (is (=? {:content #(not (str/includes? % "Sales Dashboard"))}
              (messages/build-system-message context profile {}))))))

(deftest build-system-message-does-not-enrich-context-test
  (testing "building the system message never runs the expensive context formatting"
    (let [calls   (atom 0)
          profile {:prompt-template "internal.selmer"
                   :model           "claude-sonnet-4-5-20250929"}]
      (mt/with-dynamic-fn-redefs [user-context/enrich-context-for-template
                                  (fn [_] (swap! calls inc) {})]
        (messages/build-system-message
         {:user_is_viewing [{:type "dashboard" :id 1 :name "Sales"}]}
         profile
         {})
        (is (zero? @calls))))))

(deftest build-system-message-uses-profile-system-prompt-context-test
  (testing "a profile's :system-prompt-context fn contributes extra, feature-specific template vars
            to the system prompt — the generic agent stays unaware of what they are"
    (let [profile {:prompt-template       "explorations.selmer"
                   :model                 "claude-sonnet-4-5-20250929"
                   ;; stand in for any feature hook; here it fills the template's {{research_plan}}
                   :system-prompt-context (fn [ctx] {:research_plan (str "PLAN:" (:marker ctx))})}
          content (:content (messages/build-system-message {:marker "abc123"} profile {}))]
      (is (str/includes? content "PLAN:abc123")
          "the hook receives the request context and its returned vars reach the template")))
  (testing "a profile with no :system-prompt-context contributes nothing (and does not error)"
    (let [profile {:prompt-template "explorations.selmer"
                   :model           "claude-sonnet-4-5-20250929"}
          content (:content (messages/build-system-message {} profile {}))]
      (is (not (str/includes? content "Current research plan"))))))

(deftest build-message-history-enriches-context-once-test
  (testing "one LLM call formats the user context exactly once (in build-message-history)"
    (let [calls   (atom 0)
          profile {:prompt-template "internal.selmer"
                   :model           "claude-sonnet-4-5-20250929"}
          context {:user_is_viewing [{:type "dashboard" :id 1 :name "Sales"}]}
          orig    (mt/original-fn #'user-context/enrich-context-for-template)]
      (mt/with-dynamic-fn-redefs [user-context/enrich-context-for-template
                                  (fn [ctx] (swap! calls inc) (orig ctx))]
        (messages/build-system-message context profile {})
        (messages/build-message-history
         context
         (memory/initialize [{:role :user :content "Hello"}] {}))
        (is (= 1 @calls))))))

(deftest ^:parallel build-message-history-dialect-preload-gates-on-sql-tools-test
  (let [context  {:user_is_viewing [{:type       "adhoc"
                                     :sql_engine "postgres"
                                     :query      {:type "native" :database 1 :native {:query "SELECT 1"}}}]}
        memory   (memory/initialize [{:role :user :content "Hello"}] {})
        preload? (fn [parts]
                   (boolean (some #(and (= :tool-input (:type %)) (= "load_skill" (:function %))) parts)))]
    (testing "a profile with a SQL-writing tool gets the dialect skill preloaded"
      (is (preload? (messages/build-message-history context memory {"create_sql_query" nil}))))
    (testing "a profile without SQL tools does not, even with the native editor open"
      (is (not (preload? (messages/build-message-history context memory {"construct_notebook_query" nil})))))
    (testing "the 2-arity has no tools and never preloads"
      (is (not (preload? (messages/build-message-history context memory)))))))

(deftest ^:parallel host-app-native-viewing-context-does-not-claim-sql-editor-test
  (testing "the host-app system prompt says there is no SQL editor; the injected user context must not say the user is in one"
    (let [context {:in_host_app     true
                   :user_is_viewing [{:type       "adhoc"
                                      :sql_engine "postgres"
                                      :query      {:type "native" :database 1 :native {:query "SELECT 1"}}}]}
          profile (profiles/get-profile :embedding_next)
          system  (binding [scope/*current-user-scope* api-scope/unrestricted]
                    (:content (messages/build-system-message context profile
                                                             (profiles/profile->tools profile []))))
          user    (->> (messages/build-message-history context
                                                       (memory/initialize [{:role :user :content "Hi"}] {})
                                                       {"construct_notebook_query" nil})
                       (filter #(= :user (:role %))) last :content)]
      (is (str/includes? system "there is no SQL editor") "premise")
      (is (not (str/includes? user "The user is currently in the SQL editor"))))))

(deftest ^:parallel sql-profile-system-prompt-has-no-dialect-test
  (testing "the sql profile's system prompt says nothing about the dialect; only the preload, which follows the SQL tools, holds it"
    (binding [scope/*current-user-scope* api-scope/unrestricted]
      (let [profile (profiles/get-profile :sql)
            context {:user_is_viewing [{:type       "adhoc"
                                        :sql_engine "postgres"
                                        :query      {:type "native" :database 1 :native {:query "SELECT 1"}}}]}
            memory  (memory/initialize [{:role :user :content "Hi"}] {})]
        (doseq [[label caps preloaded?] [["with write_sql_queries" ["permission:write_sql_queries"] true]
                                         ["without it"             []                               false]]]
          (testing label
            (let [tools  (profiles/profile->tools profile caps)
                  system (:content (messages/build-system-message (assoc context :capabilities caps) profile tools))
                  parts  (messages/build-message-history context memory tools)]
              (is (not (str/includes? system "have already been loaded into this conversation")))
              (is (not (str/includes? system "# SQL Dialect")))
              (is (= preloaded? (boolean (some #(= "load_skill" (:function %)) parts)))))))))))

(deftest build-message-history-uses-the-kept-context-block-test
  (let [calls   (atom 0)
        context {:user_is_viewing [{:type "dashboard" :id 1 :name "Sales"}]}
        orig    (mt/original-fn #'user-context/enrich-context-for-template)
        history (fn [block]
                  (messages/build-message-history
                   context
                   (-> (memory/initialize [{:role :user :content "Hello"}] {})
                       (memory/set-context-block {:block block}))))]
    (mt/with-dynamic-fn-redefs [user-context/enrich-context-for-template
                                (fn [ctx] (swap! calls inc) (orig ctx))]
      (testing "the block memory keeps goes before the message, and no other block is rendered"
        (is (= [{:role :user :content "<context>kept</context>\nHello"}]
               (history "<context>kept</context>\n")))
        (is (zero? @calls)))
      (testing "a kept nil block means the message gets none"
        (is (= [{:role :user :content "Hello"}]
               (history nil)))
        (is (zero? @calls))))))

(deftest render-context-block-of-a-later-turn-test
  (let [calls   (atom 0)
        context {:current_user_time "2026-10-20T10:05:00Z"
                 :user_is_viewing   [{:type "code_editor" :buffers []}]}
        memory  (memory/initialize [{:role :user :content "Hello"}] {})
        orig    (mt/original-fn #'user-context/enrich-context-for-template)]
    (mt/with-dynamic-fn-redefs [user-context/enrich-context-for-template
                                (fn [ctx] (swap! calls inc) (orig ctx))]
      (testing "a later turn's block holds the date lines and what the user views, and does not render the full block"
        (is (= {:block (str "<context>\n\n"
                            "Current date: 2026-10-20T10:05:00Z\n"
                            "In the system, the first day of the week (index 1) is: Sunday\n\n"
                            "The user is in the code editor but no active buffers are available.\n\n"
                            "</context>\n")
                :full? false}
               (messages/render-context-block context memory false)))
        (is (zero? @calls)))
      (testing "a later turn where the user views nothing says so, so that no earlier turn's viewing block applies"
        (mt/with-temporary-setting-values [start-of-week :monday]
          (doseq [viewing [nil []]]
            (is (= (str "<context>\n\n"
                        "Current date: 2026-10-20T10:05:00Z\n"
                        "In the system, the first day of the week (index 1) is: Monday\n\n"
                        "The user is not looking at any item now.\n\n"
                        "</context>\n")
                   (:block (messages/render-context-block (assoc context :user_is_viewing viewing)
                                                          memory
                                                          false)))))))
      (testing "the first turn's block holds all of the context"
        (is (re-find #"(?s)^<context>\n\nCurrent date: 2026-10-20T10:05:00Z\n.*code editor"
                     (:block (messages/render-context-block context memory true))))
        (is (= 1 @calls))))))

(deftest render-context-block-of-a-later-turn-with-items-that-fail-to-format-test
  (let [context {:current_user_time "2026-10-20T10:05:00Z"}
        memory  (memory/initialize [{:role :user :content "Hello"}] {})
        block   (fn [viewing]
                  (:block (messages/render-context-block (assoc context :user_is_viewing viewing) memory false)))]
    (testing "when every viewed item fails to format, the block says so, so that no earlier turn's viewing block applies"
      (doseq [viewing [[{:type "no-such-type"}]
                       [{:type "no-such-type"} {:type "no-such-type"}]]]
        (is (= (str "<context>\n\n"
                    "Current date: 2026-10-20T10:05:00Z\n"
                    "In the system, the first day of the week (index 1) is: Sunday\n\n"
                    "The user is looking at an item that cannot be described now.\n\n"
                    "</context>\n")
               (block viewing))
            (pr-str viewing))))
    (testing "when only some viewed items fail to format, the block describes the others"
      (let [text (block [{:type "code_editor" :buffers []} {:type "no-such-type"}])]
        (is (str/includes? text "The user is in the code editor but no active buffers are available."))
        (is (not (str/includes? text "cannot be described")))))))

(deftest render-context-block-is-full-only-with-the-user-info-test
  (let [context {:current_user_time "2026-10-20T10:05:00Z"}
        memory  (memory/initialize [{:role :user :content "Hello"}] {})]
    (mt/with-current-user (mt/user->id :rasta)
      (testing "a first turn's block that holds the user information is full"
        (is (=? {:block #"(?s).*information about the user.*"
                 :full? true}
                (messages/render-context-block context memory true))))
      (testing "a first turn's block without the user information is not full, so the next turn sends it again"
        (mt/with-dynamic-fn-redefs [user-context/format-current-user-info (constantly nil)]
          (is (=? {:block #"(?s)<context>\n\nCurrent date: 2026-10-20T10:05:00Z\n.*"
                   :full? false}
                  (messages/render-context-block context memory true))))))))

(deftest ^:parallel requests-send-no-text-that-is-only-whitespace-test
  (testing "the history of earlier turns and the steps of this turn both leave out text that is only whitespace"
    (is (=? [{:role :user :content "Hi"}
             {:type :text :text "Hello"}
             {:role :user :content "Again"}
             {:type :tool-input :id "c1"}
             {:type :text :text "Done"}]
            (messages/build-message-history
             {}
             (-> (memory/initialize [{:role :user :content "Hi"}
                                     {:role :assistant :content "\n\n"}
                                     {:role :assistant :content "Hello"}
                                     {:role :user :content "Again"}]
                                    {})
                 (memory/set-context-block nil)
                 (memory/add-step [{:type :text :text " "}
                                   {:type :tool-input :id "c1" :function "search" :arguments {}}])
                 (memory/add-step [{:type :text :text "Done"}])))))))

;;; ──────────────────────────────────────────────────────────────────
;;; Sections that the history already describes
;;; ──────────────────────────────────────────────────────────────────

(defn- orders-section
  "The `<table>` section of ORDERS, as the viewing context renders it for the current user."
  []
  (re-find #"(?s)(?m)^<table id=.*?\n</table>$"
           (user-context/format-viewing-context {:user_is_viewing [{:type "table" :id (mt/id :orders)}]})))

(defn- later-turn-memory
  "Memory of a later turn: the replayed `history` texts as user messages with answers, then this turn's message."
  [history]
  (memory/initialize (conj (into [] (mapcat (fn [text] [{:role :user :content text}
                                                        {:role :assistant :content "An answer."}]))
                                 history)
                           {:role :user :content "And now?"})
                     {}))

(defn- orders-item
  "An ad-hoc item `id` that views `query-body` (legacy MBQL) on ORDERS, with ORDERS in `:used_tables` in the shape that
  the endpoint adds. The endpoint takes no `table` item."
  [id query-body]
  {:type        "adhoc"
   :id          id
   :query       {:database (mt/id) :type "query" :query (assoc query-body :source-table (mt/id :orders))}
   :used_tables [{:id (mt/id :orders) :type :table :name "ORDERS" :database_schema "PUBLIC" :description nil}]})

(defn- orders-block
  "The `<context>` block of a turn that views ORDERS, after `history`."
  [history full?]
  (:block (messages/render-context-block {:current_user_time "2026-10-20T10:05:00Z"
                                          :user_is_viewing   [(orders-item "query-1" {})]}
                                         (later-turn-memory history)
                                         full?)))

(defn- same-orders-line
  "The line that replaces the ORDERS section when the latest earlier description is the same."
  []
  (format "Table \"ORDERS\" (ID %d): the same description as the latest one earlier in this conversation."
          (mt/id :orders)))

(deftest full-block-ignores-the-history-test
  (mt/with-current-user (mt/user->id :crowberto)
    (testing "a full block describes ORDERS in full, also when the history holds the same description"
      (let [block (orders-block [(str "<context>\n" (orders-section) "\n</context>\nHi")] true)]
        (is (str/includes? block (orders-section)))
        (is (not (str/includes? block (same-orders-line))))))))

(deftest later-turn-block-shortens-a-described-table-test
  (mt/with-current-user (mt/user->id :crowberto)
    (testing "a later turn's block points to the description of ORDERS that the history holds"
      (let [block (orders-block [(str "<context>\n" (orders-section) "\n</context>\nHi")] false)]
        (is (str/includes? block (same-orders-line)))
        (is (not (str/includes? block "<table id=")))))))

(def ^:private section-like-sql
  "SQL with lines that look like a table description."
  (str/join "\n" ["SELECT '" "<table id=\"1\", name=\"T\">" "x" "</table>" "' AS html FROM ORDERS"]))

(defn- escaped
  "`sql` as `metabase.metabot.tmpl/code` writes it: with `&`, `<` and `>` escaped."
  [sql]
  (-> sql (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(defn- later-block-of
  "The `<context>` block of a later turn that views `item`, after a turn whose full block viewed the same `item`."
  [item]
  (let [viewing {:current_user_time "2026-10-20T10:05:00Z" :user_is_viewing [item]}
        earlier (str "<context>\n" (user-context/format-viewing-context viewing) "\n</context>\nHi")]
    (:block (messages/render-context-block viewing (later-turn-memory [earlier]) false))))

(deftest later-turn-block-keeps-sql-that-looks-like-a-section-test
  (mt/with-current-user (mt/user->id :crowberto)
    (testing "the SQL of the SQL editor stays as written, and the table it uses is still shortened"
      (let [block (later-block-of {:type        "adhoc"
                                   :id          "query-1"
                                   :query       (lib/native-query (mt/metadata-provider) section-like-sql)
                                   :sql_engine  "h2"
                                   :used_tables [{:id (mt/id :orders) :type :table :name "ORDERS"
                                                  :database_schema "PUBLIC" :description nil}]})]
        (is (str/includes? block (escaped section-like-sql)))
        (is (str/includes? block (same-orders-line)))))
    (testing "SQL with a line of backticks stays as written, and the table it uses is still shortened"
      (let [sql   (str/replace-first section-like-sql "SELECT '\n" "SELECT '\n```\n")
            block (later-block-of {:type        "adhoc"
                                   :id          "query-1"
                                   :query       (lib/native-query (mt/metadata-provider) sql)
                                   :sql_engine  "h2"
                                   :used_tables [{:id (mt/id :orders) :type :table :name "ORDERS"
                                                  :database_schema "PUBLIC" :description nil}]})]
        (is (str/includes? block (escaped sql)))
        (is (str/includes? block (same-orders-line)))))
    (testing "the selected text of the code editor stays as written"
      (let [block (later-block-of {:type    "code_editor"
                                   :buffers [{:id        "buffer-1"
                                              :source    {:language "sql" :database_id (mt/id)}
                                              :selection {:start {:line 1 :column 0}
                                                          :end   {:line 5 :column 21}
                                                          :text  section-like-sql}}]})]
        (is (str/includes? block (escaped section-like-sql)))
        (is (not (str/includes? block "earlier in this conversation")))))))

(deftest later-turn-block-keeps-a-table-whose-latest-description-differs-test
  (mt/with-current-user (mt/user->id :crowberto)
    (testing "the history holds the description of ORDERS, then a changed one: this turn describes ORDERS in full"
      (let [v1    (orders-section)
            v2    (str/replace v1 "### Description" "### Description\nA changed description.")
            block (orders-block [v1 v2] false)]
        (is (not= v1 v2))
        (is (str/includes? block v1))
        (is (not (str/includes? block "earlier in this conversation")))))))

(deftest later-turn-block-keeps-a-table-described-again-after-sql-with-backticks-test
  (mt/with-current-user (mt/user->id :crowberto)
    (testing "turn 2 shows SQL with a line of backticks, then a changed ORDERS: turn 3 describes ORDERS in full"
      (let [v1     (orders-section)
            v2     (str/replace v1 "### Description" "### Description\nA changed description.")
            turn-2 (user-context/format-viewing-context
                    {:user_is_viewing [{:type        "adhoc"
                                        :id          "query-2"
                                        :query       (lib/native-query (mt/metadata-provider)
                                                                       "SELECT TOTAL, '\n```\n' AS NOTE\nFROM ORDERS")
                                        :sql_engine  "h2"
                                        :used_tables [{:id (mt/id :orders) :type :table :name "ORDERS"
                                                       :database_schema "PUBLIC" :description nil}]}]})
            block  (orders-block [(str "<context>\n" v1 "\n</context>\nHi")
                                  (str "<context>\n" (str/replace turn-2 v1 v2) "\n</context>\nAnd this?")]
                                 false)]
        (is (not= v1 v2))
        (is (str/includes? turn-2 v1))
        (is (str/includes? block v1))
        (is (not (str/includes? block "earlier in this conversation")))))))

(deftest later-turn-block-points-to-an-earlier-item-of-the-same-block-test
  (mt/with-current-user (mt/user->id :crowberto)
    (testing "two queries on ORDERS: the second item points to the first one's description of ORDERS"
      (let [total [:field (mt/id :orders :total) nil]
            block (:block (messages/render-context-block
                           {:current_user_time "2026-10-20T10:05:00Z"
                            :user_is_viewing   [(orders-item "query-1" {:aggregation [["count"]]})
                                                (orders-item "query-2" {:aggregation [["sum" total]]})]}
                           (later-turn-memory [])
                           false))]
        (is (= 1 (count (re-seq #"(?m)^<table id=" block))))
        (is (str/includes? block (orders-section)))
        (is (str/includes? block (format "Table \"ORDERS\" (ID %d): described above in this message."
                                         (mt/id :orders))))))))
