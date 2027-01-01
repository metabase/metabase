(ns metabase.metabot.agent.core-test
  (:require
   [clj-http.client :as http]
   [clojure.core.async :as a]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.ai-tracing.core :as ait]
   [metabase.ai-tracing.log :as ait.log]
   [metabase.ai-tracing.settings :as ai-tracing.settings]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.channel.settings :as channel.settings]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.test-metadata :as meta]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.agent.core :as agent]
   [metabase.metabot.agent.links :as links]
   [metabase.metabot.agent.memory :as memory]
   [metabase.metabot.agent.messages :as messages]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.agent.prompt-fingerprint :as prompt-fingerprint]
   [metabase.metabot.agent.streaming :as streaming]
   [metabase.metabot.agent.user-context :as user-context]
   [metabase.metabot.api :as metabot.api]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.persistence :as metabot.persistence]
   [metabase.metabot.query-execution :as query-execution]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self :as self]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.self.core :as self.core]
   [metabase.metabot.self.features :as features]
   [metabase.metabot.self.google :as google]
   [metabase.metabot.self.google.stream-generate-content :as gemini]
   [metabase.metabot.self.openai :as openai]
   [metabase.metabot.self.openai.chat-completions :as chat-completions]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.self.zai :as zai]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.test-util :as mut]
   [metabase.metabot.tools.charts.create :as create-chart-tools]
   [metabase.metabot.tools.construct :as construct]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.legacy :as tools.legacy]
   [metabase.metabot.tools.search :as metabot-search]
   [metabase.metabot.tools.shared :as tools.shared]
   [metabase.metabot.tools.sql.create :as create-sql-query-tools]
   [metabase.metabot.util :as metabot.u]
   [metabase.native-query-snippets.core :as snippets]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private test-provider "openrouter/anthropic/claude-haiku-4-5")

;; Pin eval-capture OFF for the whole namespace so the exact stream-shape assertions below are
;; deterministic regardless of the ambient MB_AI_EVAL_CAPTURE — a dedicated eval instance sets it,
;; which would otherwise append an extra `eval_session` data part to every agent stream and break
;; every `=?` on `run-agent-loop` output. The capture-ON path is covered by `eval-tracing-nesting-test`,
;; which forces capture via `capture-reducible` (independent of this gate) and is unaffected here.
(use-fixtures :each (fn [thunk]
                      (mt/with-dynamic-fn-redefs [ai-tracing.settings/ai-eval-capture (constantly false)]
                        (thunk))))

(defn- run-agent-loop
  [opts]
  (agent/run-agent-loop (merge {:metabot (metabot.config/resolve-metabot metabot.config/internal-metabot-id)}
                               opts)))

(defn- run-agent-loop!
  "run-agent-loop for side effects, discarding results.
  Runs as admin so the base metabot permission check passes."
  [opts]
  (mt/as-admin
    (reduce (fn [_ _]) nil (run-agent-loop opts))))

(deftest has-tool-calls-test
  (testing "detects tool calls in parts"
    (is (#'agent/has-tool-calls? [{:type :tool-input :id "t1"}]))
    (is (not (#'agent/has-tool-calls? [{:type :text :text "hello"}])))
    (is (#'agent/has-tool-calls? [{:type :text :text "hi"}
                                  {:type :tool-input :id "t1"}]))))

(deftest step-parts-test
  (testing "memory keeps each text block as one part, blank text too: the request builder drops the blank text"
    (let [tool-input {:type :tool-input :id "c1" :function "search" :arguments {}}]
      (is (= [{:type :text :id "t1" :text "Hello world"} tool-input {:type :text :id "t2" :text "\n\n"}]
             (#'agent/step-parts [{:type :text :id "t1" :text "Hello"}
                                  {:type :text :id "t1" :text " "}
                                  {:type :text :id "t1" :text "world"}
                                  tool-input
                                  {:type :text :id "t2" :text "\n"}
                                  {:type :text :id "t2" :text "\n"}])))))
  (testing "two text blocks next to each other stay two parts"
    (let [parts [{:type :text :id "t1" :text "First."}
                 {:type :text :id "t2" :text "Second."}]]
      (is (= parts (#'agent/step-parts parts))))))

(deftest collect-text-from-parts-test
  (testing "the deltas of one text block join with nothing, and two text blocks join as two paragraphs"
    (is (= "First point.\n\nSecond point."
           (#'agent/collect-text-from-parts [{:type :text :id "t1" :text "First "}
                                             {:type :text :id "t1" :text "point."}
                                             {:type :reasoning :id "r1" :text "Next."}
                                             {:type :text :id "t2" :text "Second point."}
                                             {:type :tool-input :id "c1" :function "search" :arguments {}}]))))
  (testing "a text block that is only whitespace adds no blank line"
    (is (= "a\n\nb"
           (#'agent/collect-text-from-parts [{:type :text :id "t1" :text "a"}
                                             {:type :text :id "t2" :text "\n"}
                                             {:type :text :id "t3" :text "b"}])))
    (is (= "Let me check.\n\nDone."
           (#'agent/collect-text-from-parts [{:type :text :id "t1" :text "Let me check."}
                                             {:type :text :id "t2" :text "\n\n"}
                                             {:type :tool-input :id "c1" :function "search" :arguments {}}
                                             {:type :text :id "t3" :text "Done."}])))))

(deftest should-continue-test
  (let [max-iter 3
        no-term  #{}]
    (testing "continues when iteration < max and has tool calls"
      (is (#'agent/should-continue? 0 max-iter no-term [{:type :tool-input}]))
      (is (#'agent/should-continue? 1 max-iter no-term [{:type :tool-input}])))
    (testing "continues when text AND tool calls present (LLM thinking aloud)"
      (is (#'agent/should-continue? 0 max-iter no-term [{:type :tool-input}
                                                        {:type :text}]))
      (is (#'agent/should-continue? 0 max-iter no-term [{:type :text}
                                                        {:type :tool-input}])))
    (testing "stops at max iterations (1-based: iteration >= max means done)"
      (is (not (#'agent/should-continue? 3 max-iter no-term [{:type :tool-input}])))
      (is (not (#'agent/should-continue? 4 max-iter no-term [{:type :tool-input}]))))
    (testing "stops when no tool calls (text-only is final answer)"
      (is (not (#'agent/should-continue? 0 max-iter no-term [{:type :text}])))
      (is (not (#'agent/should-continue? 0 max-iter no-term [{:type :usage}])))
      (is (not (#'agent/should-continue? 0 max-iter no-term []))))))

(deftest truncated-iteration-test
  (let [truncated [{:type :tool-input :id "t1"}
                   {:type :usage :finish-reason "length" :raw-finish-reason "max_tokens"}]
        complete  [{:type :tool-input :id "t1"}
                   {:type :usage :finish-reason "tool-calls" :raw-finish-reason "tool_use"}]]
    (testing "a provider-truncated iteration does not continue, even with a tool call present"
      (is (not (#'agent/should-continue? 0 20 #{} truncated)))
      (is (#'agent/should-continue? 0 20 #{} complete)))
    (testing "finish-reason reports :length ahead of everything else"
      (is (= :length (#'agent/finish-reason 0 20 #{} truncated)))
      (is (= :length (#'agent/finish-reason 20 20 #{} truncated))
          ":length wins over :max-iterations — it is the more specific cause"))
    (testing "a usage part without a finish reason (older adapters) is not truncation"
      (is (= :stop (#'agent/finish-reason 0 20 #{} [{:type :text} {:type :usage}]))))))

(deftest terminal-tools-are-converted-test
  (testing "a terminal tool ends the turn on a call without an `:error`, so it can't be a legacy tool, which returns
           its failures as results"
    (is (empty? (for [[_profile-id profile] @@#'profiles/*profiles
                      tool (:tools profile)
                      :when (and (contains? (:terminal-tools profile) (:name (tools.legacy/declaration-of tool)))
                                 (tools.legacy/legacy-tool? tool))]
                  tool)))))

(deftest create-terminal-without-structured-output-test
  (let [parts [{:type :tool-input :id "create" :function "create_sql_query"}
               {:type :tool-output :id "create" :result {:output "Created SQL"}}]]
    (is (#'agent/terminal-tool-call? #{"create_sql_query"} parts))
    (is (not (#'agent/terminal-tool-call? #{"create_sql_query"}
                                          (assoc-in parts [1 :result :error]
                                                    {:class :recoverable :code :test/syntax-error}))))))

(deftest terminal-tool-call-test
  (let [terminal #{"edit_sql_query" "create_sql_query" "replace_sql_query"}
        success  [{:type :tool-input :id "a" :function "edit_sql_query"}
                  {:type :tool-output :id "a" :result {:output "ok"
                                                       :structured-output {:result-type :query
                                                                           :query-id "q1"}}}]
        failure  [{:type :tool-input :id "b" :function "edit_sql_query"}
                  {:type :tool-output :id "b" :result {:output "validation error"
                                                       :error  {:class :validation
                                                                :code  :invalid-arguments}}}]
        read     [{:type :tool-input :id "c" :function "read_resource"}
                  {:type :tool-output :id "c" :result {:output "<fields/>"}}]]
    (testing "a successful terminal-tool call ends the turn"
      (is (#'agent/terminal-tool-call? terminal success))
      (is (not (#'agent/should-continue? 0 20 terminal success))
          "should-continue? is false right after a successful edit (the 10402 fix)"))
    (testing "a FAILED terminal-tool call does not end the turn (model can self-correct)"
      (is (not (#'agent/terminal-tool-call? terminal failure)))
      (is (#'agent/should-continue? 0 20 terminal failure)))
    (testing "a non-terminal tool (read_resource) does not end the turn"
      (is (not (#'agent/terminal-tool-call? terminal read))))
    (testing "terminality is per-profile: an empty terminal set never ends the turn"
      (is (not (#'agent/terminal-tool-call? #{} success))))
    (testing "converted terminal tools can answer without structured output"
      (doseq [tool-name ["edit_sql_query" "replace_sql_query" "ask_for_sql_clarification"
                         "document_construct_sql_chart" "document_construct_model_chart"]]
        (let [parts [{:type :tool-input :id "e" :function tool-name}
                     {:type :tool-output :id "e" :result {:output "Done"}}]]
          (is (#'agent/terminal-tool-call? #{tool-name} parts))
          (is (not (#'agent/should-continue? 0 20 #{tool-name} parts)))
          (is (not (#'agent/terminal-tool-call? #{tool-name}
                                                (assoc-in parts [1 :result :error] {:class :recoverable :code :test/failure})))))))
    (testing "finish-reason reports :terminal-tool"
      (is (= :terminal-tool (#'agent/finish-reason 0 20 terminal success))))))

(deftest sql-reference-warning-keeps-turn-open-test
  (let [terminal #{"create_sql_query"}
        warned   [{:type :tool-input :id "a" :function "create_sql_query"}
                  {:type :tool-output :id "a" :result {:output "Created, with warnings" :non-terminal? true}}]]
    (testing "a successful terminal-tool call whose result is marked :non-terminal? does not end the turn"
      (is (not (#'agent/terminal-tool-call? terminal warned)))
      (is (#'agent/should-continue? 0 20 terminal warned)))
    (testing "another successful terminal call in the same iteration does not end it either"
      (is (not (#'agent/terminal-tool-call? terminal (into warned [{:type :tool-input :id "b" :function "create_sql_query"}
                                                                   {:type :tool-output :id "b" :result {:output "ok"}}])))))
    (testing "nor does a successful clarification question in the same iteration"
      (is (not (#'agent/terminal-tool-call? (conj terminal "ask_for_sql_clarification")
                                            (into warned [{:type :tool-input :id "c" :function "ask_for_sql_clarification"}
                                                          {:type :tool-output :id "c" :result {:output "Asked"}}])))))
    (testing "on the last step the turn ends as :terminal-tool, because no step is left to act on the warning"
      (is (not (#'agent/should-continue? 20 20 terminal warned)))
      (is (= :terminal-tool (#'agent/finish-reason 20 20 terminal warned))))
    (testing "on the last step a failed terminal-tool call still ends the turn at the step limit"
      (is (= :max-iterations
             (#'agent/finish-reason 20 20 terminal
                                    (assoc-in warned [1 :result :error] {:class :recoverable :code :test/failure})))))))

(defn- tools-registered-for-request!
  ([capabilities] (tools-registered-for-request! :internal capabilities))
  ([profile-id capabilities]
   (let [captured (atom nil)]
     (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                        llm-metabot-provider test-provider]
       (mt/with-dynamic-fn-redefs [self/call-llm (fn [_model _system _parts tools _tracking-opts _llm-opts]
                                                   (reset! captured (set (keys tools)))
                                                   (mut/mock-llm-response [{:type :text :text "Hello"}]))]
         (into [] (run-agent-loop
                   {:messages   [{:role :user :content "Open the SQL editor"}]
                    :state      {}
                    :profile-id profile-id
                    :context    {:capabilities capabilities}}))))
     @captured)))

(deftest client-claimed-sql-capability-is-clamped-to-actual-permissions-test
  (mt/with-no-data-perms-for-all-users!
    (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
    (testing "a query-builder-only user gets no SQL tools even when the request claims the capability"
      (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder)
      (mt/with-current-user (mt/user->id :rasta)
        (let [tools (tools-registered-for-request! ["permission:write_sql_queries"])]
          (is (contains? tools "construct_notebook_query"))
          (is (not (contains? tools "create_sql_query")))
          (is (not (contains? tools "edit_sql_query")))
          (is (not (contains? tools "replace_sql_query"))))))
    (testing "a user with native permission gets the SQL tools for the same request"
      (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder-and-native)
      (mt/with-current-user (mt/user->id :rasta)
        (let [tools (tools-registered-for-request! ["permission:write_sql_queries"])]
          (is (contains? tools "create_sql_query"))
          (is (contains? tools "edit_sql_query"))
          (is (contains? tools "replace_sql_query")))))))

(defn- metabot-row
  "The Metabot whose entity ID is `entity-id`."
  [entity-id]
  (t2/select-one :model/Metabot :entity_id entity-id))

(defn- internal-metabot
  "The internal Metabot, which offers run_query."
  []
  (metabot-row metabot.config/internal-metabot-id))

(defn- declares-show-chart?
  "How the turn's `tools` declare `show_chart` on the tool named `tool-name`: `:required`, `:optional`, or false when
   the model is not told about it."
  [tools tool-name]
  (let [{:keys [properties required]} (-> (get tools tool-name) :declaration deref :parameters)]
    (cond
      (not (contains? properties :show_chart))         false
      (some #{:show_chart "show_chart"} required)       :required
      :else                                            :optional)))

(defn- init-agent-as-admin
  "Initializes a turn with every Metabot permission, as the agent loop would for an admin. Returns its tools and
   system message."
  [conversation-id capabilities metabot profile-id]
  (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions
            scope/*current-user-scope*               (scope/user-metabot-perms->scopes scope/all-yes-permissions)]
    (#'agent/init-agent {:messages        [{:role :user :content "How many orders?"}]
                         :metabot         metabot
                         :profile-id      profile-id
                         :conversation-id conversation-id
                         :context         {:capabilities capabilities}})))

(defn- run-query-offered-at-turn-start
  "Whether the turn starts with `run_query` among its tools, whether its system message says results can be read, and
   whether it declares `show_chart` on construct_notebook_query. Reads them where the decision is made rather than
   running a turn."
  [conversation-id capabilities metabot profile-id]
  (let [{:keys [tools system-msg]} (init-agent-as-admin conversation-id capabilities metabot profile-id)]
    {:tool?       (contains? tools "run_query")
     :prompt?     (str/includes? (pr-str system-msg) "You can see results only")
     :show-chart? (declares-show-chart? tools "construct_notebook_query")}))

(deftest client-claimed-feature-capability-cannot-override-settings-test
  ;; In a conversation the user owns, so the setting decides and not the rule for shared conversations.
  (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :crowberto)}]
    (let [offered? #(:tool? (run-query-offered-at-turn-start conversation-id ["feature:query_execution"]
                                                             (internal-metabot) :internal))]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "a request claiming feature:query_execution gets no run_query while an admin has it turned off"
          (mt/with-temporary-setting-values [metabot-query-execution-enabled? false]
            (is (not (offered?)))))
        (testing "the same request gets run_query once the admin turns it on"
          (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
            (is (offered?))))))))

(deftest run-query-not-offered-where-others-can-read-the-conversation-test
  (let [rasta   (mt/user->id :rasta)
        offered #(run-query-offered-at-turn-start % [] (internal-metabot) :internal)]
    (mt/with-temp [:model/MetabotConversation {own :id}     {:user_id rasta}
                   :model/MetabotConversation {thread :id}  {:user_id rasta, :slack_thread_ts "1.2"}
                   :model/MetabotConversation {someone :id} {:user_id (mt/user->id :crowberto)}]
      (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
        (mt/with-current-user rasta
          (testing "the user's own conversation offers run_query, says results can be read, and requires show_chart"
            (is (= {:tool? true, :prompt? true, :show-chart? :required} (offered own))))
          (testing "a conversation other people can read does none of them"
            (testing "a Slack thread"
              (is (= {:tool? false, :prompt? false, :show-chart? false} (offered thread))))
            (testing "a conversation someone else started"
              (is (= {:tool? false, :prompt? false, :show-chart? false} (offered someone)))))
          (testing "no conversation does none of them"
            (is (= {:tool? false, :prompt? false, :show-chart? false} (offered nil))))
          (testing "the dashboard card runner is offered only where run_query is"
            (is (= [true false false false]
                   (for [conversation-id [own thread someone nil]]
                     (contains? (:tools (init-agent-as-admin conversation-id [] (internal-metabot) :internal))
                                "run_dashboard_card"))))))))))

(deftest run-query-not-offered-to-embedded-metabot-test
  ;; The request names the profile, so an embedded Metabot can ask for one that offers run_query.
  (let [rasta    (mt/user->id :rasta)
        embedded (metabot-row metabot.config/embedded-metabot-id)
        internal (internal-metabot)]
    (mt/with-temp [:model/MetabotConversation {own :id} {:user_id rasta}]
      (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
        (mt/with-current-user rasta
          (doseq [profile-id [:nlq :internal]]
            (testing profile-id
              (testing "the internal Metabot offers run_query"
                (is (:tool? (run-query-offered-at-turn-start own [] internal profile-id))))
              (testing "the embedded Metabot does not, and its prompt does not promise results"
                (is (=? {:tool? false, :prompt? false}
                        (run-query-offered-at-turn-start own [] embedded profile-id)))))))))))

;; The model is told show_chart is required, but a call that leaves it out must still run, and show its query.
(deftest required-show-chart-still-accepts-a-call-without-it-test
  (let [rasta (mt/user->id :rasta)]
    (mt/with-temp [:model/MetabotConversation {own :id} {:user_id rasta}]
      (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
        (mt/with-current-user rasta
          (mt/with-dynamic-fn-redefs [construct/execute-representations-query
                                      (fn [_ & _]
                                        {:structured-output {:query-id       "q-1"
                                                             :query          {:database 1}
                                                             :result-columns []}})
                                      create-chart-tools/create-chart
                                      (fn [_] {:chart-id "c-1", :chart-type :table})]
            (let [{:keys [tools]} (init-agent-as-admin own [] (internal-metabot) :internal)
                  construct!      (:fn (get tools "construct_notebook_query"))
                  result          (construct! {:query       {:lib/type "mbql/query", :stages []}
                                               :title       "Seat check"
                                               :description "Total order count."})]
              (is (= :required (declares-show-chart? tools "construct_notebook_query")))
              (testing "the call passes validation and shows its query"
                (is (=? [{:data {:type "card", :id "c-1", :query {:id "q-1"}}}]
                        (:data-parts result)))))))))))

(deftest sql-tools-declare-show-chart-only-where-sql-results-can-be-read-test
  (let [rasta     (mt/user->id :rasta)
        sql-tools ["create_sql_query" "edit_sql_query" "replace_sql_query"]
        declared  (fn [conversation-id]
                    (let [{:keys [tools]} (init-agent-as-admin conversation-id ["permission:write_sql_queries"]
                                                               (internal-metabot) :internal)]
                      (into {} (map (juxt identity #(declares-show-chart? tools %))) sql-tools)))
        all-of    (fn [declared?] (zipmap sql-tools (repeat declared?)))]
    (mt/with-temp [:model/MetabotConversation {own :id}     {:user_id rasta}
                   :model/MetabotConversation {someone :id} {:user_id (mt/user->id :crowberto)}]
      (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
        (mt/with-current-user rasta
          (testing "with SQL execution on, the user's own conversation requires show_chart on every SQL tool"
            (mt/with-temporary-setting-values [metabot-sql-execution-enabled? true]
              (is (= (all-of :required) (declared own)))))
          (testing "with SQL execution off, no SQL tool declares it"
            (mt/with-temporary-setting-values [metabot-sql-execution-enabled? false]
              (is (= (all-of false) (declared own)))))
          (testing "without run_query, as in a conversation someone else started, no SQL tool declares it"
            (mt/with-temporary-setting-values [metabot-sql-execution-enabled? true]
              (is (= (all-of false) (declared someone))))))))))

(defn- declared-property
  "The JSON schema that the turn's `tools` declare for the argument `arg` of `tool-name`, or nil."
  [tools tool-name arg]
  (some-> (get tools tool-name) :declaration deref (get-in [:parameters :properties arg])))

(deftest run-query-declares-query-only-in-profiles-with-the-notebook-builder-test
  (let [rasta (mt/user->id :rasta)]
    (mt/with-temp [:model/MetabotConversation {own :id} {:user_id rasta}]
      (mt/with-current-user rasta
        (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
          (doseq [profile-id [:internal :nlq]]
            (testing (str profile-id ": run_query declares a `query` with the required keys of the one that"
                          " construct_notebook_query declares")
              (let [{:keys [tools]} (init-agent-as-admin own [] (internal-metabot) profile-id)]
                (is (= "object" (:type (declared-property tools "run_query" :query))))
                (is (= (:required (declared-property tools "construct_notebook_query" :query))
                       (:required (declared-property tools "run_query" :query)))))))
          (testing ":internal-sql: run_query declares no `query`"
            (let [{:keys [tools]} (init-agent-as-admin own [] (internal-metabot) :internal-sql)]
              (is (contains? tools "run_query"))
              (is (nil? (declared-property tools "run_query" :query)))
              (is (nil? (declared-property tools "run_query" :chart))))))))))

(defn- orders-count-tool-query
  "The count of test-data ORDERS as a notebook query that the model writes."
  []
  {:lib/type "mbql/query"
   :stages   [{:lib/type     "mbql.stage/mbql"
               :source-table [(t2/select-one-fn :name :model/Database :id (mt/id)) "PUBLIC" "ORDERS"]
               :aggregation  [["count" {}]]}]})

(defn- run-mocked-turn
  "Run an agent turn of :internal in `conversation-id`, starting from `state`, in which the mocked LLM answers each
   call with the next of `responses`. Each response is a function of the request. Returns the turn's parts."
  [conversation-id state responses]
  (let [calls (atom 0)]
    (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [request]
                                                        (let [respond (nth responses (dec (swap! calls inc)))]
                                                          (respond request)))]
      (into [] (run-agent-loop {:messages        [{:role :user :content "How many orders, and chart it"}]
                                :state           state
                                :profile-id      :internal
                                :conversation-id conversation-id})))))

(defn- tool-result
  "The result of the tool call `call-id` in `parts`."
  [parts call-id]
  (some #(when (and (= :tool-output (:type %)) (= call-id (:id %))) (:result %)) parts))

(defn- turn-state
  "The agent state at the end of the turn of `parts`."
  [parts]
  (some #(when (= "state" (:data-type %)) (:data %)) parts))

(deftest fresh-query-id-resolves-in-create-chart-and-later-turn-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :crowberto)}]
      (mt/with-temporary-setting-values [llm-providers                    llm.tu/default-connections
                                         llm-metabot-provider             test-provider
                                         metabot-query-execution-enabled? true]
        (let [query-id  (atom nil)
              tool-call (fn [id function arguments]
                          (constantly (mut/mock-llm-response [{:type :tool-input, :id id, :function function
                                                               :arguments arguments}])))
              answer    (constantly (mut/mock-llm-response [{:type :text :text "Done."}]))
              chart     (fn [request]
                          (reset! query-id (second (re-find #"query_results query_id=\\\"([^\\\"]+)" (pr-str request))))
                          (mut/mock-llm-response [{:type      :tool-input
                                                   :id        "chart"
                                                   :function  "create_chart"
                                                   :arguments {:data_source  {:query_id @query-id}
                                                               :viz_settings {:chart_type "scalar"}
                                                               :title        "Orders"
                                                               :description  "The number of orders."}}]))
              first-turn (run-mocked-turn conversation-id {}
                                          [(tool-call "run" "run_query" {:query (orders-count-tool-query)})
                                           chart
                                           answer])]
          (testing "run_query with a new query returns rows under a new query ID"
            (is (nil? (:error (tool-result first-turn "run"))))
            (is (string? @query-id)))
          (testing "create_chart in the next iteration resolves that ID"
            (is (nil? (:error (tool-result first-turn "chart"))))
            (is (= @query-id (get-in (tool-result first-turn "chart") [:structured-output :query-id]))))
          (testing "the turn's state holds the query"
            (is (contains? (:queries (turn-state first-turn)) @query-id)))
          (testing "a later turn runs it by its ID"
            (let [later (run-mocked-turn conversation-id (turn-state first-turn)
                                         [(tool-call "again" "run_query" {:query_id @query-id})
                                          answer])]
              (is (nil? (:error (tool-result later "again"))))
              (is (str/starts-with? (:output (tool-result later "again"))
                                    (str "<query_results query_id=\"" @query-id "\""))))))))))

(deftest fresh-query-chart-id-resolves-in-edit-chart-and-later-turn-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :crowberto)}]
      (mt/with-temporary-setting-values [llm-providers                    llm.tu/default-connections
                                         llm-metabot-provider             test-provider
                                         metabot-query-execution-enabled? true]
        (let [chart-id   (atom nil)
              query      (orders-count-tool-query)
              by-month   (assoc-in query [:stages 0 :breakout]
                                   [["field" {"temporal-unit" "month"}
                                     (conj (get-in query [:stages 0 :source-table]) "CREATED_AT")]])
              tool-call  (fn [id function arguments]
                           (mut/mock-llm-response [{:type :tool-input, :id id, :function function
                                                    :arguments arguments}]))
              run        (fn [_request]
                           (tool-call "run" "run_query" {:query by-month
                                                         :chart {:display     "line"
                                                                 :title       "Orders"
                                                                 :description "Orders per month."}}))
              edit       (fn [request]
                           ;; The model reads the chart ID in the result of its first call
                           (when-not @chart-id
                             (reset! chart-id (second (re-find #"with `chart_id` `([^`]+)`" (pr-str request)))))
                           (tool-call "edit" "edit_chart" {:chart_id         (str @chart-id)
                                                           :new_viz_settings {:chart_type "bar"}
                                                           :title            "Orders"
                                                           :description      "Orders per month."}))
              answer     (constantly (mut/mock-llm-response [{:type :text :text "Done."}]))
              edited?    (fn [parts]
                           (let [result (tool-result parts "edit")]
                             (and (some? result) (nil? (:error result)))))
              first-turn (run-mocked-turn conversation-id {} [run edit answer])]
          (testing "the result of run_query names the chart, and the turn's state holds it"
            (is (string? @chart-id))
            (is (contains? (:charts (turn-state first-turn)) @chart-id)))
          (testing "edit_chart in the next iteration resolves that ID"
            (is (edited? first-turn)))
          (testing "edit_chart in a later turn resolves it too"
            (is (edited? (run-mocked-turn conversation-id (turn-state first-turn) [edit answer])))))))))

(deftest repeated-kept-failure-ends-turn-test
  (testing "a new query that times out each time ends the turn after 3 steps, as a run by `query_id` does"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :crowberto)}]
        (mt/with-temporary-setting-values [llm-providers                    llm.tu/default-connections
                                           llm-metabot-provider             test-provider
                                           metabot-query-execution-enabled? true]
          (mt/with-dynamic-fn-redefs [query-execution/execute-page!
                                      (fn [& _]
                                        (throw (ex-info "timed out" {:error :query-timed-out, :timeout-ms 90000})))]
            (let [run   (fn [_request]
                          (mut/mock-llm-response [{:type      :tool-input
                                                   :id        (str (random-uuid))
                                                   :function  "run_query"
                                                   :arguments {:query (orders-count-tool-query)}}]))
                  parts (run-mocked-turn conversation-id {} (repeat 30 run))]
              (is (= 3 (count (filter #(= :tool-output (:type %)) parts))))
              (is (some #(str/starts-with? (str (:text %)) "I stopped because the same step failed repeatedly.")
                        parts))
              (testing "and the state holds the query of each failed run"
                (is (= 3 (count (:queries (turn-state parts)))))))))))))

(deftest document-sql-chart-tool-requires-native-permission-test
  (mt/with-no-data-perms-for-all-users!
    (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
    (testing "a query-builder-only user is offered neither half of the document SQL path"
      (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder)
      (mt/with-current-user (mt/user->id :rasta)
        (let [tools (tools-registered-for-request! :document-generate-content ["permission:write_sql_queries"])]
          (is (contains? tools "document_construct_model_chart"))
          (is (not (contains? tools "document_construct_sql_chart")))
          ;; leaving this one registered strands the model: its output tells it to call
          ;; document_construct_sql_chart, which is not in its tool set, under :required-tool-call?
          (is (not (contains? tools "document_schema_collect"))))))
    (testing "a user with native permission is offered both document chart tools"
      (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder-and-native)
      (mt/with-current-user (mt/user->id :rasta)
        (let [tools (tools-registered-for-request! :document-generate-content ["permission:write_sql_queries"])]
          (is (contains? tools "document_construct_model_chart"))
          (is (contains? tools "document_construct_sql_chart"))
          (is (contains? tools "document_schema_collect")))))))

(defn- unrecoverable-part
  [id user-message]
  {:type   :tool-output
   :id     id
   :result (cond-> {:output "This call failed and the user was shown the error (:x). Don't retry it."
                    :error  {:class :unrecoverable :code :x}}
             user-message (assoc-in [:error :user-message] user-message))})

(deftest terminal-error-message-test
  (let [denial     [{:type :tool-input :id "a" :function "create_sql_query"}
                    (unrecoverable-part "a" "No native permission.")]
        undeclared {:type :tool-output :id "d" :result mut/internal-failure}]
    (testing "reads the user-facing message off an unrecoverable failure"
      (is (= "No native permission." (#'agent/terminal-error-message {} denial 0))))
    (testing "a recoverable failure is not terminal — the model can still self-correct"
      (is (nil? (#'agent/terminal-error-message
                 {}
                 [{:type :tool-output :id "b" :result {:output "syntax error"
                                                       :error {:class :recoverable :code :x}}}]
                 0))))
    (testing "and neither is a success"
      (is (nil? (#'agent/terminal-error-message
                 {}
                 [{:type :tool-output :id "b" :result {:output "fine"}}]
                 0))))
    (testing "an unrecoverable failure with no :user-message gets the generic one, so the user is
             always told something"
      (is (= "Something went wrong."
             (#'agent/terminal-error-message {} [(unrecoverable-part "c" nil)] 0))))
    (testing "the first denial wins when an iteration produces several"
      (is (= "first" (#'agent/terminal-error-message
                      {}
                      [(unrecoverable-part "a" "first")
                       (unrecoverable-part "b" "second")]
                      0))))
    (testing "a failure no tool declared is terminal only once it is the turn's second"
      (is (nil? (#'agent/terminal-error-message {} [undeclared] 1)))
      (is (= "Something went wrong." (#'agent/terminal-error-message {} [undeclared] 2)))
      (testing "or its first, in a profile that requires a tool call"
        (is (= "Something went wrong."
               (#'agent/terminal-error-message {:required-tool-call? true} [undeclared] 1))))
      (testing "and a denial in the same iteration still shows its own message"
        (is (= "No native permission." (#'agent/terminal-error-message {} (into [undeclared] denial) 2)))))
    (testing "should-continue? is unaffected — the gate lives in loop-step, per profile"
      (is (#'agent/should-continue? 0 20 #{} denial)))))

(deftest ^:parallel a-failed-call-shows-its-error-in-the-trace-summary-test
  (is (= {:class :unrecoverable :code :x}
         (-> (#'agent/summarize-tool-ios [(unrecoverable-part "a" nil)])
             :tool-results first :error))))

(def ^:private sql-editor-viewing
  [{:type    "code_editor"
    :buffers [{:id "buf-1" :source {:language "sql" :database_id nil} :cursor {:line 0 :column 0}}]}])

(defn- run-turn!
  "Run one turn of `profile-id` that starts with the user's `message`. The LLM returns `responses` in order and then
  answers \"Sorry.\" in text. `context` is the request's context. `writer`, when given, receives the turn as SSE lines,
  the way the chat endpoint streams it. Return the LLM requests and the turn's parts."
  [profile-id message responses & {:keys [context writer]}]
  (let [requests (atom [])]
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      ;; the tool executor lives inside `call-llm`, so redef the transport to let the tool run
      (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [request]
                                                          (mut/mock-llm-response
                                                           (get responses (dec (count (swap! requests conj request)))
                                                                [{:type :text :text "Sorry."}])))]
        (let [turn  (run-agent-loop
                     {:messages   [{:role :user :content message}]
                      :state      {}
                      :profile-id profile-id
                      :context    context})
              parts (if writer
                      (let [streamed (atom [])]
                        (transduce (comp (u/tee-xf streamed) (self.core/parts->aisdk-sse-xf)) writer turn)
                        @streamed)
                      (into [] turn))]
          {:llm-calls (count @requests) :requests @requests :parts parts})))))

(defn- run-sql-turn!
  "Run one turn whose LLM responses call `create_sql_query` against `database-id` and then answer in text, while the
  user views `viewing`, by default a SQL editor. `calls` holds the call IDs of each response, by default one response
  with one call. `writer` is as for [[run-turn!]]."
  [profile-id database-id & {:keys [viewing calls writer] :or {viewing sql-editor-viewing, calls [["t1"]]}}]
  (run-turn! profile-id
             "Query that database"
             (mapv (fn [ids]
                     (mapv (fn [id]
                             {:type      :tool-input
                              :id        id
                              :function  "create_sql_query"
                              :arguments {:database_id database-id
                                          :sql_query   "SELECT 1"
                                          :title       "Results"}})
                           ids))
                   calls)
             :context {:capabilities    ["permission:write_sql_queries"]
                       :user_is_viewing viewing}
             :writer  writer))

(defn- run-tool-call-turn!
  "Run one `profile-id` turn with `context`, whose first LLM response calls `function` with `arguments`.
  Every later response is text."
  [profile-id context function arguments]
  (run-turn! profile-id
             "Go ahead"
             [[{:type :tool-input :id "t1" :function function :arguments arguments}]]
             :context context))

(defn- turn-outcome
  "Return the LLM call count, finish reason and user-visible text from a [[run-turn!]] result."
  [{:keys [llm-calls parts]}]
  {:llm-calls     llm-calls
   :finish-reason (:finish-reason (last parts))
   :text          (str/join (keep #(when (= :text (:type %)) (:text %)) parts))})

(deftest repeated-failures-with-coerced-arguments-test
  (mt/as-admin
    (doseq [[tool args alternate]
            [;; The handler sees an integer.
             ["search" {:limit 15} {:limit "15"}]
             ;; The schema removes null fields before checking for required arguments.
             ["write_dashboard"
              {:ops [{"op" "add_text", "id" -1}]}
              {:ops [{"op" "add_text", "id" -1, "markdown" nil}]}]
             ;; The model can double-encode JSON for both known and unknown tools.
             ["load_skill"  {:ids ["missing"]} {:ids "[\"missing\"]"}]
             ["unavailable" {:ids ["missing"]} {:ids "[\"missing\"]"}]]]
      (testing tool
        (let [inputs    [args alternate args]
              responses (mapv (fn [n arguments]
                                [{:type      :tool-input
                                  :id        (str "t" n)
                                  :function  tool
                                  :arguments arguments}])
                              (range) inputs)
              turn      (run-turn! :internal "Find a table" responses)]
          (is (=? {:llm-calls 3, :finish-reason :terminal-error} (turn-outcome turn)))
          (is (= inputs (keep :arguments (:parts turn)))))))))

(deftest repeated-skill-failure-test
  (mt/as-admin
    (let [response (fn [n id]
                     [(merge {:type :tool-input, :id (str "t" n)}
                             (if id
                               {:function "load_skill", :arguments {:ids (if (vector? id) id [id])}}
                               {:function "ask_for_sql_clarification", :arguments {:question "Which table?"}}))])
          run      (fn [ids]
                     (run-turn! :sql "Write a query" (mapv response (range) ids)
                                :context {:capabilities    ["permission:write_sql_queries"]
                                          :user_is_viewing sql-editor-viewing}))]
      (testing "three rejected loads end the turn without another model call (BOT-3019)"
        (let [turn (run (repeat 4 "create-sql-query"))]
          (is (=? {:llm-calls 3, :finish-reason :terminal-error, :text #"(?s).*same step failed repeatedly.*"}
                  (turn-outcome turn)))
          (is (= 3 (count (filter #(and (= :tool-output (:type %))
                                        (str/includes? (get-in % [:result :output]) "already in the system prompt"))
                                  (:parts turn)))))))
      (testing "the same skills in another order count as the same call"
        (is (=? {:llm-calls 3, :finish-reason :terminal-error}
                (turn-outcome (run (take 4 (cycle [["read-resource" "create-sql-query"]
                                                   ["create-sql-query" "read-resource"]])))))))
      (testing "changing arguments resets the count and the model can recover"
        (is (=? {:llm-calls 5, :finish-reason :terminal-tool}
                (turn-outcome (run ["missing" "missing" "read-resource" "read-resource" nil]))))))))

(defn- failed-call [id tool]
  [{:type      :tool-input
    :id        id
    :function  tool
    :arguments {}}
   {:type   :tool-output
    :id     id
    :result {:error {:class :recoverable}, :output "Invalid arguments"}}])

(deftest ^:parallel failure-streak-test
  (let [calls  (into (failed-call "a" "search") (failed-call "b" "read_resource"))
        streak (#'agent/failure-streak nil calls)]
    (testing "call IDs and parallel execution order can change between retries"
      (let [retry (into (failed-call "c" "read_resource") (failed-call "d" "search"))]
        (is (= 2 (:count (#'agent/failure-streak streak retry))))))
    (testing "a missing result breaks the streak"
      (is (nil? (#'agent/failure-streak streak (pop calls)))))
    (testing "a second identical call in the same step changes the set of retries"
      (let [retry (into calls (failed-call "c" "search"))]
        (is (= 1 (:count (#'agent/failure-streak streak retry))))))
    (testing "a successful call breaks the streak"
      (is (nil? (#'agent/failure-streak streak (assoc-in calls [3 :result] {:output "ok"})))))))

(deftest provider-failure-on-third-attempt-test
  (mt/as-admin
    (doseq [[reason part] [[:error  {:type :error, :error "Provider failed"}]
                           [:length {:type          :usage
                                     :model         "m"
                                     :usage         {:promptTokens 1, :completionTokens 64, :totalTokens 65}
                                     :finish-reason "length"}]]]
      (testing (str "the retry limit preserves the provider finish reason " reason)
        (let [calls (atom 0)
              reply (fn [& _]
                      (let [n (swap! calls inc)]
                        (cond-> (failed-call (str "t" n) "load_skill")
                          (= 3 n) (conj part))))]
          (mt/with-dynamic-fn-redefs [self/call-llm reply]
            (let [{:keys [parts]} (run-turn! :sql "Write a query" [])]
              (is (= 3 @calls))
              (is (= reason (:finish-reason (last parts)))))))))))

(deftest missing-sql-editor-ends-a-forced-tool-call-turn-test
  (testing "the SQL profile ends the turn when no SQL editor is open, and tells the user why"
    (mt/with-temp [:model/Database {db-id :id} {:engine :h2}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [{:keys [llm-calls parts]} (run-sql-turn! :sql db-id :viewing [])]
          (is (= 1 llm-calls))
          (is (= :terminal-error (:finish-reason (last parts))))
          (is (some #(and (= :text (:type %))
                          (str/includes? (:text %) "No active SQL editor was found"))
                    parts)))))))

(def ^:private sql-drafts
  "SQL queries with no database selected yet, by how each is built.
  The legacy form checks that the shape a client can still send gets the same answer."
  (let [query (lib/prepare-for-serialization (lib/native-query meta/metadata-provider "SELECT 1"))]
    {"no database key" (dissoc query :database)
     "nil database"    (assoc query :database nil)
     "legacy form"     {:database nil :type "native" :native {:query "SELECT 1" :template-tags {}}}}))

(deftest sql-edit-without-a-database-ends-the-turn-test
  (testing "an edit of a SQL query with no database ends the turn and asks the user to select one"
    (mt/with-temp-env-var-value! [mb-metabot-eval-profiles-enabled true]
      (mt/with-current-user (mt/user->id :crowberto)
        (doseq [[label draft] sql-drafts
                profile       [:sql :internal :internal-sql]]
          (testing (str label " " profile)
            (is (= {:llm-calls     1
                    :finish-reason :terminal-error
                    :text          "No database is selected for this query. Select a database and try again."}
                   (turn-outcome
                    (run-tool-call-turn! profile
                                         {:capabilities    ["permission:write_sql_queries"]
                                          :user_is_viewing (conj sql-editor-viewing
                                                                 {:type "adhoc" :id "draft" :query draft})}
                                         "edit_sql_query"
                                         {:query_id  "draft"
                                          :checklist "Checked"
                                          :title     "Results"
                                          :edits     [{:old_string "1" :new_string "2"}]}))))))))))

(deftest permission-denial-ends-a-forced-tool-call-turn-test
  (mt/with-temp [:model/Database {native-db :id}     {:engine :h2}
                 :model/Database {builder-db :id}    {:engine :h2}
                 :model/Database {unreadable-db :id} {:engine :h2}]
    (mt/with-no-data-perms-for-all-users!
      (doseq [db-id [native-db builder-db unreadable-db]]
        (perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted))
      ;; native on one database keeps the capability, so the denial can only happen per call
      (perms/set-database-permission! (perms-group/all-users) native-db :perms/create-queries :query-builder-and-native)
      (perms/set-database-permission! (perms-group/all-users) builder-db :perms/create-queries :query-builder)
      (perms/set-database-permission! (perms-group/all-users) unreadable-db :perms/create-queries :no)
      (mt/with-current-user (mt/user->id :rasta)
        (testing ":sql has no notebook builder to fall back to, so the loop stops on the denial"
          (let [{:keys [llm-calls parts]} (run-sql-turn! :sql builder-db)]
            (is (= 1 llm-calls)
                "one call, not the profile's 20 iterations")
            (is (= :terminal-error (:finish-reason (last parts))))
            (is (some #(and (= :text (:type %))
                            (= :agent-loop (:origin %))
                            (str/includes? (:text %) "do not have permission"))
                      parts)
                (str "the refusal is emitted as assistant text that the agent loop wrote — a tool result is not "
                     "rendered to the user"))
            (is (some #(= :data (:type %)) parts)
                "state data part still closes the turn")))
        (testing (str ":internal has the notebook builder, so the agent is told to build the question "
                      "there and the turn continues")
          (let [{:keys [llm-calls parts]} (run-sql-turn! :internal builder-db)]
            (is (= 2 llm-calls))
            (is (=? {:type   :tool-output
                     :result {:error  {:class :recoverable}
                              :output #"(?s).*Build the question with `construct_notebook_query`.*"}}
                    (some #(when (= :tool-output (:type %)) %) parts)))
            (is (not= :terminal-error (:finish-reason (last parts))))))
        (testing ":internal-sql is :internal without the notebook builder, so the turn stops on the denial"
          (mt/with-temp-env-var-value! [mb-metabot-eval-profiles-enabled true]
            (let [{:keys [llm-calls parts]} (run-sql-turn! :internal-sql builder-db)]
              (is (= 1 llm-calls))
              (is (= :terminal-error (:finish-reason (last parts)))))))
        (testing "a database the user cannot read at all stops the turn the same way"
          (let [{:keys [llm-calls parts]} (run-sql-turn! :sql unreadable-db)]
            (is (= 1 llm-calls)
                "the read-check denial is terminal too -- otherwise the stricter permission loops")
            (is (= :terminal-error (:finish-reason (last parts))))
            (is (some #(and (= :text (:type %))
                            (str/includes? (:text %) "do not have access to this database"))
                      parts))))
        (testing "a database the user can query natively is not denied"
          (let [{:keys [parts]} (run-sql-turn! :sql native-db)]
            (is (= :terminal-tool (:finish-reason (last parts))))))))))

(deftest slack-dead-ends-end-the-turn-test
  (mt/with-temp [:model/Card      {card-id :id} {}
                 :model/Dashboard {dash-id :id} {}]
    (mt/with-temp-env-var-value! [mb-metabot-eval-profiles-enabled true]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [schedule    {:frequency "daily" :hour 9}
              slack-calls [[:slackbot "create_alert"
                            {:card_id card-id :send_condition "has_result" :schedule schedule}]
                           [:slackbot "create_dashboard_subscription"
                            {:dashboard_id dash-id :schedule schedule}]]
              chat-calls  (for [profile [:internal :internal-sql]]
                            [profile "create_dashboard_subscription"
                             {:dashboard_id dash-id :slack_channel "data-team" :schedule schedule}])
              outcome     (fn [[profile function arguments]]
                            (turn-outcome
                             (run-tool-call-turn! profile
                                                  (if (= :slackbot profile) {:slack_channel_id "D0123"} {})
                                                  function
                                                  arguments)))]
          (testing "every alert and subscription tool ends the turn when Slack isn't connected"
            (mt/with-dynamic-fn-redefs [channel.settings/slack-configured? (constantly false)]
              (doseq [[profile function :as call] (concat slack-calls chat-calls)]
                (is (= {:llm-calls     1
                        :finish-reason :terminal-error
                        :text          "Slack isn't connected to Metabase. An admin can connect it in Admin settings."}
                       (outcome call))
                    (str profile " " function)))))
          (testing "the Slack tools end the turn in a conversation that Metabase can't post to, such as a DM"
            (mt/with-dynamic-fn-redefs [channel.settings/slack-configured? (constantly true)
                                        channel.settings/slack-cached-channels-and-usernames
                                        (constantly {:channels []})]
              (doseq [[_ function :as call] slack-calls]
                (is (=? {:llm-calls     1
                         :finish-reason :terminal-error
                         :text          #"Metabase can't send alerts or subscriptions to this conversation\..*"}
                        (outcome call))
                    function)))))))))

(deftest sql-reference-warning-gets-one-more-iteration-test
  (testing (str "in the :sql profile, SQL with a reference warning keeps the turn open, the model reads the warning, "
                "and the same SQL again ends the turn")
    (mt/test-drivers #{:postgres}
      (mt/with-current-user (mt/user->id :crowberto)
        ;; The BOT-1154 shape: a bare name of a table that exists only in another schema. The query does not run, so
        ;; the warehouse needs no `core.account` table.
        (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "core" :name "account" :active true}
                       :model/Field _              {:table_id      table-id
                                                    :name          "customer_name"
                                                    :base_type     :type/Text
                                                    :database_type "text"}]
          (let [call                               (fn [id]
                                                     [{:type      :tool-input
                                                       :id        id
                                                       :function  "create_sql_query"
                                                       :arguments {:database_id (mt/id)
                                                                   :sql_query   "SELECT a.customer_name FROM account a"
                                                                   :title       "Results"}}])
                {:keys [llm-calls requests parts]} (run-turn! :sql "Fix this SQL query" [(call "t1") (call "t2")]
                                                              :context {:capabilities    ["permission:write_sql_queries"]
                                                                        :user_is_viewing sql-editor-viewing})
                outputs                            (filter #(= :tool-output (:type %)) parts)
                ;; Only the tool result holds this text: the tool arguments hold the table and column names too.
                holds-warning?                     (fn [request]
                                                     (some #(and (string? %)
                                                                 (str/includes? % "checking its table references"))
                                                           (tree-seq coll? seq (:input request))))]
            (is (= 2 llm-calls))
            (is (= [true nil] (map #(get-in % [:result :non-terminal?]) outputs)))
            (testing "the second LLM request holds the warning, and the first does not"
              (is (not (holds-warning? (first requests))))
              (is (holds-warning? (second requests))))
            (is (= :terminal-tool (:finish-reason (last parts))))))))))

(deftest sql-reference-warning-on-the-last-step-ends-the-turn-test
  (testing "in the :sql profile, SQL with a reference warning on the last step ends the turn with no step-limit call"
    (mt/test-drivers #{:postgres}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "core" :name "account" :active true}
                       :model/Field _              {:table_id      table-id
                                                    :name          "customer_name"
                                                    :base_type     :type/Text
                                                    :database_type "text"}]
          (let [get-profile                        (mt/original-fn #'profiles/get-profile)
                {:keys [llm-calls requests parts]} (mt/with-dynamic-fn-redefs [profiles/get-profile
                                                                               (comp #(assoc % :max-iterations 1) get-profile)]
                                                     (run-turn! :sql "Fix this SQL query"
                                                                [[{:type      :tool-input
                                                                   :id        "t1"
                                                                   :function  "create_sql_query"
                                                                   :arguments {:database_id (mt/id)
                                                                               :sql_query   "SELECT a.customer_name FROM account a"
                                                                               :title       "Results"}}]]
                                                                :context {:capabilities    ["permission:write_sql_queries"]
                                                                          :user_is_viewing sql-editor-viewing}))]
            (is (= 1 llm-calls))
            (is (not-any? #(= "none" (:tool_choice %)) requests))
            (is (=? [{:result {:non-terminal? true}}] (filter #(= :tool-output (:type %)) parts)))
            (is (not-any? #(and (= :text (:type %)) (str/includes? (:text %) "step limit")) parts))
            (is (= :terminal-tool (:finish-reason (last parts))))))))))

(deftest a-turn-survives-one-undeclared-failure-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-dynamic-fn-redefs [create-sql-query-tools/create-sql-query
                                (fn [_] (throw (ex-info "Connection reset by peer" {})))]
      (testing "the model reads only that the call failed, and answers"
        (let [{:keys [llm-calls requests parts]} (run-sql-turn! :internal (mt/id))]
          (is (= 2 llm-calls))
          (is (some #{(:output mut/internal-failure)} (tree-seq coll? seq (:input (second requests)))))
          (is (= :stop (:finish-reason (last parts))))))
      (testing "the turn ends with the generic message"
        (doseq [[label profile-id calls] [["on the second, in a later iteration" :internal [["t1"] ["t2"]]]
                                          ["on the second, in the same iteration" :internal [["t1" "t2"]]]
                                          ["on the first, in a profile that requires a tool call" :sql [["t1"]]]]]
          (testing label
            (let [{:keys [llm-calls parts]} (run-sql-turn! profile-id (mt/id) :calls calls)]
              (is (= (count calls) llm-calls))
              (is (= :terminal-error (:finish-reason (last parts))))
              (is (some #(= "Something went wrong." (:text %)) parts)))))))))

(deftest replayed-failures-end-no-turn-and-send-no-event-test
  (testing (str "failures that history replays with their class and code end no later turn and are not reported "
                "again, even in a profile that requires a tool call")
    (let [requests (atom [])
          history  [{:role :user :content "Which snippets can I use?"}
                    {:role :assistant :tool_calls [{:id "old-1" :name "list_snippets" :arguments "{}"}]}
                    {:role :tool :tool_call_id "old-1" :content "This call failed with an unexpected error."
                     :is_error true :error {:class :unrecoverable :code :internal}}
                    {:role :assistant :tool_calls [{:id "old-2" :name "list_snippets" :arguments "{}"}]}
                    {:role :tool :tool_call_id "old-2" :content "The change may have been saved."
                     :is_error true :error {:class :unrecoverable :code :unconfirmed-write}}
                    {:role :user :content "And now?"}]]
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                    (fn [request]
                                      (mut/mock-llm-response
                                       (if (= 1 (count (swap! requests conj request)))
                                         [{:type :start :id "msg-1"}
                                          {:type :tool-input :id "new-1" :function "list_snippets" :arguments {}}]
                                         [{:type :start :id "msg-2"}
                                          {:type :text :text "There are no snippets."}])))]
          (mt/with-current-user (mt/user->id :rasta)
            (snowplow-test/with-fake-snowplow-collector
              (let [parts       (mt/as-admin
                                  (into [] (run-agent-loop {:messages      history
                                                            :state         {}
                                                            :context       {}
                                                            :profile-id    :sql
                                                            :tracking-opts {:session-id
                                                                            "00000000-0000-0000-0000-000000000001"}})))
                    tool-events (filter #(= "agent_used_tool" (get-in % [:data "event"]))
                                        (snowplow-test/pop-event-data-and-user-id!))]
                (testing "the history reaches the model with the class and the code of both failures"
                  (is (=? [{:result {:error {:class :unrecoverable :code :internal}}}
                           {:result {:error {:class :unrecoverable :code :unconfirmed-write}}}]
                          (filter #(= :tool-output (:type %)) (:input (first @requests))))))
                (testing "the turn makes its new call and answers"
                  (is (= 2 (count @requests)))
                  (is (not= :terminal-error (:finish-reason (last parts)))))
                (testing "only the new call is reported"
                  (is (=? [{:data {"event"         "agent_used_tool"
                                   "result"        "success"
                                   "event_details" {"tool_name" "list_snippets"}}}]
                          tool-events)))))))))))

(deftest a-jvm-error-or-an-interrupt-ends-the-turn-at-once-test
  (mt/with-current-user (mt/user->id :crowberto)
    (doseq [throwable [(StackOverflowError.) (InterruptedException.)]]
      (testing (.getSimpleName (class throwable))
        (mt/with-dynamic-fn-redefs [create-sql-query-tools/create-sql-query (fn [_] (throw throwable))]
          (let [{:keys [llm-calls parts]} (run-sql-turn! :internal (mt/id))]
            (is (= 1 llm-calls))
            (is (= :terminal-error (:finish-reason (last parts))))
            (is (some #(= "Something went wrong." (:text %)) parts))))))))

(defn- note-tool
  "A tool named `save_note` that fails on every call with an exception no tool declared. Its declaration says it
  writes when `writes?` is true."
  [writes?]
  (reify tools.core/Tool
    (declaration [_]
      (cond-> {:name "save_note" :description "Saves a note." :args [:map {:closed true}]}
        writes? (assoc :metabot/writes? true)))
    (handle [_ _args _ctx]
      (throw (ex-info "Connection reset after the commit" {})))))

(deftest a-tool-that-writes-gets-no-second-try-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [get-profile (mt/original-fn #'profiles/get-profile)]
      (doseq [[label writes? expected-calls finish-reason text]
              [["a tool that writes ends the turn at once, since the write may have happened" true 1 :terminal-error
                "Something went wrong. The change may have been saved, so check before you try again."]
               ["a tool that only reads keeps its second try" false 2 :stop "Sorry."]]]
        (testing label
          (mt/with-dynamic-fn-redefs [profiles/get-profile (fn [profile-id]
                                                             (assoc (get-profile profile-id)
                                                                    :tools [(note-tool writes?)]))]
            (let [{:keys [llm-calls parts]}
                  (run-turn! :internal "Save a note" [[{:type :tool-input :id "t1" :function "save_note"
                                                        :arguments {}}]])]
              (is (= expected-calls llm-calls))
              (is (= finish-reason (:finish-reason (last parts))))
              (is (= text (apply str (keep #(when (= :text (:type %)) (:text %)) parts)))
                  "what the user reads"))))))))

(deftest run-agent-loop-binds-metabot-while-building-prompt-test
  (testing "the viewing context is built with the turn's Metabot and profile bound, as a tool call binds them"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [format-viewing-context (mt/original-fn #'user-context/format-viewing-context)
            seen                   (atom [])]
        (mt/with-dynamic-fn-redefs [user-context/format-viewing-context
                                    (fn [context]
                                      (swap! seen conj [(:id tools.shared/*metabot*) tools.shared/*profile-id*])
                                      (format-viewing-context context))]
          (run-turn! :internal "Hello" []))
        (is (seq @seen))
        (is (every? #{[(:id (internal-metabot)) :internal]} @seen))))))

(deftest the-turn-stops-when-the-client-leaves-during-a-tool-call-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [create-sql-query (mt/original-fn #'create-sql-query-tools/create-sql-query)]
      (doseq [[outcome call] {"succeeds"                           create-sql-query
                              "fails with an undeclared exception" (fn [_] (throw (ex-info "Connection reset" {})))}]
        (testing (str "the client leaves while a tool call runs, and the call " outcome)
          (let [canceled-chan (a/promise-chan)
                canceled?     (volatile! false)]
            (mt/with-dynamic-fn-redefs [create-sql-query-tools/create-sql-query (fn [args]
                                                                                  (a/>!! canceled-chan :canceled)
                                                                                  (call args))]
              (let [{:keys [llm-calls parts]}
                    (run-sql-turn! :internal (mt/id)
                                   :writer (#'metabot.api/streaming-writer-rf
                                            (java.io.ByteArrayOutputStream.) canceled-chan canceled?))]
                (is @canceled?)
                (is (= 1 llm-calls))
                (is (not-any? #(= :finish (:type %)) parts)
                    "the turn stops where the client left, without finishing")))))))))

(deftest blank-replacement-after-edit-test
  ;; A real user, not `mt/as-admin`: the SQL tools refuse a caller without a user id.
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Database {db-id :id} {:engine :h2}]
      (mt/with-temporary-setting-values [llm-providers llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (doseq [profile [:internal :sql]]
          (let [context {:capabilities ["permission:write_sql_queries"]
                         :user_is_viewing [{:type "code_editor"
                                            :buffers [{:id "sql-buffer"
                                                       :source {:language "sql" :database_id db-id}
                                                       :cursor {:line 0 :column 0}}]}]}
                call (fn [id name args]
                       [{:type :tool-input :id id :function name
                         :arguments (merge {:query_id "q1" :checklist "Checked" :title "Results"} args)}])
                run-turn (fn [state responses]
                           (let [calls (atom 0)]
                             (mt/with-dynamic-fn-redefs
                               [openrouter/openrouter
                                (fn [_]
                                  (mut/mock-llm-response
                                   (get responses (dec (swap! calls inc)) [{:type :text :text "Done."}])))]
                               (into [] (run-agent-loop {:messages [{:role :user :content "Update the SQL"}]
                                                         :state state :profile-id profile :context context})))))
                edited (run-turn {:queries {"q1" {:database db-id :type :native :native {:query "SELECT 1"}}}}
                                 [(call "edit" "edit_sql_query" {:edits [{:old_string "1" :new_string "2"}]})])
                state (some #(when (= "state" (:data-type %)) (:data %)) edited)
                replaced (run-turn state [(call "blank" "replace_sql_query" {:new_query ""})
                                          (call "retry" "replace_sql_query" {:new_query "SELECT 3"})])
                blank-result (some #(when (and (= :tool-output (:type %)) (= "blank" (:id %)))
                                      (:result %)) replaced)
                final-state (some #(when (= "state" (:data-type %)) (:data %)) replaced)]
            (testing (str profile " can retry a blank replacement after an edit stores the query as MBQL 5")
              (is (= :mbql/query (keyword (get-in state [:queries "q1" :lib/type]))))
              (is (= "SELECT 2" (metabot.u/extract-sql-content (get-in state [:queries "q1"]))))
              (is (= :recoverable (get-in blank-result [:error :class])))
              (is (str/includes? (:output blank-result) "would contain no SQL"))
              (is (nil? (:structured-output blank-result)))
              (is (= "SELECT 3" (metabot.u/extract-sql-content (get-in final-state [:queries "q1"]))))
              (is (= (if (= profile :sql) :terminal-tool :stop) (:finish-reason (last replaced)))))))))))

(deftest created-sql-query-state-test
  (testing "create_sql_query stores an MBQL 5 native query, which the frontend can open after a JSON round trip"
    ;; A real user, not `mt/as-admin`: the SQL tools refuse a caller without a user id.
    (mt/with-current-user (mt/user->id :crowberto)
      (let [sql             "SELECT * FROM VENUES WHERE NAME = {{name}}"
            {:keys [parts]} (run-turn! :internal "Query that database"
                                       [[{:type      :tool-input
                                          :id        "create"
                                          :function  "create_sql_query"
                                          :arguments {:database_id (mt/id) :sql_query sql :title "Results"}}]]
                                       :context {:capabilities ["permission:write_sql_queries"]})
            created         (some #(when (and (= :tool-output (:type %)) (= "create" (:id %)))
                                     (:result %))
                                  parts)
            query-id        (get-in created [:structured-output :query-id])
            state           (some #(when (= "state" (:data-type %)) (:data %)) parts)
            stored          (get-in state [:queries query-id])
            shape           {:lib/type :mbql/query
                             :database (mt/id)
                             :stages   [{:lib/type      :mbql.stage/native
                                         :native        sql
                                         :template-tags [{:type :text :name "name"}]}]}]
        (is (nil? (:error created)) (:output created))
        (testing "the state holds the query as MBQL 5, native-only, with its SQL and its template tag"
          (is (=? shape stored))
          (is (lib/native-only-query? stored)))
        (testing "the query read back from JSON goes to the frontend as a valid MBQL 5 native query"
          (let [frontend-query (links/->frontend-query (json/decode+kw (json/encode stored)))]
            (is (=? shape frontend-query))
            (is (lib/native-only-query? frontend-query))
            (is (not (contains? frontend-query :lib/metadata)))
            (is (mr/validate ::lib.schema/query frontend-query))))))))

(defn- edit-viewed-sql!
  "Run an agent turn in which the mocked LLM edits the query on screen with `edit_sql_query`.
  The LLM changes `1` to `2` in the query whose ID the viewing context in `context` shows first. Return that query ID
  and the parts of the turn."
  [context]
  (let [shown-id (atom nil)
        calls    (atom 0)
        parts    (mt/with-dynamic-fn-redefs
                   [openrouter/openrouter
                    (fn [request]
                      (if (= 1 (swap! calls inc))
                        (let [query-id (second (re-find #"Query ID: ([^\s\\\"]+)" (pr-str request)))]
                          (reset! shown-id query-id)
                          (mut/mock-llm-response
                           [{:type      :tool-input
                             :id        "edit"
                             :function  "edit_sql_query"
                             :arguments {:query_id  query-id
                                         :checklist "Checked"
                                         :title     "Results"
                                         :edits     [{:old_string "1" :new_string "2"}]}}]))
                        (mut/mock-llm-response [{:type :text :text "Done."}])))]
                   (into [] (run-agent-loop {:messages   [{:role :user :content "Select 2 instead"}]
                                             :state      {}
                                             :profile-id :internal
                                             :context    context})))]
    {:shown-id @shown-id
     :parts    parts}))

(deftest edit-viewed-saved-sql-card-test
  ;; A real user, not `mt/as-admin`: the SQL tools refuse a caller without a user id.
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Database {db-id :id} {:engine :h2}]
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (doseq [card-type ["question" "model"]]
          (testing (str "a saved SQL " card-type " on screen")
            (let [card-id                  157
                  {:keys [shown-id parts]} (edit-viewed-sql!
                                            {:capabilities    ["permission:write_sql_queries"]
                                             :user_is_viewing [{:type  card-type
                                                                :id    card-id
                                                                :query {:lib/type :mbql/query
                                                                        :database db-id
                                                                        :stages   [{:lib/type :mbql.stage/native
                                                                                    :native   "SELECT 1"}]}}]})
                  edit-result              (some #(when (and (= :tool-output (:type %)) (= "edit" (:id %)))
                                                    (:result %))
                                                 parts)
                  state                    (some #(when (= "state" (:data-type %)) (:data %)) parts)]
              (testing "the viewing context shows a query ID for the card's SQL"
                (is (some? shown-id)))
              (testing "edit_sql_query edits the SQL of the card on screen"
                (is (nil? (:error edit-result)) (:output edit-result))
                (is (= "SELECT 2" (metabot.u/extract-sql-content (get-in state [:queries shown-id])))))
              (testing "the card's own ID is not a query ID, so run_query still runs the saved card"
                (is (not= (str card-id) shown-id))
                (is (not (contains? (:queries state) (str card-id))))))))))))

(deftest edit-sql-model-in-model-editor-test
  (testing "an edit of a SQL model's query goes to the SQL editor of the model editor"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (let [{:keys [parts]} (edit-viewed-sql!
                               {:capabilities    ["permission:write_sql_queries"]
                                :user_is_viewing [{:type  "model"
                                                   :id    157
                                                   :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                                  {:type    "code_editor"
                                                   :buffers [{:id     "qb"
                                                              :source {:language "sql" :database_id (mt/id)}
                                                              :cursor {:line 1 :column 1}}]}]})
              data-parts      (into {} (comp (filter :data-type) (map (juxt :data-type :data))) parts)]
          (is (=? {:buffer_id "qb" :mode "rewrite" :value "SELECT 2"}
                  (get data-parts "code_edit")))
          (is (not (contains? data-parts "generated_entity"))))))))

(deftest run-agent-loop-with-mock-test
  (mt/as-admin
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (testing "runs agent loop with mocked LLM returning text"
        (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                            (mut/mock-llm-response
                                                             [{:type :text :text "Hello"}]))]
          (let [result (into [] (run-agent-loop
                                 {:messages   [{:role :user :content "Hi"}]
                                  :state      {}
                                  :profile-id :embedding_next
                                  :context    {}}))]
            ;; Should get parts + state data
            (is (pos? (count result)))
            ;; Should have state data
            (is (some #(= :data (:type %)) result))
            (is (= {:type :finish :finish-reason :stop} (last result))))))
      (testing "sql profile requests required tool choice"
        (let [captured (atom nil)]
          (mt/with-dynamic-fn-redefs [self/call-llm (fn [_model _system _parts _tools _tracking-opts llm-opts]
                                                      (reset! captured llm-opts)
                                                      (mut/mock-llm-response
                                                       [{:type :text :text "Hello"}]))]
            (run-agent-loop! {:messages   [{:role :user :content "Hi"}]
                              :state      {}
                              :profile-id :sql
                              :context    {}})
            (is (= {:tool-choice "required"} @captured)))))
      (testing "runs agent loop with tool execution"
        (let [call-count (atom 0)]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                              ;; First call returns tool-input, second returns text
                                                              (let [n (swap! call-count inc)]
                                                                (if (= 1 n)
                                                                  (mut/mock-llm-response
                                                                   [{:type      :tool-input
                                                                     :id        "t1"
                                                                     :function  "search"
                                                                     :arguments {:query "test"}}])
                                                                  (mut/mock-llm-response
                                                                   [{:type :text :text "Found results"}]))))]
            (let [result (into [] (run-agent-loop
                                   {:messages   [{:role :user :content "Search for test"}]
                                    :state      {}
                                    :profile-id :embedding_next
                                    :context    {}}))]
              ;; Should complete successfully
              (is (pos? (count result)))
              ;; Should have state data (final part)
              (is (some #(= :data (:type %)) result))
              ;; Should have tool-related parts
              (is (some #(= :tool-input (:type %)) result))))))
      (testing "a provider-truncated turn stops the loop WITHOUT an error part (truncation is not an error;
                the partial turn must stay replayable so the user can continue from it)"
        (let [call-count (atom 0)]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                              (swap! call-count inc)
                                                              (mut/mock-llm-response
                                                               [{:type      :tool-input
                                                                 :id        "t1"
                                                                 :function  "search"
                                                                 :arguments {:query "test"}}
                                                                {:type :usage :model "m"
                                                                 :usage {:promptTokens 1 :completionTokens 64 :totalTokens 65}
                                                                 :finish-reason "length" :raw-finish-reason "max_tokens"}]))]
            (let [result (into [] (run-agent-loop
                                   {:messages   [{:role :user :content "Hi"}]
                                    :state      {}
                                    :profile-id :embedding_next
                                    :context    {}}))]
              (is (= 1 @call-count)
                  "does not iterate on a truncated turn despite the tool call")
              (is (not-any? #(= :error (:type %)) result)
                  "no error part — the client learns of the truncation via finishReason \"length\"")
              (is (some #(and (= :usage (:type %)) (= "length" (:finish-reason %))) result))
              (is (some #(= :data (:type %)) result)
                  "state data part still closes the turn")))))
      (testing "a turn whose stream failed stops the loop, even with a tool call present"
        (let [call-count (atom 0)]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                              (swap! call-count inc)
                                                              (mut/mock-llm-response
                                                               [{:type      :tool-input
                                                                 :id        "t1"
                                                                 :function  "search"
                                                                 :arguments {:query "test"}}
                                                                {:type :error :errorText "Overloaded"}]))]
            (let [result (into [] (run-agent-loop
                                   {:messages   [{:role :user :content "Hi"}]
                                    :state      {}
                                    :profile-id :embedding_next
                                    :context    {}}))]
              (is (= 1 @call-count))
              (is (= {:type :finish :finish-reason :error} (last result)))))))
      (testing "handles errors gracefully"
        (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                            (throw (ex-info "Mock error" {})))]
          (let [result (mt/with-log-level [metabase.metabot.agent.core :fatal]
                         (into [] (run-agent-loop
                                   {:messages   [{:role :user :content "Hi"}]
                                    :state      {}
                                    :profile-id :embedding_next
                                    :context    {}})))]
            ;; Should get error message
            (is (some #(= :error (:type %)) result))))))))

(deftest max-iterations-finish-reason-test
  (mt/as-admin
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (let [get-profile (mt/original-fn #'profiles/get-profile)
            call-count  (atom 0)
            tool-call   (fn [n]
                          [{:type      :tool-input
                            :id        (str "t" n)
                            :function  "search"
                            :arguments {}}])
            run-loop    (fn [responses]
                          (reset! call-count 0)
                          (mt/with-dynamic-fn-redefs [profiles/get-profile  (comp #(assoc % :max-iterations 2) get-profile)
                                                      openrouter/openrouter (fn [_]
                                                                              (let [n (swap! call-count inc)]
                                                                                (mut/mock-llm-response
                                                                                 ((nth responses (dec n)) n))))
                                                      metabot-search/search (constantly [])]
                            (mt/with-log-level [metabase.metabot.agent.core :warn]
                              (->> (run-agent-loop {:messages [{:role :user :content "Hi"}]
                                                    :profile-id :embedding_next})
                                   (into [])
                                   last))))]
        (testing "still calling tools at the cap"
          (let [finish (run-loop [tool-call tool-call])]
            (is (= 2 @call-count)
                "stops calling the LLM once the iteration cap is reached")
            (is (= {:type :finish :finish-reason :max-iterations} finish))))
        (testing "plain answer on the last allowed iteration is a normal stop"
          (let [finish (run-loop [tool-call (constantly [{:type :text :text "Done"}])])]
            (is (= 2 @call-count))
            (is (= {:type :finish :finish-reason :stop} finish))))))))

(def ^:private step-limit-text
  "Metabot reached its step limit before it could finish. Try a more specific request.")

(def ^:private read-calls
  "The name and arguments of a tool call that reads, for each profile that the step-limit tests run."
  {:document-generate-content ["list_available_fields" {:table_ids [] :model_ids [] :metric_ids []}]
   :sql                       ["list_snippets" {}]
   :internal                  ["search" {}]
   :slackbot                  ["search" {}]})

(defn- step-limit-turn!
  "Run a turn of `profile-id` whose model reads until a step limit of 2, each call reporting 100 prompt and 20
  completion tokens, and answers any later call with the stream `(last-response)` returns, which may throw. Return
  the requests that the model got and the turn's parts, which go through `xf` when given. Each reading call reports
  `step-finish-reason` when given."
  [profile-id last-response & {:keys [request-canceled-chan xf step-finish-reason] :or {xf identity}}]
  (let [get-profile          (mt/original-fn #'profiles/get-profile)
        [function arguments] (read-calls profile-id)
        requests             (atom [])]
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (mt/with-dynamic-fn-redefs [profiles/get-profile  (comp #(assoc % :max-iterations 2) get-profile)
                                  metabot-search/search (constantly [])
                                  snippets/list-native-query-snippets
                                  (constantly [])
                                  openrouter/openrouter (fn [request]
                                                          (let [n (count (swap! requests conj request))]
                                                            (if (<= n 2)
                                                              (mut/mock-llm-response
                                                               [{:type      :tool-input
                                                                 :id        (str "t" n)
                                                                 :function  function
                                                                 :arguments arguments}
                                                                (cond-> {:type  :usage
                                                                         :usage {:promptTokens     100
                                                                                 :completionTokens 20}}
                                                                  step-finish-reason
                                                                  (assoc :finish-reason step-finish-reason))])
                                                              (last-response))))]
        {:parts    (into [] xf (run-agent-loop
                                (cond-> {:messages   [{:role :user :content "Chart revenue by month"}]
                                         :profile-id profile-id
                                         :context    (if (= :slackbot profile-id) {:slack_channel_id "D0123"} {})}
                                  request-canceled-chan (assoc :request-canceled-chan request-canceled-chan))))
         :requests @requests}))))

(deftest step-limit-reply-test
  (mt/as-admin
    (testing "in a profile that requires a tool call, a turn at the step limit ends with the reply of one last call
             that can call no tool"
      (doseq [profile-id [:document-generate-content :sql]]
        (testing profile-id
          (let [reply "The customer table has no link to orders, so I couldn't chart revenue by customer segment."
                {:keys [parts requests]} (step-limit-turn! profile-id
                                                           #(mut/mock-llm-response [{:type :text :text reply}]))
                last-request             (last requests)]
            (is (= 3 (count requests)))
            (is (=? {:tool_choice "none" :tools seq} last-request))
            (is (=? {:role :user :content #(str/includes? % "step limit")} (last (:input last-request))))
            (is (= reply (str/join (keep #(when (= :text (:type %)) (:text %)) parts))))
            (is (not-any? #(contains? % :origin) (filter #(= :text (:type %)) parts))
                "the reply from the LLM has no `:origin`")
            (is (=? [{:type :text}
                     {:type :data :data-type "state"}
                     {:type :finish :finish-reason :max-iterations}]
                    (take-last 3 parts)))))))
    (testing "the web chat and Slack profiles end at the step limit with no other call"
      (doseq [profile-id [:internal :slackbot]]
        (testing profile-id
          (let [{:keys [parts requests]} (step-limit-turn! profile-id
                                                           #(mut/mock-llm-response [{:type :text :text "Unexpected"}]))]
            (is (= 2 (count requests)))
            (is (=? [{:type :tool-output}
                     {:type :data :data-type "state"}
                     {:type :finish :finish-reason :max-iterations}]
                    (take-last 3 parts)))))))))

(defn- thinking-response
  "A last response that thinks for three empty deltas, then replies. `on-chunk` is called with the index of each chunk
  before it is sent."
  [on-chunk]
  (let [chunks (concat [{:type :start :messageId "m3"}
                        {:type :reasoning-start :id "r1"}]
                       (repeat 3 {:type :reasoning-delta :id "r1" :delta ""})
                       [{:type :reasoning-end :id "r1"}
                        {:type :text-start :id "x1"}
                        {:type :text-delta :id "x1" :delta "I couldn't finish."}
                        {:type :text-end :id "x1"}])]
    (eduction (map-indexed (fn [i chunk] (on-chunk i) chunk)) chunks)))

(def ^:private empty-reasoning?
  (every-pred #(= :reasoning (:type %)) #(= "" (:text %))))

(deftest step-limit-reply-keepalive-test
  (mt/as-admin
    (testing "while the last call thinks, the consumer gets empty reasoning parts, so a proxy sees traffic"
      (let [received (atom 0)
            at-chunk (atom {})
            {:keys [parts]} (step-limit-turn! :sql
                                              #(thinking-response (fn [i] (swap! at-chunk assoc i @received)))
                                              :xf (map (fn [part]
                                                         (when (empty-reasoning? part)
                                                           (swap! received inc))
                                                         part)))]
        (is (< (@at-chunk 2) (@at-chunk 3) (@at-chunk 4) (@at-chunk 5)))
        (is (= "I couldn't finish." (str/join (keep #(when (= :text (:type %)) (:text %)) parts))))))
    (testing "the last call stops when the consumer stops"
      (let [chunks-sent (atom 0)
            {:keys [parts requests]} (step-limit-turn! :sql
                                                       #(thinking-response (fn [_] (swap! chunks-sent inc)))
                                                       :xf (take-while (complement empty-reasoning?)))]
        (is (= 3 (count requests)))
        (is (< @chunks-sent 5))
        (is (not-any? #(#{:text :finish} (:type %)) parts))))))

(deftest step-limit-reply-input-test
  (mt/as-admin
    (testing "the last call of a turn at its step limit sends what the previous call sent, then the new step and the
             instruction, and does not build the history again"
      (let [build-history (mt/original-fn #'messages/build-message-history)
            builds        (atom 0)
            {:keys [requests]}
            (mt/with-dynamic-fn-redefs [messages/build-message-history (fn [& args]
                                                                         (swap! builds inc)
                                                                         (apply build-history args))]
              (step-limit-turn! :document-generate-content
                                #(mut/mock-llm-response [{:type :text :text "The orders table has no revenue."}])))
            [_ {input-2 :input} {input-3 :input}] requests
            added (drop (count input-2) input-3)]
        (is (= [1 3] [@builds (count requests)]))
        (is (= input-2 (take (count input-2) input-3)))
        (is (= 3 (count added)))
        (is (=? [{:type :tool-input :id "t2"}
                 {:type :tool-output :id "t2"}
                 {:role :user :content #(str/includes? % "step limit")}]
                added))))))

(deftest step-limit-reply-fallback-test
  (mt/as-admin
    (testing "a last call that fails, throws or answers with no text leaves the fixed reply"
      (doseq [[ending last-response] [["fails" #(mut/mock-llm-response [{:type :error :errorText "Overloaded"}])]
                                      ["throws" #(throw (ex-info "The provider closed the stream" {}))]
                                      ["answers with no text" #(mut/mock-llm-response [])]]]
        (testing ending
          (let [{:keys [parts requests]} (mt/with-log-level [metabase.metabot.agent.core :fatal]
                                           (step-limit-turn! :document-generate-content last-response))]
            (is (= 3 (count requests)))
            (is (=? [{:type :text :text step-limit-text :origin :agent-loop}
                     {:type :data :data-type "state"}
                     {:type :finish :finish-reason :max-iterations}]
                    (take-last 3 parts)))
            (is (not-any? #(= :error (:type %)) parts)
                "the last call's failure is not the turn's")))))
    (testing "a canceled request makes no last call"
      (let [canceled (a/promise-chan)]
        (a/>!! canceled true)
        (let [{:keys [parts requests]} (step-limit-turn! :document-generate-content
                                                         #(mut/mock-llm-response [{:type :text :text "Unexpected"}])
                                                         :request-canceled-chan canceled)]
          (is (= 2 (count requests)))
          (is (=? {:type :text :text step-limit-text :origin :agent-loop}
                  (last (filter #(= :text (:type %)) parts)))))))))

(deftest step-limit-reply-usage-test
  (testing "the usage that the last call reports before its stream breaks counts toward the turn's saved usage"
    (mt/as-admin
      (let [broken-stream   #(eduction (openrouter/openrouter->aisdk-chunks-xf)
                                       (chat-completions/usage-once
                                        (reify clojure.lang.IReduceInit
                                          (reduce [_ rf init]
                                            (rf init {:usage {:prompt_tokens 700 :completion_tokens 30}})
                                            (throw (java.io.IOException. "Connection reset after the usage chunk"))))))
            {:keys [parts]} (mt/with-log-level [metabase.metabot.agent.core :fatal]
                              (step-limit-turn! :document-generate-content broken-stream))]
        (is (=? {:type :text :text step-limit-text}
                (last (filter #(= :text (:type %)) parts))))
        (is (= {test-provider {:prompt 900 :completion 70}}
               (metabot.persistence/extract-usage parts)))
        (is (= 730 (metabot.persistence/extract-context-tokens parts)))))))

(defn- llm-span-usages
  "The `:ai/usage` of each `llm` span in `spans`, in the order of the iterations."
  [spans]
  (->> (map :attributes spans)
       (sort-by :ai/iteration)
       (map :ai/usage)))

(deftest step-limit-reply-eval-usage-test
  (testing "the last call of a turn at its step limit has its own usage on its eval span, and the turn has the sum"
    (mt/as-admin
      (let [reply           #(mut/mock-llm-response [{:type :text :text "The customer table has no link to orders."}
                                                     {:type  :usage
                                                      :usage {:promptTokens 700 :completionTokens 30}}])
            {:keys [trace]} (ait/capturing (step-limit-turn! :document-generate-content reply))
            turn            (first trace)]
        (is (= [{test-provider {:promptTokens 100 :completionTokens 20}}
                {test-provider {:promptTokens 100 :completionTokens 20}}
                {test-provider {:promptTokens 700 :completionTokens 30}}]
               (llm-span-usages (:children turn))))
        (is (= {test-provider {:promptTokens 900 :completionTokens 70}}
               (get-in turn [:attributes :ai/usage])))))))

(def ^:private partial-reply
  "The text that the last call streams before it stops."
  "I couldn't chart revenue by customer segment because")

(defn- claude-stream
  "A Claude stream of [[partial-reply]] that stops with `stop-reason`, through the Claude adapter."
  [stop-reason]
  (eduction (claude/claude->aisdk-chunks-xf)
            [{:type "message_start" :message {:id "msg-1" :usage {:input_tokens 50 :output_tokens 0}}}
             {:type "content_block_start" :index 0 :content_block {:type "text" :text ""}}
             {:type "content_block_delta" :index 0 :delta {:type "text_delta" :text partial-reply}}
             {:type "content_block_stop" :index 0}
             {:type "message_delta" :delta {:stop_reason stop-reason} :usage {:output_tokens 8}}
             {:type "message_stop"}]))

(defn- chat-completions-stream
  "A Chat Completions stream of [[partial-reply]] that stops with `finish-reason`, through `xf`."
  [xf finish-reason]
  (eduction xf
            [{:id "msg-1" :choices [{:delta {:content partial-reply}}]}
             {:id      "msg-1"
              :choices [{:delta {} :finish_reason finish-reason}]
              :usage   {:prompt_tokens 50 :completion_tokens 8}}]))

(deftest step-limit-reply-stop-reason-test
  (mt/as-admin
    (doseq [[label stream reply]
            [["a Claude refusal" (claude-stream "refusal") step-limit-text]
             ["a Gemini recitation stop"
              (eduction (gemini/->aisdk-chunks-xf)
                        [{:responseId "msg-1"
                          :candidates [{:content {:role "model" :parts [{:text partial-reply}]}}]}
                         {:candidates    [{:finishReason "RECITATION"}]
                          :usageMetadata {:promptTokenCount 50 :candidatesTokenCount 8 :totalTokenCount 58}}])
              step-limit-text]
             ["an OpenAI content filter"
              (eduction (openai/openai->aisdk-chunks-xf)
                        [{:type "response.output_item.added" :item {:type "message" :id "out-1"}}
                         {:type "response.content_part.added" :item_id "out-1" :part {:type "output_text" :text ""}}
                         {:type "response.output_text.delta" :item_id "out-1" :delta partial-reply}
                         {:type     "response.incomplete"
                          :response {:id                 "msg-1"
                                     :incomplete_details {:reason "content_filter"}
                                     :usage              {:input_tokens 50 :output_tokens 8 :total_tokens 58}}}])
              step-limit-text]
             ["a Chat Completions content filter"
              (chat-completions-stream (chat-completions/chat-completions->aisdk-chunks-xf) "content_filter")
              step-limit-text]
             ["a Z.AI sensitive-content stop" (chat-completions-stream (zai/zai->aisdk-chunks-xf) "sensitive")
              step-limit-text]
             ["a stop reason the adapter doesn't know"
              (chat-completions-stream (chat-completions/chat-completions->aisdk-chunks-xf)
                                       "insufficient_system_resource")
              step-limit-text]
             ["a Z.AI network error" (chat-completions-stream (zai/zai->aisdk-chunks-xf) "network_error")
              step-limit-text]
             ["a normal Claude stop" (claude-stream "end_turn") partial-reply]]]
      (testing label
        (let [{:keys [parts]} (mt/with-log-level [metabase.metabot.agent.core :fatal]
                                (step-limit-turn! :document-generate-content (constantly stream)))]
          (is (= reply (str/join (keep #(when (= :text (:type %)) (:text %)) parts))))
          (is (= {test-provider {:prompt 250 :completion 48}}
                 (metabot.persistence/extract-usage parts)))
          (is (not-any? #(= :error (:type %)) parts))
          (is (= {:type :finish :finish-reason :max-iterations} (last parts))))))))

(deftest step-limit-reply-cut-short-finish-reason-test
  (mt/as-admin
    (testing "when the last call is cut short, the turn's finish reason is the step limit, since the fixed reply is whole"
      (doseq [stop-reason        ["max_tokens" "refusal"]
              step-finish-reason ["tool-calls" "content-filter"]]
        (testing (str stop-reason " after a step that ended with " step-finish-reason)
          (let [{:keys [parts]} (mt/with-log-level [metabase.metabot.agent.core :fatal]
                                  (step-limit-turn! :sql #(claude-stream stop-reason)
                                                    :step-finish-reason step-finish-reason))
                sse-lines       (into [] (self.core/parts->aisdk-sse-xf) parts)]
            (is (= step-limit-text (str/join (keep #(when (= :text (:type %)) (:text %)) parts))))
            (testing "in the live stream"
              (is (some #(str/includes? % "\"finishReason\":\"tool-calls\"") sse-lines)))
            (testing "in the saved turn"
              (is (= "tool-calls" (self.core/parts->incomplete-finish-reason parts)))
              (is (= stop-reason (self.core/parts->raw-finish-reason parts))))))))))

(deftest step-limit-reply-input-failure-test
  (testing "a failure while the last call's input is built leaves the fixed reply and the earlier usage"
    (mt/as-admin
      (let [build-history (mt/original-fn #'messages/build-message-history)
            steps->parts  (mt/original-fn #'messages/steps->parts)
            builds        (atom 0)
            conversions   (atom 0)
            {:keys [parts requests]}
            (mt/with-dynamic-fn-redefs [messages/build-message-history (fn [& args]
                                                                         (swap! builds inc)
                                                                         (apply build-history args))
                                        ;; The first call converts the steps of the history it builds, the second
                                        ;; the step added since, and the third, the call at the step limit, fails.
                                        messages/steps->parts           (fn [steps]
                                                                          (if (= 3 (swap! conversions inc))
                                                                            (throw (ex-info "A step can't be converted" {}))
                                                                            (steps->parts steps)))]
              (mt/with-log-level [metabase.metabot.agent.core :fatal]
                (step-limit-turn! :document-generate-content
                                  #(mut/mock-llm-response [{:type :text :text "Unexpected"}]))))]
        (is (= [1 3 2] [@builds @conversions (count requests)]))
        (is (=? [{:type :text :text step-limit-text}
                 {:type :data :data-type "state"}
                 {:type :finish :finish-reason :max-iterations}]
                (take-last 3 parts)))
        (is (= {test-provider {:prompt 200 :completion 40}}
               (metabot.persistence/extract-usage parts)))
        (is (not-any? #(= :error (:type %)) parts))))))

;; Note: build-messages-for-llm is now internal to call-llm
;; Message building is tested via messages_test.clj

(deftest seed-state-test
  (testing "seeds queries from user_is_viewing context"
    (let [context {:user_is_viewing [{:type "native"
                                      :id "query-123"
                                      :query {:database 1 :type :query :query {:source-table 1}}}]}
          seeded (#'agent/seed-state {} context)]
      (is (contains? (get seeded :queries) "query-123"))))
  (testing "does not seed native SQL string queries"
    (let [context {:user_is_viewing [{:type "native"
                                      :id "query-456"
                                      :query "SELECT * FROM users"}]}
          seeded (#'agent/seed-state {} context)]
      (is (empty? (get seeded :queries)))))
  (testing "ignores viewing items without ids or queries"
    (let [context {:user_is_viewing [{:type "native" :query {:database 1}}
                                     {:type "adhoc" :id "no-query"}]}
          seeded (#'agent/seed-state {} context)]
      (is (empty? (get seeded :queries))))))

;; Note: stream-parts! and finalize-stream! are now internal to run-agent-loop.
;; Link resolution is tested via streaming/post-process-xf in streaming_test.clj.
;; Here we test the full agent loop behavior.

(deftest integration-run-agent-loop-test
  (mt/as-admin
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (testing "runs full agent loop without external calls"
        (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_]
                                                            (mut/mock-llm-response
                                                             [{:type :text :text "Test response"}]))]
          (let [result (into [] (run-agent-loop
                                 {:messages   [{:role :user :content "Hello"}]
                                  :state      {}
                                  :profile-id :embedding_next
                                  :context    {}}))]
            ;; Verify basic structure
            (is (pos? (count result)))
            ;; Should have text part
            (is (some #(= :text (:type %)) result))
            ;; Should have state data part
            (is (some #(and (= :data (:type %))
                            (map? (:data %)))
                      result))))))))

;;; Query and Chart extraction tests

(deftest extract-queries-test
  (testing "extracts queries from tool output parts"
    (let [query {:database 1 :type :query :query {:source-table 1}}
          parts [{:type :tool-output
                  :id "t1"
                  :function "query_model"
                  :result {:structured-output {:query-id "q-123"
                                               :query query
                                               :result-columns []}}}]
          memory {:state {:queries {} :charts {}}}
          updated (#'agent/extract-queries memory parts)]
      (is (= query (get-in (memory/get-state updated) [:queries "q-123"])))))
  (testing "ignores parts without structured-output"
    (let [parts [{:type :tool-output
                  :id "t1"
                  :function "search"
                  :result {:output "no results"}}]
          memory {:state {:queries {} :charts {}}}
          updated (#'agent/extract-queries memory parts)]
      (is (empty? (:queries (memory/get-state updated))))))
  (testing "ignores non-tool-output parts"
    (let [parts [{:type :text :text "hello"}
                 {:type :tool-input :id "t1" :function "search"}]
          memory {:state {:queries {} :charts {}}}
          updated (#'agent/extract-queries memory parts)]
      (is (empty? (:queries (memory/get-state updated)))))))

(deftest extract-charts-uses-the-query-memory-holds-test
  (testing "a chart shows the query memory holds under its id, as edited later in the same response"
    (let [query  (lib/query meta/metadata-provider (meta/table-metadata :orders))
          edited (lib/query meta/metadata-provider (meta/table-metadata :products))
          parts  [{:type     :tool-output
                   :id       "t1"
                   :function "create_chart"
                   :result   {:structured-output {:chart-id "c-456" :query-id "q-123" :query query :chart-type :bar}}}]
          memory {:state {:queries {"q-123" edited} :charts {}}}]
      (is (= [edited]
             (get-in (memory/get-state (#'agent/extract-charts memory parts)) [:charts "c-456" :queries]))))))

(deftest extract-charts-test
  (testing "extracts charts from tool output parts"
    (let [query (lib/query meta/metadata-provider (meta/table-metadata :orders))
          chart-data {:chart-id "c-456"
                      :query-id "q-123"
                      :query query
                      :chart-type :bar}
          parts [{:type :tool-output
                  :id "t1"
                  :function "create_chart"
                  :result {:structured-output chart-data}}]
          memory {:state {:queries {} :charts {}}}
          updated (#'agent/extract-charts memory parts)]
      (is (= {:chart_id "c-456"
              :query_id "q-123"
              :queries [query]
              :visualization_settings {:chart_type :bar}} (get-in (memory/get-state updated) [:charts "c-456"])))))
  (testing "ignores parts without chart-id"
    (let [parts [{:type :tool-output
                  :id "t1"
                  :function "search"
                  :result {:structured-output {:data []}}}]
          memory {:state {:queries {} :charts {}}}
          updated (#'agent/extract-charts memory parts)]
      (is (empty? (:charts (memory/get-state updated))))))
  (testing "merges onto an existing chart entry instead of replacing it"
    ;; Regression: edit-chart-tool writes the full edited chart (including
    ;; :image_base_64/:timeline_events/:chart_config carried over from the source
    ;; chart) into memory before update-memory runs extract-charts over the same
    ;; tool's structured-output. A full replace here would wipe those fields back
    ;; out even though the tool-output never claimed to know about them.
    (let [query (lib/query meta/metadata-provider (meta/table-metadata :orders))
          chart-data {:chart-id "c-456"
                      :query-id "q-123"
                      :query query
                      :chart-type :bar}
          parts [{:type :tool-output
                  :id "t1"
                  :function "edit_chart"
                  :result {:structured-output chart-data}}]
          memory {:state {:queries {}
                          :charts {"c-456" {:chart_id "c-456"
                                            :query_id "q-123"
                                            :queries [query]
                                            :image_base_64 "abc123"
                                            :timeline_events []
                                            :chart_config {:some "config"}
                                            :visualization_settings {:chart_type :pie}}}}}
          updated (#'agent/extract-charts memory parts)]
      (is (= {:chart_id "c-456"
              :query_id "q-123"
              :queries [query]
              :image_base_64 "abc123"
              :timeline_events []
              :chart_config {:some "config"}
              :visualization_settings {:chart_type :bar}}
             (get-in (memory/get-state updated) [:charts "c-456"]))))))

;;; ===================== Integration Tests =====================
;;;
;;; These tests exercise the full agent loop across multiple iterations
;;; with tool calls, state management, and realistic scenarios.

(defn scripted-claude
  "Create a mock claude fn that returns responses in sequence.
  Each response is a vector of parts (e.g., [{:type :text :text \"Hi\"}]).

  Usage:
    (with-redefs [openrouter/openrouter (scripted-claude
                                [[{:type :tool-input :function \"search\" ...}]
                                 [{:type :text :text \"Found it\"}]])]
      ...)"
  [responses]
  (let [idx (atom 0)]
    (fn [_opts]
      (let [i        @idx
            response (get responses i)]
        (swap! idx inc)
        (if response
          (mut/mock-llm-response response)
          ;; Fallback: return empty text to terminate loop
          (mut/mock-llm-response [{:type :text :text ""}]))))))

(deftest integration-search-query-chart-flow-test
  (mt/as-admin
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (testing "Scenario 1: Search → Query → Chart (multi-turn happy path)"
        ;; User asks: "Show me the first 10 orders"
        ;; - Iteration 1: LLM calls search tool to find orders table
        ;; - Iteration 2: LLM calls construct_notebook_query to create a raw query
        ;; - Iteration 3: LLM returns text with chart link
        ;;
        ;; We use real tools with only the search backend and LLM mocked.
        ;; The construct_notebook_query tool runs real query construction against test DB.
        ;; We use a simple "raw" query type that doesn't require field IDs.
        (mt/with-current-user (mt/user->id :crowberto)
          (let [orders-table-id (mt/id :orders)
                ;; Look up database + schema + table name so we can write the portable FK
                ;; that the representations-format construct_notebook_query expects.
                orders-table    (t2/select-one :model/Table :id orders-table-id)
                db-name         (t2/select-one-fn :name :model/Database :id (mt/id))
                orders-fk        [db-name (:schema orders-table) (:name orders-table)]
                external-query  {:lib/type "mbql/query"
                                 :database db-name
                                 :stages   [{:lib/type     "mbql.stage/mbql"
                                             :source-table orders-fk
                                             :limit        10}]}
                ;; Track LLM calls
                llm-call-count  (atom 0)
                ;; Scripted LLM responses - uses real table ID from test DB
                llm-responses
                [;; Iteration 1: Search for orders table
                 [{:type :start :id "msg-1"}
                  {:type      :tool-input
                   :id        "call-search-1"
                   :function  "search"
                   :arguments {:semantic_queries ["orders table"]
                               :keyword_queries  ["orders"]
                               :entity_types     ["table"]}}
                  {:type :usage :usage {:promptTokens 100 :completionTokens 20} :model "test" :id "msg-1"}]
                 ;; Iteration 2: Construct a simple query via the representations YAML format
                 [{:type :start :id "msg-2"}
                  {:type      :tool-input
                   :id        "call-construct-1"
                   :function  "construct_notebook_query"
                   :arguments {:reasoning     "User wants to see orders"
                               :query         external-query
                               :title         "First 10 orders"
                               :description   "The first 10 orders."
                               :visualization {:chart_type "table"}}}
                  {:type :usage :usage {:promptTokens 200 :completionTokens 30} :model "test" :id "msg-2"}]
                 ;; Iteration 3: Final text response
                 [{:type :start :id "msg-3"}
                  {:type :text
                   :text "Here are the first 10 orders from the orders table."}
                  {:type :usage :usage {:promptTokens 300 :completionTokens 10} :model "test" :id "msg-3"}]]]
            ;; Mock only openrouter/openrouter (LLM) and metabot-search/search (search backend)
            ;; Everything else runs real code
            (mt/with-dynamic-fn-redefs [openrouter/openrouter           (fn [_opts]
                                                                          (let [n (swap! llm-call-count inc)]
                                                                            (mut/mock-llm-response (get llm-responses (dec n) []))))
                                        metabot-search/search (fn [_args]
                                                                [{:id           orders-table-id
                                                                  :type         "table"
                                                                  :name         "orders"
                                                                  :display_name "Orders"
                                                                  :description  "This is a confirmed order for a product from a user."
                                                                  :database_id  (mt/id)}])]
              (testing "Should successfully go through 3 iterations"
                (is (=? [{:type :start}
                         {:type :tool-input :function "search"}
                         ;; Cumulative usage after iteration 1: 100 prompt, 20 completion
                         {:type :usage :usage {:promptTokens 100 :completionTokens 20}}
                         {:type     :tool-output
                          :function "search"
                          :result   {:structured-output {:total_count 1}}}
                         {:type :data :data-type "search_results"}
                         {:type :start}
                         {:type :tool-input :function "construct_notebook_query"}
                         ;; Cumulative usage after iteration 2: 100+200=300 prompt, 20+30=50 completion
                         {:type :usage :usage {:promptTokens 300 :completionTokens 50}}
                         ;; references real db id
                         {:type     :tool-output
                          :function "construct_notebook_query"
                          :result   {:structured-output {:query {:database (mt/id)}}}}
                         {:type :data :data-type "generated_entity"}
                         {:type :start}
                         ;; has final text part
                         {:type :text}
                         ;; Cumulative usage after iteration 3: 300+300=600 prompt, 50+10=60 completion
                         {:type :usage :usage {:promptTokens 600 :completionTokens 60}}
                         {:type      :data
                          :data-type "state"
                          :data      {:queries map?
                                      :charts  map?}}
                         {:type :finish :finish-reason :stop}]
                        (mt/with-log-level [metabase.metabot.agent.core :warn]
                          (into [] (streaming/combine-text-parts-xf)
                                (run-agent-loop
                                 {:messages   [{:role    :user
                                                :content "Show me the first 10 orders"}]
                                  :state      {}
                                  :profile-id :internal
                                  :context    {}}))))))
              (testing "should complete 3 LLM iterations"
                (is (= 3 @llm-call-count)
                    "Should have exactly 3 LLM calls (search, construct, final text)")))))))))

(defn- chat-completions-chunks
  "Raw Chat Completions stream chunks for one assistant turn: a tool call when `tool-call` is given, text otherwise."
  [message-id {:keys [tool-call text]}]
  [{:id      message-id
    :model   "anthropic/claude-haiku-4-5"
    :choices [{:index 0
               :delta (if tool-call
                        {:tool_calls [{:index    0
                                       :id       (:id tool-call)
                                       :type     "function"
                                       :function {:name      (:name tool-call)
                                                  :arguments (json/encode (:arguments tool-call))}}]}
                        {:content text})}]}
   {:id      message-id
    :choices [{:index 0 :delta {} :finish_reason (if tool-call "tool_calls" "stop")}]}])

(deftest replayed-tool-history-reaches-the-provider-adapter-test
  (testing "a tool call's replayed parts, with their tool-owned result payloads, pass the adapter's request schema"
    (mt/as-admin
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (let [requests  (atom [])
              responses [(chat-completions-chunks "chatcmpl-1"
                                                  {:tool-call {:id        "call-search-1"
                                                               :name      "search"
                                                               :arguments {:semantic_queries ["orders table"]
                                                                           :keyword_queries  ["orders"]
                                                                           :entity_types     ["table"]}}})
                         (chat-completions-chunks "chatcmpl-2" {:text "The orders table has what you need."})]]
          (mt/with-dynamic-fn-redefs [self.core/sse-reducible identity
                                      http/request            (fn [req]
                                                                (let [n (count (swap! requests conj req))]
                                                                  {:status 200 :body (get responses (dec n) [])}))
                                      metabot-search/search   (fn [_args]
                                                                [{:id               (mt/id :orders)
                                                                  :type             "table"
                                                                  :name             "ORDERS"
                                                                  :display_name     "Orders"
                                                                  :description      "Confirmed orders."
                                                                  :database_id      (mt/id)
                                                                  :database_schema  "PUBLIC"
                                                                  :moderated_status nil
                                                                  :collection       {:id nil :name nil}}])]
            (let [result      (mt/with-log-level [metabase.metabot.agent.core :fatal]
                                (into [] (run-agent-loop
                                          {:messages   [{:role :user :content "Where are the orders?"}]
                                           :state      {}
                                           :profile-id :internal
                                           :context    {}})))
                  replay-body (some-> (second @requests) :body json/decode+kw)]
              (is (= [] (filterv #(= :error (:type %)) result)))
              (is (=? {:type :tool-output :function "search" :duration-ms number?}
                      (first (filter #(= :tool-output (:type %)) result))))
              (is (= 2 (count @requests)))
              ;; `test-provider` is a Claude model on OpenRouter, which sends each message as text blocks.
              (is (=? [{:role       "assistant"
                        :tool_calls [{:id "call-search-1" :function {:name "search"}}]}
                       {:role "tool" :tool_call_id "call-search-1" :content [{:type "text" :text string?}]}]
                      (filterv #(or (:tool_calls %) (= "tool" (:role %))) (:messages replay-body))))
              (is (=? {:type :text :text "The orders table has what you need."}
                      (last (filter #(= :text (:type %)) result)))))))))))

(deftest next-call-ends-on-the-tool-result-test
  (testing "even when the text before the tool call ends like the start of a link"
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (let [call-count (atom 0)
            next-input (atom nil)]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [{:keys [input]}]
                                                            (if (= 1 (swap! call-count inc))
                                                              (mut/mock-llm-response
                                                               [{:type :text :id "t1" :text "Looking up [Orders"}
                                                                {:type      :tool-input
                                                                 :id        "call-1"
                                                                 :function  "search"
                                                                 :arguments {:keyword_queries ["orders"]}}])
                                                              (do (reset! next-input input)
                                                                  (mut/mock-llm-response [{:type :text :text "Found it."}]))))
                                    metabot-search/search (constantly [])]
          (run-agent-loop! {:messages   [{:role :user :content "Show me orders"}]
                            :state      {}
                            :profile-id :internal
                            :context    {}})
          (is (=? {:type :tool-output :id "call-1"} (last @next-input))))))))

(deftest next-call-replays-link-split-by-reasoning-test
  (testing "reasoning between two text parts preserves the link and the tool result ends the next input"
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (let [call-count (atom 0)
            next-input (atom nil)]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [{:keys [input]}]
                                                            (if (= 1 (swap! call-count inc))
                                                              [{:type :text-start :id "t1"}
                                                               {:type :text-delta :id "t1" :delta "Looking up [Ord"}
                                                               {:type :text-end :id "t1"}
                                                               {:type :reasoning-start :id "r1"}
                                                               {:type :reasoning-delta :id "r1" :delta "Thinking"}
                                                               {:type :reasoning-end :id "r1"}
                                                               {:type :text-start :id "t2"}
                                                               {:type :text-delta :id "t2" :delta "ers](metabase://model/1)"}
                                                               {:type :text-end :id "t2"}
                                                               {:type :tool-input-start :toolCallId "call-1" :toolName "search"}
                                                               {:type           :tool-input-delta
                                                                :toolCallId     "call-1"
                                                                :inputTextDelta (json/encode {:keyword_queries ["orders"]})}
                                                               {:type :tool-input-available :toolCallId "call-1" :toolName "search"}]
                                                              (do (reset! next-input input)
                                                                  (mut/mock-llm-response [{:type :text :text "Found it."}]))))
                                    metabot-search/search (constantly [])]
          (run-agent-loop! {:messages   [{:role :user :content "Show me orders"}]
                            :state      {}
                            :profile-id :internal
                            :context    {}})
          (is (=? [{:type :text :id "t1" :text "Looking up "}
                   {:type :reasoning :id "r1" :text "Thinking"}
                   {:type :text :id "t2" :text "[Orders](metabase://model/1)"}
                   {:type :tool-input :id "call-1" :function "search" :arguments {:keyword_queries ["orders"]}}
                   {:type :tool-output :id "call-1" :function "search"}]
                  (filterv :type @next-input)))
          (is (=? {:type :tool-output :id "call-1"} (last @next-input))))))))

(deftest later-calls-resend-what-the-turn-already-sent-test
  (testing "edits made during a turn don't change the system prompt, tools or messages its earlier calls sent"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Ops original"}]
      (mt/as-admin
        (mt/with-premium-features #{:ai-controls}
          (mt/with-temporary-setting-values [llm-providers              llm.tu/default-connections
                                             llm-metabot-provider       "anthropic/claude-opus-5-5"
                                             metabot-chat-system-prompt "Use British spelling."]
            (let [requests        (atom [])
                  semantic-search (atom true)]
              (mt/with-dynamic-fn-redefs [features/feature-available? (fn [_] @semantic-search)
                                          claude/claude
                                          (fn [opts]
                                            (if (= 1 (count (swap! requests conj (claude/claude-request-body opts))))
                                              (do (t2/update! :model/Dashboard :id dashboard-id {:name "Ops updated"})
                                                  (metabot.settings/metabot-chat-system-prompt! "Use American spelling.")
                                                  (reset! semantic-search false)
                                                  (mut/mock-llm-response [{:type      :tool-input
                                                                           :id        "call-1"
                                                                           :function  "load_skill"
                                                                           :arguments
                                                                           {:ids ["construct-notebook-query-core"]}}]))
                                              (mut/mock-llm-response [{:type :text :text "Done."}])))]
                (run-agent-loop! {:messages   [{:role :user :content "Help me with this dashboard."}]
                                  :state      {}
                                  :profile-id :internal
                                  :context    {:current_user_time "2026-10-05T12:00:00Z"
                                               :user_is_viewing   [{:type "dashboard" :id dashboard-id}]}})
                (let [[{system-1 :system tools-1 :tools messages-1 :messages}
                       {system-2 :system tools-2 :tools messages-2 :messages}] @requests]
                  (is (str/includes? (pr-str system-1) "Use British spelling."))
                  (is (str/includes? (pr-str tools-1) "semantic_queries"))
                  (is (str/includes? (pr-str messages-1) "Ops original"))
                  (is (= system-1 system-2))
                  (is (= tools-1 tools-2))
                  (is (= messages-1 (take (count messages-1) messages-2)))
                  (is (=? [{:role "assistant" :content [{:type "tool_use" :name "load_skill"}]}
                           {:role "user" :content [{:type "tool_result"}]}]
                          (drop (count messages-1) messages-2))))))))))))

(deftest later-calls-do-not-render-the-context-again-test
  (testing "only the first call of a turn renders the context, and each later call sends what the previous call sent,
           then the new steps"
    (doseq [[case-name context preload?]
            [["without a SQL dialect"
              {:current_user_time "2026-10-05T12:00:00Z"}
              false]
             ["with a SQL dialect preload"
              {:current_user_time "2026-10-05T12:00:00Z"
               :capabilities      ["permission:write_sql_queries"]
               :user_is_viewing   [{:type       "adhoc"
                                    :sql_engine "postgres"
                                    :query      (lib/native-query (mt/metadata-provider) "SELECT 1")}]}
              true]]]
      (testing case-name
        (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                           llm-metabot-provider test-provider]
          (let [inputs      (atom [])
                renders     (atom 0)
                orig-render (mt/original-fn #'user-context/enrich-context-for-template)]
            (mt/with-dynamic-fn-redefs [user-context/enrich-context-for-template
                                        (fn [ctx] (swap! renders inc) (orig-render ctx))
                                        openrouter/openrouter
                                        (fn [{:keys [input]}]
                                          (mut/mock-llm-response
                                           ;; The links fill the registry, so the tails of calls 2 and 3 go
                                           ;; through a real inversion.
                                           (case (count (swap! inputs conj input))
                                             1 [{:type :text :text "See [Orders](metabase://model/1)."}
                                                {:type      :tool-input
                                                 :id        "call-1"
                                                 :function  "search"
                                                 :arguments {:keyword_queries ["orders"]}}]
                                             2 [{:type :text :text "See [Ops](metabase://dashboard/2)."}
                                                {:type      :tool-input
                                                 :id        "call-2"
                                                 :function  "search"
                                                 :arguments {:keyword_queries ["people"]}}]
                                             [{:type :text :text "Found them."}])))
                                        metabot-search/search (constantly [])]
              (run-agent-loop! {:messages   [{:role :user :content "Show me orders and people"}]
                                :state      {}
                                :profile-id :internal
                                :context    context})
              (let [[input-1 input-2 input-3] @inputs]
                (is (= 3 (count @inputs)))
                (is (= 1 @renders))
                (is (= preload? (boolean (some #(= "load_skill" (:function %)) input-1))))
                (is (= input-1 (take (count input-1) input-2)))
                (is (= input-2 (take (count input-2) input-3)))
                (is (=? [{:type :text :text "See [Orders](metabase://model/1)."}
                         {:type :tool-input :id "call-1" :function "search" :arguments {:keyword_queries ["orders"]}}
                         {:type     :tool-output
                          :id       "call-1"
                          :function "search"
                          :result   {:structured-output {:result-type :search}}}]
                        (drop (count input-1) input-2)))
                (is (=? [{:type :text :text "See [Ops](metabase://dashboard/2)."}
                         {:type :tool-input :id "call-2" :function "search" :arguments {:keyword_queries ["people"]}}
                         {:type     :tool-output
                          :id       "call-2"
                          :function "search"
                          :result   {:structured-output {:result-type :search}}}]
                        (drop (count input-2) input-3)))))))))))

(deftest eval-tracing-nesting-test
  (testing "capture-reducible over the real agent loop builds a turn -> llm -> tool span tree"
    ;; This exercises the cross-module wiring the ai-tracing docstrings promise: the turn/llm spans
    ;; are opened in metabase.metabot.agent.core, the tool span in metabase.metabot.self.core, and
    ;; the tool runs on the virtual-thread executor — so this also proves *parent* is conveyed across
    ;; `bound-fn*` into the tool thread. Only the LLM + search backend are mocked; everything else is
    ;; real. `capture-reducible` binds the capture unconditionally (ignores MB_AI_EVAL_CAPTURE), and
    ;; we redef `emit!` to a no-op so the test never writes a per-session JSONL file.
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (let [llm-call-count (atom 0)
              llm-responses  [;; Iteration 1: call the search tool (produces a real tool span)
                              [{:type :start :id "msg-1"}
                               {:type      :tool-input
                                :id        "call-search-1"
                                :function  "search"
                                :arguments {:semantic_queries ["orders table"]
                                            :keyword_queries  ["orders"]
                                            :entity_types     ["table"]}}
                               {:type :usage :usage {:promptTokens 100 :completionTokens 20}
                                :model "test" :id "msg-1"}]
                              ;; Iteration 2: final text (no tool)
                              [{:type :start :id "msg-2"}
                               {:type :text :text "Here are your orders."}
                               {:type :usage :usage {:promptTokens 200 :completionTokens 10}
                                :model "test" :id "msg-2"}]]]
          (mt/with-dynamic-fn-redefs [ait.log/emit!         (fn [& _] nil)
                                      openrouter/openrouter (fn [_opts]
                                                              (let [n (swap! llm-call-count inc)]
                                                                (mut/mock-llm-response (get llm-responses (dec n) []))))
                                      metabot-search/search (fn [_args]
                                                              [{:id           (mt/id :orders)
                                                                :type         "table"
                                                                :name         "orders"
                                                                :display_name "Orders"
                                                                :description  "Confirmed orders."
                                                                :database_id  (mt/id)}])]
            (let [{:keys [trace result]} (mt/with-log-level [metabase.metabot.agent.core :warn]
                                           (ait/capture-reducible
                                            (run-agent-loop
                                             {:messages   [{:role :user :content "Show me orders"}]
                                              :state      {}
                                              :profile-id :internal
                                              :context    {}})))]
              (is (= 2 @llm-call-count) "search iteration + final text iteration")
              (is (= 1 (count trace)) "single root span")
              (testing "the in-process (file-less) path emits no eval_session pointer into the stream"
                ;; capture-reducible leaves *session-id* nil (trace comes back as :trace, no file), so
                ;; a pointer here would name a <nil>.jsonl that never exists.
                (is (empty? (filter #(= "eval_session" (:data-type %)) result))))
              (let [turn       (first trace)
                    llms       (:children turn)
                    tool-spans (mapcat :children llms)
                    search     (first (filter #(= "tool.search" (:name %)) tool-spans))]
                (testing "root is the agent turn"
                  (is (= :turn (:type turn)))
                  (is (= "agent.turn" (:name turn)))
                  (is (nil? (:parent-id turn))))
                (testing "each iteration is an llm.call child of the turn"
                  (is (= 2 (count llms)))
                  (is (every? #(= :llm (:type %)) llms))
                  (is (every? #(= (:id turn) (:parent-id %)) llms)))
                (testing "each llm.call has the usage of its own call, and the turn has the sum"
                  (is (= [{test-provider {:promptTokens 100 :completionTokens 20}}
                          {test-provider {:promptTokens 200 :completionTokens 10}}]
                         (llm-span-usages llms)))
                  (is (= {test-provider {:promptTokens 300 :completionTokens 30}}
                         (get-in turn [:attributes :ai/usage]))))
                (testing "the search tool span nests under the llm.call it ran in"
                  (is (= :tool (:type search)))
                  ;; the decoded tool arguments are recorded on the span (metabase.metabot.self.core)
                  (is (= {:semantic_queries ["orders table"]
                          :keyword_queries  ["orders"]
                          :entity_types     ["table"]}
                         (get-in search [:attributes :ai/tool-args])))
                  (let [parent-llm (first (filter #(= (:parent-id search) (:id %)) llms))]
                    (is (some? parent-llm) "tool's parent-id resolves to an llm.call in the tree")))))))))))

(deftest cumulative-usage-test
  (mt/as-admin
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (testing "usage parts are cumulative across agent loop iterations"
        (let [call-count (atom 0)]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                      (fn [_]
                                        (let [n (swap! call-count inc)]
                                          (case (int n)
                                            ;; Iteration 1: tool call with usage
                                            1 (mut/mock-llm-response
                                               [{:type :start :id "msg-1"}
                                                {:type      :tool-input
                                                 :id        "t1"
                                                 :function  "search"
                                                 :arguments {:query "test"}}
                                                {:type :usage :usage {:promptTokens 100 :completionTokens 20}
                                                 :model "gpt-4" :id "msg-1"}])
                                            ;; Iteration 2: text response with usage
                                            (mut/mock-llm-response
                                             [{:type :start :id "msg-2"}
                                              {:type :text :text "Done"}
                                              {:type :usage :usage {:promptTokens 150 :completionTokens 30}
                                               :model "gpt-4" :id "msg-2"}]))))]
            (let [result (mt/with-log-level [metabase.metabot.agent.core :warn]
                           (into [] (run-agent-loop
                                     {:messages   [{:role :user :content "test"}]
                                      :state      {}
                                      :profile-id :embedding_next
                                      :context    {}})))
                  usages (filterv #(= :usage (:type %)) result)]
              (testing "should have two usage parts (one per iteration)"
                (is (= 2 (count usages))))
              (testing "first usage is from iteration 1 only"
                (is (= {:promptTokens 100 :completionTokens 20}
                       (:usage (first usages)))))
              (testing "second usage is cumulative (iteration 1 + 2)"
                (is (= {:promptTokens 250 :completionTokens 50}
                       (:usage (second usages)))))))))
      (testing "cumulative usage works across multiple models"
        (let [call-count (atom 0)]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                      (fn [_]
                                        (let [n (swap! call-count inc)]
                                          (case (int n)
                                            1 (mut/mock-llm-response
                                               [{:type :start :id "msg-1"}
                                                {:type      :tool-input
                                                 :id        "t1"
                                                 :function  "search"
                                                 :arguments {:query "test"}}
                                                {:type :usage :usage {:promptTokens 100 :completionTokens 20}
                                                 :model "model-a" :id "msg-1"}])
                                            (mut/mock-llm-response
                                             [{:type :start :id "msg-2"}
                                              {:type :text :text "Done"}
                                              {:type :usage :usage {:promptTokens 200 :completionTokens 40}
                                               :model "model-b" :id "msg-2"}]))))]
            (let [result (mt/with-log-level [metabase.metabot.agent.core :warn]
                           (into [] (run-agent-loop
                                     {:messages   [{:role :user :content "test"}]
                                      :state      {}
                                      :profile-id :embedding_next
                                      :context    {}})))
                  usages (filterv #(= :usage (:type %)) result)]
              (testing "model is always the canonical provider-and-model from the profile"
                (is (= test-provider (:model (first usages))))
                (is (= test-provider (:model (second usages)))))
              (testing "usage accumulates under the single provider key"
                (is (= {:promptTokens 100 :completionTokens 20}
                       (:usage (first usages))))
                (is (= {:promptTokens 300 :completionTokens 60}
                       (:usage (second usages))))))))))))

(deftest run-agent-loop-retries-on-rate-limit-test
  (mt/as-admin
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (testing "agent loop retries when LLM returns 429 and then succeeds"
        (let [call-count (atom 0)]
          (mt/with-dynamic-fn-redefs [self/retry-delay-ms   (constantly 0)
                                      openrouter/openrouter (fn [_]
                                                              (if (< (swap! call-count inc) 2)
                                                                (throw (ex-info "Anthropic API has rate limited us"
                                                                                {:status 429 :api-error true}))
                                                                (mut/mock-llm-response
                                                                 [{:type :text :text "Hello after retry"}])))]
            (is (=? [{:type :text :text "Hello after retry"}
                     {:type :data :data-type "state"}
                     {:type :finish :finish-reason :stop}]
                    (mt/with-log-level [metabase.metabot.self :fatal]
                      (into [] (streaming/combine-text-parts-xf)
                            (run-agent-loop
                             {:messages   [{:role :user :content "Hi"}]
                              :state      {}
                              :profile-id :embedding_next
                              :context    {}}))))
                "Should get the response from the successful retry")
            (is (= 2 @call-count)
                "Should have called LLM twice (1 failure + 1 success")))))))

(deftest provider-failure-error-part-test
  (let [api-error    (fn [status error]
                       (ex-info (str "Anthropic API error (HTTP " status ")")
                                {:status     status
                                 :body       {:type "error" :error error}
                                 :api-error  true
                                 :provider   "anthropic"
                                 :error-code :provider-api-error}))
        credit-error (api-error 400 {:type    "invalid_request_error"
                                     :message "Your credit balance is too low to access the Anthropic API."})
        overloaded   {:type "overloaded_error" :message "Overloaded"}
        error-parts  (fn [model-ref claude-fn]
                       (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                                          llm-metabot-provider model-ref]
                         (mt/with-dynamic-fn-redefs [claude/claude       claude-fn
                                                     self/retry-delay-ms (constantly 0)]
                           (mt/with-log-level [metabase.metabot :fatal]
                             (filterv #(= :error (:type %))
                                      (run-agent-loop {:messages   [{:role :user :content "Hi"}]
                                                       :state      {}
                                                       :profile-id :embedding_next
                                                       :context    {}}))))))
        throw-credit (fn [_] (throw credit-error))]
    (testing "on the customer's own key, the error part says what to fix instead of passing the provider's text on"
      (is (=? [{:error {:error-code "ai_provider_billing" :message #"Anthropic rejected the request .*"}}]
              (mt/as-admin (error-parts "anthropic/claude-sonnet-4-6" throw-credit))))
      (is (=? [{:error {:error-code "ai_provider_billing" :message #"The AI provider rejected the request .*"}}]
              (mt/with-current-user (mt/user->id :rasta)
                (error-parts "anthropic/claude-sonnet-4-6" throw-credit)))))
    (testing "on the managed provider, the error part keeps today's generic shape, and still says the provider failed"
      (is (= [{:type             :error
               :error            {:message (ex-message credit-error)
                                  :type    (str (type credit-error))
                                  :data    (ex-data credit-error)}
               :provider-failure :billing}]
             (mt/as-admin (error-parts "metabase/anthropic/claude-sonnet-4-6" throw-credit)))))
    (testing "an outage says to try again later on either connection, whether the request failed or the stream did"
      (doseq [claude-fn [(fn [_] (throw (api-error 529 overloaded)))
                         (fn [_] (eduction (claude/claude->aisdk-chunks-xf)
                                           [{:type "message_start" :message {:id "msg_1"}}
                                            {:type "error" :error overloaded}]))]]
        (is (=? [{:error {:error-code "ai_provider_unavailable" :message #"Anthropic is having problems .*"}}]
                (mt/as-admin (error-parts "anthropic/claude-sonnet-4-6" claude-fn))))
        (is (=? [{:error {:error-code "ai_provider_unavailable" :message #"The AI provider is having problems .*"}}]
                (mt/as-admin (error-parts "metabase/anthropic/claude-sonnet-4-6" claude-fn))))))))

(defn- rethrown-api-error!
  "What an adapter throws when `provider` answers with HTTP `status` and the JSON `body`."
  [provider status body]
  (mt/with-log-level [metabase.metabot.self.core :fatal]
    (try
      (self.core/rethrow-api-error! provider
                                    (constantly "API error")
                                    (ex-info "clj-http error"
                                             {:status  status
                                              :headers {"content-type" "application/json"}
                                              :body    (json/encode body)}))
      (catch clojure.lang.ExceptionInfo e
        e))))

(def ^:private context-full-copy
  "This conversation has reached its maximum length and can't continue. Please start a new chat.")

(defn- agent-loop-error-parts!
  "The `:error` parts of an agent loop on `model-ref` whose provider call throws `e`."
  [model-ref e]
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider model-ref]
    (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (throw e))
                                claude/claude         (fn [_] (throw e))]
      (mt/with-log-level [metabase.metabot.agent.core :fatal]
        (filterv #(= :error (:type %))
                 (run-agent-loop {:messages   [{:role :user :content "Hi"}]
                                  :state      {}
                                  :profile-id :embedding_next
                                  :context    {}}))))))

(def ^:private openrouter-overflow-body
  "OpenRouter's 400 body for a request over the window (probed 2026-10-09,
  https://github.com/metabase/metabase/pull/83989)."
  {:error {:message  (str "This endpoint's maximum context length is 200000 tokens. However, you requested about "
                          "200001 tokens (1 of text input, 200000 in the output).")
           :code     400
           :metadata {:provider_name nil}}})

(def ^:private openrouter-relayed-overflow-body
  "OpenRouter's 400 body when every upstream refused a prompt over the window (probed 2026-10-13,
  https://github.com/metabase/metabase/pull/83989). The overflow text is only in the upstream's own body, a JSON
  string in `metadata.raw`."
  {:error {:message  "Provider returned error"
           :code     400
           :metadata {:raw             (str "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
                                            "\"message\":\"prompt is too long: 250027 tokens > 200000 maximum\"},"
                                            "\"request_id\":\"req_011\"}")
                      :provider_name   "Azure"
                      :is_byok         false
                      :previous_errors [{:code          400
                                         :message       "Provider returned error"
                                         :provider_name "Amazon Bedrock"
                                         :raw           "{\"message\":\"prompt is too long: 250027 tokens > 200000 maximum\"}"}]}}})

(deftest agent-loop-context-overflow-error-part-test
  (testing "a 400 for a request over the window becomes a \"full\" error part with the web copy"
    (doseq [[model-ref provider body]
            [["openrouter/anthropic/claude-haiku-4.5" "openrouter" openrouter-overflow-body]
             ["openrouter/anthropic/claude-haiku-4.5" "openrouter" openrouter-relayed-overflow-body]
             ;; https://platform.claude.com/docs/en/build-with-claude/context-windows
             ["anthropic/claude-sonnet-4-6" "anthropic"
              {:type  "error"
               :error {:type    "invalid_request_error"
                       :message "prompt is too long: 208310 tokens > 200000 maximum"}}]]]
      (testing provider
        (let [e     (rethrown-api-error! provider 400 body)
              parts [{:type  :error
                      :error {:error-code "ai_provider_context_full" :message context-full-copy}}]]
          (is (= parts (mt/as-admin (agent-loop-error-parts! model-ref e))))
          (is (= parts (mt/with-current-user (mt/user->id :rasta)
                         (agent-loop-error-parts! model-ref e)))))))))

(defn- openrouter-midstream-error-chunks
  "OpenRouter's documented mid-stream error event carrying `error`, after a first chunk of text.

  The event is the Chat Completions example at https://openrouter.ai/docs/api_reference/errors-and-debugging, with
  its `model`, `provider` and `error` values replaced."
  [error]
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
    :error    error
    :choices  [{:index 0 :delta {:content ""} :finish_reason "error"}]}])

(defn- agent-loop-streamed-error-parts!
  "The `:error` parts of an agent loop on OpenRouter whose stream sends the raw Chat Completions `chunks`.
  With `model-ref` and `xf`, the loop runs on that OpenRouter, OpenAI, Google or Claude model, and its stream sends
  `chunks` through `xf`."
  ([chunks]
   (agent-loop-streamed-error-parts! "openrouter/anthropic/claude-haiku-4.5"
                                     (openrouter/openrouter->aisdk-chunks-xf) chunks))
  ([model-ref xf chunks]
   (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                      llm-metabot-provider model-ref]
     (let [stream (fn [_] (eduction xf chunks))]
       (mt/with-dynamic-fn-redefs [openrouter/openrouter stream
                                   openai/openai         stream
                                   google/google         stream
                                   claude/claude         stream]
         (filterv #(= :error (:type %))
                  (run-agent-loop {:messages   [{:role :user :content "Hi"}]
                                   :state      {}
                                   :profile-id :embedding_next
                                   :context    {}})))))))

(deftest agent-loop-streamed-context-overflow-error-part-test
  (testing "an overflow OpenRouter streams after its 200 becomes a \"full\" error part with the web copy"
    (let [chunks (openrouter-midstream-error-chunks {:code     400
                                                     :message  "Provider returned error"
                                                     :metadata {:error_type "context_length_exceeded"}})
          errors [{:error-code "ai_provider_context_full" :message context-full-copy}]]
      (is (= errors (map :error (mt/as-admin (agent-loop-streamed-error-parts! chunks)))))
      (is (= errors (map :error (mt/with-current-user (mt/user->id :rasta)
                                  (agent-loop-streamed-error-parts! chunks)))))))
  (testing "an overflow that is streamed with a 5xx status is the request's fault, not a provider failure"
    (is (= [{:error {:error-code "ai_provider_context_full" :message context-full-copy}}]
           (map #(select-keys % [:error :provider-failure])
                (mt/as-admin (agent-loop-streamed-error-parts!
                              (openrouter-midstream-error-chunks
                               {:code     502
                                :message  "Provider returned error"
                                :metadata {:error_type "context_length_exceeded"}})))))))
  (testing "any other streamed error keeps only its message"
    (let [error {:code 400 :message "string too long" :metadata {:error_type "string_too_long"}}]
      (is (= [{:message "string too long"}]
             (map :error (mt/as-admin (agent-loop-streamed-error-parts! (openrouter-midstream-error-chunks error)))))))))

(deftest agent-loop-other-400s-keep-the-generic-error-part-test
  (testing "a 400 that is not a context overflow keeps the generic error part"
    (doseq [[model-ref provider body]
            [["openrouter/anthropic/claude-haiku-4.5" "openrouter"
              {:error {:code 400 :message "string too long" :metadata {:error_type "string_too_long"}}}]
             ["openrouter/anthropic/claude-haiku-4.5" "openrouter"
              {:error {:code 400 :message "Bad request"}}]]]
      (testing (str provider " " (pr-str body))
        (let [e (rethrown-api-error! provider 400 body)]
          (is (= [{:type  :error
                   :error {:message (ex-message e)
                           :type    (str (type e))
                           :data    (ex-data e)}}]
                 (mt/as-admin (agent-loop-error-parts! model-ref e)))))))))

(deftest agent-loop-error-part-without-a-message-test
  (testing "an exception with no message gets the generic text, and no provider failure kind"
    (let [parts (mt/as-admin (agent-loop-error-parts! "openrouter/anthropic/claude-haiku-4.5"
                                                      (NullPointerException.)))]
      (is (=? [{:type  :error
                :error {:message "Something went wrong." :type "class java.lang.NullPointerException"}}]
              parts))
      (is (= [nil] (map :provider-failure parts))))))

(deftest agent-loop-provider-failure-error-part-test
  (testing "a provider call that throws for a provider failure tags the error part with its kind"
    (are [kind e] (= [kind] (map :provider-failure (mt/as-admin (agent-loop-error-parts!
                                                                 "openrouter/anthropic/claude-haiku-4.5" e))))
      :not-found      (rethrown-api-error! "openrouter" 404 {:error {:code 404 :message "No endpoints found"}})
      :auth           (rethrown-api-error! "openrouter" 401 {:error {:code 401 :message "No auth credentials found"}})
      :not-configured (self.core/missing-api-key-ex "OpenRouter")
      ;; a 400 for a request that Metabot made has no kind
      nil             (rethrown-api-error! "openrouter" 400 openrouter-overflow-body))))

(deftest agent-loop-streamed-error-part-keeps-only-the-message-test
  (testing "a streamed provider error keeps its message and its kind, not the `details`, which can name a GCP project"
    (is (= [{:error {:message "Permission denied."} :provider-failure :auth}]
           (map #(select-keys % [:error :provider-failure])
                (mt/as-admin (agent-loop-streamed-error-parts!
                              "google/google/gemini-3.5-flash" (gemini/->aisdk-chunks-xf)
                              [{:responseId "r1" :candidates [{:content {:role "model" :parts [{:text "Hi"}]}}]}
                               {:error {:code    403
                                        :message "Permission denied."
                                        :status  "PERMISSION_DENIED"
                                        :details [{:reason   "IAM_PERMISSION_DENIED"
                                                   :metadata {:resource "projects/my-project"}}]}}])))))))

(defn- streamed-failure-kinds!
  "The `:provider-failure` of each error part of [[agent-loop-streamed-error-parts!]], run as an admin."
  [& args]
  (map :provider-failure (mt/as-admin (apply agent-loop-streamed-error-parts! args))))

(deftest agent-loop-failed-finish-reason-error-part-test
  (testing "a finish reason that reports a failure upstream of the provider tags the error part with its kind"
    (is (= [:unavailable]
           (streamed-failure-kinds!
            "openrouter/anthropic/claude-haiku-4.5" (zai/zai->aisdk-chunks-xf)
            [{:id "msg-1" :choices [{:index 0 :delta {:content "Hi"}}]}
             {:id "msg-1" :choices [{:index 0 :delta {} :finish_reason "network_error"}]}]))))
  (testing "a plain `error` finish reason has no kind"
    (is (= [nil]
           (streamed-failure-kinds!
            "openrouter/anthropic/claude-haiku-4.5"
            (chat-completions/chat-completions->aisdk-chunks-xf (assoc chat-completions/stop-reasons "error" "error"))
            [{:id "msg-1" :choices [{:index 0 :delta {:content "Hi"}}]}
             {:id "msg-1" :choices [{:index 0 :delta {} :finish_reason "error"}]}])))))

(deftest agent-loop-streamed-provider-failure-error-part-test
  (testing "a provider failure that OpenRouter streams after its 200 tags the error part with its kind"
    (are [kind error]
         (= [kind] (streamed-failure-kinds! (openrouter-midstream-error-chunks error)))
      :rate-limit {:code 429 :message "Rate limit exceeded"}
      ;; Input that OpenRouter's moderation flags is not a credentials failure.
      ;; https://openrouter.ai/docs/api_reference/errors-and-debugging#moderation-errors
      nil         {:code     403
                   :message  "anthropic/claude-haiku-4.5 requires moderation"
                   :metadata {:reasons ["harassment"] :flagged_input "..."}}
      ;; a model refusal that the provider streams as an error
      nil         {:code 403 :message "The model refused the request" :metadata {:error_type "refusal"}}
      ;; a streamed error that is not a provider failure
      nil         {:code 400 :message "Bad request"}
      ;; An integer code outside the HTTP status range is the vendor's own code, not a status.
      ;; https://docs.z.ai/api-reference/api-code (1113 "Insufficient balance or no resource package")
      nil         {:code 1113 :message "Insufficient balance"}))
  (testing "a streamed HTTP status gets the same user-facing error as the status of a failed request"
    (is (=? [{:error {:error-code "ai_provider_rate_limit"} :provider-failure :rate-limit}]
            (mt/as-admin (agent-loop-streamed-error-parts!
                          (openrouter-midstream-error-chunks {:code 429 :message "Rate limit exceeded"}))))))
  (testing "a provider failure that OpenAI's Responses API streams after its 200 tags the error part with its kind"
    (are [kind event]
         (= [kind] (streamed-failure-kinds!
                    "openai/gpt-5.5" (openai/openai->aisdk-chunks-xf)
                    [{:type "response.created" :response {:id "resp_1" :model "gpt-5.5"}}
                     event]))
      :unavailable {:type     "response.failed"
                    :response {:id "resp_1" :error {:code "server_error" :message "The server had an error."}}}
      :rate-limit  {:type "error" :code "rate_limit_exceeded" :message "Rate limit reached." :param nil}
      nil          {:type "error" :code "invalid_prompt" :message "Invalid prompt." :param nil}))
  (testing "a provider failure that Gemini streams after its 200 tags the error part with its kind"
    (are [kind error]
         (= [kind] (streamed-failure-kinds!
                    "google/google/gemini-3.5-flash" (gemini/->aisdk-chunks-xf)
                    [{:responseId "r1" :candidates [{:content {:role "model" :parts [{:text "Hi"}]}}]}
                     {:error error}]))
      :rate-limit  {:code 429 :message "Resource exhausted." :status "RESOURCE_EXHAUSTED"}
      :unavailable {:code 503 :message "The model is overloaded." :status "UNAVAILABLE"}))
  (testing "an exception that Bedrock streams after its 200, as `bedrock/runtime-event` gives it, has its kind"
    (are [kind exception-type]
         (= [kind] (streamed-failure-kinds!
                    "anthropic/claude-sonnet-4-6" (claude/claude->aisdk-chunks-xf)
                    [{:type "message_start" :message {:id "msg_1"}}
                     {:type "error" :error {:type exception-type :message "Too many requests"}}]))
      :rate-limit  "throttlingException"
      :unavailable "serviceUnavailableException"
      :unavailable "internalServerException"
      :unavailable "modelTimeoutException"
      :unavailable "modelStreamErrorException")))

;;; ===================== Prometheus Metrics Tests =====================

(deftest run-agent-loop-prometheus-test
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (mt/with-prometheus-system! [_ system]
      (testing "records agent-requests, agent-iterations, and llm-requests metrics"
        (let [call-count (atom 0)]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                      (fn [_]
                                        (let [n (swap! call-count inc)]
                                          (if (= 1 n)
                                            (mut/mock-llm-response
                                             [{:type      :tool-input
                                               :id        "t1"
                                               :function  "search"
                                               :arguments {:query "test"}}])
                                            (mut/mock-llm-response
                                             [{:type :text :text "Done"}]))))]
            (mt/with-log-level [metabase.metabot.agent.core :warn]
              (run-agent-loop! {:messages   [{:role :user :content "test"}]
                                :state      {}
                                :profile-id :internal
                                :context    {}}))))
        (is (== 1 (mt/metric-value system :metabase-metabot/agent-requests
                                   {:profile-id "internal"})))
        (is (== 2 (:sum (mt/metric-value system :metabase-metabot/agent-iterations
                                         {:profile-id "internal"}))))
        (is (== 0 (mt/metric-value system :metabase-metabot/agent-errors
                                   {:profile-id "internal"})))
        (is (== 2 (mt/metric-value system :metabase-metabot/llm-requests
                                   {:model "openrouter/anthropic/claude-haiku-4-5"
                                    :source "agent"
                                    :provider "openrouter"})))
        (is (== 1 (:count (mt/metric-value system :metabase-metabot/agent-duration-ms
                                           {:profile-id "internal"}))))
        (is (pos? (:sum (mt/metric-value system :metabase-metabot/agent-duration-ms
                                         {:profile-id "internal"})))))
      ;; clear! is much faster than a new mt/with-prometheus-system!
      (analytics/clear! :metabase-metabot/agent-requests)
      (analytics/clear! :metabase-metabot/agent-iterations)
      (analytics/clear! :metabase-metabot/agent-errors)
      (analytics/clear! :metabase-metabot/agent-duration-ms)
      (analytics/clear! :metabase-metabot/llm-requests)
      (testing "records agent-errors on failure"
        (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (throw (ex-info "boom" {})))]
          (mt/with-log-level [metabase.metabot.agent.core :fatal]
            (run-agent-loop! {:messages   [{:role :user :content "test"}]
                              :state      {}
                              :profile-id :internal
                              :context    {}})))
        (is (== 1 (mt/metric-value system :metabase-metabot/agent-requests
                                   {:profile-id "internal"})))
        (is (== 0 (:sum (mt/metric-value system :metabase-metabot/agent-iterations
                                         {:profile-id "internal"}))))
        (is (== 1 (mt/metric-value system :metabase-metabot/agent-errors
                                   {:profile-id "internal"})))
        (is (== 1 (mt/metric-value system :metabase-metabot/llm-requests
                                   {:model "openrouter/anthropic/claude-haiku-4-5"
                                    :source "agent"
                                    :provider "openrouter"})))
        (is (== 1 (:count (mt/metric-value system :metabase-metabot/agent-duration-ms
                                           {:profile-id "internal"}))))
        (is (pos? (:sum (mt/metric-value system :metabase-metabot/agent-duration-ms
                                         {:profile-id "internal"}))))))))

;;; ===================== Snowplow Analytics Tests =====================

(deftest agent-used-tool-snowplow-test
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (testing "fires :snowplow/ai_service_event 'agent_used_tool' per tool call"
      (let [call-count (atom 0)
            rasta-id   (mt/user->id :rasta)]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                    (fn [_]
                                      (let [n (swap! call-count inc)]
                                        (if (= 1 n)
                                          (mut/mock-llm-response
                                           [{:type :start :id "msg-1"}
                                            {:type      :tool-input
                                             :id        "t1"
                                             :function  "search"
                                             :arguments {:semantic_queries ["test"]
                                                         :keyword_queries  ["test"]
                                                         :entity_types     ["table"]}}
                                            {:type :usage :usage {:promptTokens 100 :completionTokens 20}
                                             :model "test-model" :id "msg-1"}])
                                          (mut/mock-llm-response
                                           [{:type :start :id "msg-2"}
                                            {:type :text :text "Done"}
                                            {:type :usage :usage {:promptTokens 150 :completionTokens 30}
                                             :model "test-model" :id "msg-2"}]))))
                                    metabot-search/search
                                    (fn [_args] [{:id 1 :type "table" :name "test" :display_name "Test" :database_id 1}])]
          (mt/with-log-level [metabase.metabot.agent.core :warn]
            (mt/with-current-user rasta-id
              (snowplow-test/with-fake-snowplow-collector
                (run-agent-loop! {:messages        [{:role :user :content "test"}]
                                  :state           {}
                                  :context         {}
                                  :profile-id      :internal
                                  :tracking-opts   {:session-id "00000000-0000-0000-0000-000000000001"}})
                ;; The collector also contains token_usage events; filter for just ai_service_events.
                (let [events (snowplow-test/pop-event-data-and-user-id!)
                      tool-events (filter #(= "agent_used_tool" (get-in % [:data "event"])) events)]
                  (is (=? [{:user-id (str rasta-id)
                            :data    {"event"         "agent_used_tool"
                                      "source"        "metabot_agent"
                                      "profile"       "internal"
                                      "session_id"    "00000000-0000-0000-0000-000000000001"
                                      "result"        "success"
                                      "duration_ms"   nat-int?
                                      "event_details" {"tool_name" "search"
                                                       "step"      1}}}]
                          tool-events)))))))))
    (testing "fires 'agent_used_tool' with result=error when tool fails"
      (let [call-count (atom 0)
            rasta-id   (mt/user->id :rasta)]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                    (fn [_]
                                      (let [n (swap! call-count inc)]
                                        (if (= 1 n)
                                          (mut/mock-llm-response
                                           [{:type :start :id "msg-1"}
                                            {:type      :tool-input
                                             :id        "t1"
                                             :function  "search"
                                             :arguments {:bad-arg "wrong"}}
                                            {:type :usage :usage {:promptTokens 100 :completionTokens 20}
                                             :model "test-model" :id "msg-1"}])
                                          (mut/mock-llm-response
                                           [{:type :start :id "msg-2"}
                                            {:type :text :text "Done"}
                                            {:type :usage :usage {:promptTokens 150 :completionTokens 30}
                                             :model "test-model" :id "msg-2"}]))))
                                    metabot-search/search
                                    (fn [_args] (throw (ex-info "should not be called" {})))]
          (mt/with-log-level [metabase.metabot.agent.core :warn]
            (mt/with-current-user rasta-id
              (snowplow-test/with-fake-snowplow-collector
                (run-agent-loop! {:messages        [{:role :user :content "test"}]
                                  :state           {}
                                  :context         {}
                                  :profile-id      :internal
                                  :tracking-opts   {:session-id "00000000-0000-0000-0000-000000000002"}})
                (let [events (snowplow-test/pop-event-data-and-user-id!)
                      tool-events (filter #(= "agent_used_tool" (get-in % [:data "event"])) events)]
                  (is (=? [{:data {"event"         "agent_used_tool"
                                   "result"        "error"
                                   "event_details" {"tool_name"   "search"
                                                    "step"        1
                                                    "error_class" "validation"
                                                    "error_code"  "invalid-arguments"}}}]
                          tool-events)))))))))))

(deftest agent-turn-finished-snowplow-test
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (testing "fires one 'agent_turn_finished' per turn, joinable to its tool calls by request id"
      (let [call-count (atom 0)
            rasta-id   (mt/user->id :rasta)]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                    (fn [_]
                                      (let [n (swap! call-count inc)]
                                        (if (= 1 n)
                                          (mut/mock-llm-response
                                           [{:type :start :id "msg-1"}
                                            {:type      :tool-input
                                             :id        "t1"
                                             :function  "search"
                                             :arguments {:semantic_queries ["test"]
                                                         :keyword_queries  ["test"]
                                                         :entity_types     ["table"]}}])
                                          (mut/mock-llm-response
                                           [{:type :start :id "msg-2"}
                                            {:type :text :text "Done"}]))))
                                    metabot-search/search
                                    (fn [_args] [{:id 1 :type "table" :name "test" :display_name "Test" :database_id 1}])]
          (mt/with-log-level [metabase.metabot.agent.core :warn]
            (mt/with-current-user rasta-id
              (snowplow-test/with-fake-snowplow-collector
                (run-agent-loop! {:messages      [{:role :user :content "test"}]
                                  :state         {}
                                  :context       {}
                                  :profile-id    :internal
                                  :tracking-opts {:session-id "00000000-0000-0000-0000-000000000003"}})
                (let [events      (snowplow-test/pop-event-data-and-user-id!)
                      event-named (fn [event-name] (filter #(= event-name (get-in % [:data "event"])) events))
                      turn-events (event-named "agent_turn_finished")
                      tool-events (event-named "agent_used_tool")]
                  (is (=? [{:user-id (str rasta-id)
                            :data    {"event"         "agent_turn_finished"
                                      "source"        "metabot_agent"
                                      "profile"       "internal"
                                      "session_id"    "00000000-0000-0000-0000-000000000003"
                                      "request_id"    string?
                                      "duration_ms"   nat-int?
                                      "result"        "success"
                                      "event_details" {"finish_reason" "stop"
                                                       "steps"         2}}}]
                          turn-events))
                  (is (= [(get-in (first turn-events) [:data "request_id"])]
                         (distinct (map #(get-in % [:data "request_id"]) tool-events)))
                      "the turn's tool events carry the same request id"))))))))
    (testing "a throw in a trailing part, after the loop, reports the turn once, as error"
      (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (mut/mock-llm-response [{:type :start :id "msg-1"}
                                                                                        {:type :text :text "Done"}]))]
        (mt/with-log-level [metabase.metabot.agent.core :fatal]
          (snowplow-test/with-fake-snowplow-collector
            (mt/as-admin
              (reduce (fn [_ part]
                        (when (= :finish (:type part))
                          (throw (ex-info "finish part rejected" {}))))
                      nil
                      (run-agent-loop {:messages      [{:role :user :content "test"}]
                                       :state         {}
                                       :context       {}
                                       :profile-id    :internal
                                       :tracking-opts {:session-id "00000000-0000-0000-0000-000000000005"}})))
            (is (= [{"finish_reason" "error" "steps" 1}]
                   (->> (snowplow-test/pop-event-data-and-user-id!)
                        (filter #(= "agent_turn_finished" (get-in % [:data "event"])))
                        (map #(select-keys (get-in % [:data "event_details"]) ["finish_reason" "steps"])))))))))
    (testing "a turn that dies on an exception reports the step it died on"
      (let [call-count (atom 0)]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                    (fn [_]
                                      (if (= 1 (swap! call-count inc))
                                        (mut/mock-llm-response
                                         [{:type :start :id "msg-1"}
                                          {:type      :tool-input
                                           :id        "t1"
                                           :function  "search"
                                           :arguments {:semantic_queries ["test"]
                                                       :keyword_queries  ["test"]
                                                       :entity_types     ["table"]}}])
                                        (throw (ex-info "boom on step 2" {}))))
                                    metabot-search/search
                                    (fn [_args] [{:id 1 :type "table" :name "test" :display_name "Test" :database_id 1}])]
          (mt/with-log-level [metabase.metabot.agent.core :fatal]
            (snowplow-test/with-fake-snowplow-collector
              (run-agent-loop! {:messages      [{:role :user :content "test"}]
                                :state         {}
                                :context       {}
                                :profile-id    :internal
                                :tracking-opts {:session-id "00000000-0000-0000-0000-000000000006"}})
              (is (= [{"finish_reason" "error" "steps" 2}]
                     (->> (snowplow-test/pop-event-data-and-user-id!)
                          (filter #(= "agent_turn_finished" (get-in % [:data "event"])))
                          (map #(select-keys (get-in % [:data "event_details"]) ["finish_reason" "steps"]))))))))))
    (testing "a turn that dies before the loop starts, in init-agent, finishes with reason error and no steps"
      (mt/with-dynamic-fn-redefs [profiles/get-profile (fn [_] (throw (ex-info "profile store down" {})))]
        (mt/with-log-level [metabase.metabot.agent.core :fatal]
          (snowplow-test/with-fake-snowplow-collector
            (run-agent-loop! {:messages      [{:role :user :content "test"}]
                              :state         {}
                              :context       {}
                              :profile-id    :internal
                              :tracking-opts {:session-id "00000000-0000-0000-0000-000000000007"}})
            (is (= [{"finish_reason" "error"}]
                   (->> (snowplow-test/pop-event-data-and-user-id!)
                        (filter #(= "agent_turn_finished" (get-in % [:data "event"])))
                        (map #(get-in % [:data "event_details"])))))))))
    (testing "a turn that dies on its first LLM call finishes with reason error on step 1"
      (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (throw (ex-info "boom" {})))]
        (mt/with-log-level [metabase.metabot.agent.core :fatal]
          (snowplow-test/with-fake-snowplow-collector
            (run-agent-loop! {:messages      [{:role :user :content "test"}]
                              :state         {}
                              :context       {}
                              :profile-id    :internal
                              :tracking-opts {:session-id "00000000-0000-0000-0000-000000000004"}})
            (let [turn-events (filter #(= "agent_turn_finished" (get-in % [:data "event"]))
                                      (snowplow-test/pop-event-data-and-user-id!))]
              (is (= 1 (count turn-events)))
              (is (=? {"session_id"  "00000000-0000-0000-0000-000000000004"
                       "duration_ms" nat-int?
                       "result"      "error"}
                      (:data (first turn-events))))
              (is (=? {"finish_reason" "error" "steps" 1}
                      (get-in (first turn-events) [:data "event_details"]))))))))))

(deftest agent-turn-finished-prompt-fingerprint-test
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (mut/mock-llm-response [{:type :start :id "msg-1"}
                                                                                      {:type :text :text "Done"}]))]
      (mt/with-log-level [metabase.metabot.agent.core :fatal]
        (let [turn-event! (fn [opts]
                            (snowplow-test/with-fake-snowplow-collector
                              (run-agent-loop! (merge {:messages      [{:role :user :content "test"}]
                                                       :state         {}
                                                       :context       {}
                                                       :profile-id    :internal
                                                       :tracking-opts {:session-id (str (random-uuid))}}
                                                      opts))
                              (->> (snowplow-test/pop-event-data-and-user-id!)
                                   (filter #(= "agent_turn_finished" (get-in % [:data "event"])))
                                   first)))
              hex-64      #"[0-9a-f]{64}"]
          (testing "the event of a finished turn names the template and the tools the turn offered"
            (let [details (get-in (turn-event! {}) [:data "event_details"])]
              (is (=? {"finish_reason"           "stop"
                       "steps"                   1
                       "prompt_template"         "internal.selmer"
                       "prompt_template_hash"    hex-64
                       "tools_hash"              hex-64
                       "tool_names"              #(and (seq %) (= % (sort %)) (some #{"search"} %))
                       "has_custom_instructions" false}
                      details))
              (is (= #{"finish_reason" "steps" "prompt_template" "prompt_template_hash" "tools_hash" "tool_names"
                       "has_custom_instructions"}
                     (set (keys details))))))
          (testing "with custom instructions, the event tells that the prompt held some, and neither their text nor their hash"
            (mt/with-premium-features #{:ai-controls}
              (mt/with-temporary-setting-values [metabot-chat-system-prompt "Answer in French, s'il vous plait."]
                (let [event (turn-event! {})]
                  (is (true? (get-in event [:data "event_details" "has_custom_instructions"])))
                  (is (not (str/includes? (json/encode event) "Answer in French")))
                  (is (not (str/includes? (json/encode event)
                                          (prompt-fingerprint/sha256-hex "Answer in French, s'il vous plait."))))
                  (is (not (contains? (get-in event [:data "event_details"]) "custom_instructions_hash")))))))
          (testing "a turn that dies after the agent is initialized still names them"
            (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (throw (ex-info "boom" {})))]
              (is (=? {"finish_reason"           "error"
                       "steps"                   1
                       "prompt_template"         "internal.selmer"
                       "prompt_template_hash"    hex-64
                       "tools_hash"              hex-64
                       "has_custom_instructions" false}
                      (get-in (turn-event! {}) [:data "event_details"])))))
          (testing "a turn that dies before the agent is initialized sends the event without them"
            (mt/with-dynamic-fn-redefs [profiles/get-profile (fn [_] (throw (ex-info "profile store down" {})))]
              (is (= {"finish_reason" "error"}
                     (get-in (turn-event! {}) [:data "event_details"]))))))))))

(deftest agent-turn-finished-report-never-throws-test
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (mt/with-dynamic-fn-redefs [analytics.core/hashed-metabase-token-or-uuid
                                (fn [] (throw (ex-info "settings store down" {})))]
      (mt/with-log-level [metabase.metabot :fatal]
        (testing "a turn that fails still ends in its own error part when the report throws"
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (throw (ex-info "boom" {})))]
            (snowplow-test/with-fake-snowplow-collector
              (let [parts (mt/as-admin
                            (into [] (run-agent-loop {:messages      [{:role :user :content "test"}]
                                                      :state         {}
                                                      :context       {}
                                                      :profile-id    :internal
                                                      :tracking-opts {:session-id "00000000-0000-0000-0000-000000000008"}})))]
                (is (= [:error] (map :type parts)))
                (is (= "boom" (-> parts first :error :message)))
                (is (empty? (snowplow-test/pop-event-data-and-user-id!)))))))
        (testing "a turn that succeeds still ends in its finish part when the report throws"
          (mt/with-dynamic-fn-redefs [openrouter/openrouter (fn [_] (mut/mock-llm-response [{:type :start :id "msg-1"}
                                                                                            {:type :text :text "Done"}]))]
            (snowplow-test/with-fake-snowplow-collector
              (let [parts (mt/as-admin
                            (into [] (run-agent-loop {:messages      [{:role :user :content "test"}]
                                                      :state         {}
                                                      :context       {}
                                                      :profile-id    :internal
                                                      :tracking-opts {:session-id "00000000-0000-0000-0000-000000000009"}})))]
                (is (= {:type :finish :finish-reason :stop} (last parts)))
                (is (not-any? #(= :error (:type %)) parts))
                (is (empty? (snowplow-test/pop-event-data-and-user-id!)))))))))))

(deftest token-usage-snowplow-test
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (testing "fires :snowplow/token_usage event per LLM call"
      (let [call-count (atom 0)
            rasta-id   (mt/user->id :rasta)]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                    (fn [_]
                                      (let [n (swap! call-count inc)]
                                        (if (= 1 n)
                                          (mut/mock-llm-response
                                           [{:type :start :id "msg-1"}
                                            {:type      :tool-input
                                             :id        "t1"
                                             :function  "search"
                                             :arguments {:query "test"}}
                                            {:type :usage :usage {:promptTokens 100 :completionTokens 20}
                                             :model "test-model" :id "msg-1"}])
                                          (mut/mock-llm-response
                                           [{:type :start :id "msg-2"}
                                            {:type :text :text "Done"}
                                            {:type :usage :usage {:promptTokens 150 :completionTokens 30}
                                             :model "test-model" :id "msg-2"}]))))]
          (mt/with-log-level [metabase.metabot.agent.core :warn]
            (mt/with-current-user rasta-id
              (snowplow-test/with-fake-snowplow-collector
                (run-agent-loop! {:messages        [{:role :user :content "test"}]
                                  :state           {}
                                  :context         {}
                                  :profile-id      :internal
                                  :tracking-opts   {:session-id "00000000-0000-0000-0000-000000000001"}})
                ;; Filter for just token_usage events (other events may also be present)
                (let [events       (snowplow-test/pop-event-data-and-user-id!)
                      token-events (filter #(contains? (:data %) "total_tokens") events)]
                  (is (=? [{:user-id (str rasta-id)
                            :data    {"model_id"            "openrouter/anthropic/claude-haiku-4-5"
                                      "total_tokens"         120
                                      "prompt_tokens"        100
                                      "completion_tokens"    20
                                      "estimated_costs_usd"  0.0
                                      "duration_ms"          nat-int?
                                      "profile"              "internal"
                                      "source"               "metabot_agent"
                                      "tag"                  "agent"
                                      "session_id"           "00000000-0000-0000-0000-000000000001"}}
                           {:user-id (str rasta-id)
                            :data    {"model_id"            "openrouter/anthropic/claude-haiku-4-5"
                                      "total_tokens"         180
                                      "prompt_tokens"        150
                                      "completion_tokens"    30
                                      "estimated_costs_usd"  0.0
                                      "duration_ms"          nat-int?
                                      "profile"              "internal"
                                      "source"               "metabot_agent"
                                      "tag"                  "agent"
                                      "session_id"           "00000000-0000-0000-0000-000000000001"}}]
                          token-events)))))))))))

(deftest turn-memory-holds-the-assistant-message-id-test
  (testing "memory holds the pk of the turn's assistant message, for the query runs of its tools (BOT-2381)"
    (is (= 42
           (-> (#'agent/init-agent {:profile-id :internal, :tracking-opts {:message-id 42}})
               :memory-atom
               deref
               :message-id))))
  (testing "a turn with no assistant message holds none"
    (is (nil? (-> (#'agent/init-agent {:profile-id :internal})
                  :memory-atom
                  deref
                  :message-id)))))

(deftest chart-configs-loaded-into-charts-test
  (let [query (lib/native-query (mt/metadata-provider) "select 1")
        chart-config {:display_type "pie"
                      :query query
                      :series {}
                      :timeline_events []}
        memory (-> (#'agent/init-agent {:profile-id :internal
                                        :context {:user_is_viewing
                                                  [{:type          "adhoc"
                                                    :query         query
                                                    :chart_configs [chart-config]}]}})
                   :memory-atom
                   deref)

        chart-configs (get-in memory [:state :chart-configs])
        chart-configs-key (first (keys chart-configs))
        charts (get-in memory [:state :charts])
        chart-key (first (keys charts))]
    (testing "Loaded charts from chart configs into memory"
      (is (string? chart-key))
      ;; :query_id is the ID that seed-state stores the ad hoc item's query under, which is the item ID.
      ;; It is how edit_chart later carries a query-id through for this chart (see chart-config->chart,
      ;; extract-charts).
      (is (contains? (get-in memory [:state :queries]) chart-key))
      (is (=? {chart-key {:chart_id chart-key
                          :query_id chart-key
                          :timeline_events []
                          :queries [query]
                          :chart_config chart-config}}
              charts)))
    (testing "Loaded chart configs into memory"
      (is (every? string? (keys chart-configs)))
      (is (=? {chart-configs-key chart-config}
              chart-configs)))))

(deftest edit-chart-of-viewed-saved-card-test
  ;; A real user, not `mt/as-admin`: tools refuse a caller without a user id.
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Database {db-id :id} {:engine :h2}]
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (let [card-id  157
              query    {:lib/type :mbql/query
                        :database db-id
                        :stages   [{:lib/type :mbql.stage/native :native "SELECT 1"}]}
              run-turn (fn [card-type]
                         (let [shown-id (atom nil)
                               calls    (atom 0)
                               parts    (mt/with-dynamic-fn-redefs
                                          [openrouter/openrouter
                                           (fn [request]
                                             (if (= 1 (swap! calls inc))
                                               (do (reset! shown-id (second (re-find #"Query ID: ([^\s\\\"]+)"
                                                                                     (pr-str request))))
                                                   (mut/mock-llm-response
                                                    [{:type      :tool-input
                                                      :id        "edit"
                                                      :function  "edit_chart"
                                                      :arguments {:chart_id         (str card-id)
                                                                  :new_viz_settings {:chart_type "table"}
                                                                  :title            "Results"
                                                                  :description      "All rows."}}]))
                                               (mut/mock-llm-response [{:type :text :text "Done."}])))]
                                          (into [] (run-agent-loop
                                                    {:messages   [{:role :user :content "Show it as a table"}]
                                                     :state      {}
                                                     :profile-id :internal
                                                     :context    {:user_is_viewing
                                                                  [{:type          card-type
                                                                    :id            card-id
                                                                    :query         query
                                                                    :chart_configs [{:title        "Results"
                                                                                     :query        query
                                                                                     :display_type "bar"}]}]}})))]
                           {:shown-id @shown-id
                            :result   (some #(when (and (= :tool-output (:type %)) (= "edit" (:id %))) (:result %))
                                            parts)
                            :state    (some #(when (= "state" (:data-type %)) (:data %)) parts)}))]
          (doseq [card-type ["question" "model"]]
            (testing (str "a saved " card-type "'s chart points at the query on screen")
              (let [{:keys [shown-id result state]} (run-turn card-type)]
                (is (nil? (:error result)) (:output result))
                (is (some? shown-id))
                (is (= shown-id (get-in state [:charts (str card-id) :query_id])))
                (is (str/includes? (:output result) (str "query-id=\"" shown-id "\"")))
                (testing "and the card ID stays free for run_query to run the saved card"
                  (is (not (contains? (:queries state) (str card-id))))))))
          (testing "a saved metric's query is not seeded, so its chart points at no query"
            (let [{:keys [result state]} (run-turn "metric")]
              (is (nil? (:error result)) (:output result))
              (is (nil? (get-in state [:charts (str card-id) :query_id])))
              (is (not (contains? (:queries state) (str card-id))))
              (testing "and the chart in the tool output has no query-id attribute"
                (is (not (str/includes? (:output result) "query-id=")))))))))))

(deftest viewing-context-item-id-persists-once-stored-test
  (let [query  {:database 1 :type :query :query {:source-table 1}}
        agent  (#'agent/init-agent {:profile-id :internal
                                    :context    {:user_is_viewing [{:type "adhoc" :query query}]}})
        memory @(:memory-atom agent)
        id     (get-in agent [:context :user_is_viewing 0 :id])]
    (testing "a turn that stores nothing under an ad hoc item's minted id persists no state"
      (is (nil? (memory/turn-state memory))))
    (testing "a chart created from the item's query persists the id with the query"
      (is (= #{id}
             (-> (#'agent/update-memory memory [{:type   :tool-output
                                                 :result {:structured-output {:chart-id   "chart-1"
                                                                              :query-id   id
                                                                              :query      query
                                                                              :chart-type :bar}}}])
                 memory/turn-state
                 :client-ids))))))

;;; Metabot's own chart

(defn- orders-count-query
  "The count of ORDERS, as MBQL 5 with no metadata provider, as a stored state holds it."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/aggregate (lib/count))
        (dissoc :lib/metadata))))

(defn- built-history
  "The replayed messages of a turn whose call `call-id` of the tool `tool-name` returned `content`, then the user
  message of this turn. A call can also give its `arguments`, as JSON text."
  [& calls]
  (-> [{:role :user :content "Show the count of orders."}]
      (into (mapcat (fn [[call-id tool-name content arguments]]
                      [{:role :assistant :tool_calls [{:id call-id :name tool-name :arguments (or arguments "{}")}]}
                       {:role :tool :tool_call_id call-id :content content}]))
            calls)
      (conj {:role :assistant :content "Here is the chart."}
            {:role :user :content "Make it a bar chart."})))

(defn- built-result
  "The text of a `construct_notebook_query` result that built the query `query-id`."
  [query-id]
  (format "<chart id=\"chart-1\">\n<query type=\"notebook\" id=\"%s\" database_id=\"%d\">\n```json\n{}\n```\n</query>\n</chart>"
          query-id (mt/id)))

(defn- later-turn-block
  "The `<context>` block of a later turn that replays `messages`, starts from `state`, and views `query` (default: the
  count of ORDERS) as the item `item-1`, with `chart-configs` on screen (default: a line chart)."
  [messages state & {:keys [query chart-configs]
                     :or   {chart-configs [{:display_type "line"}]}}]
  (mt/with-current-user (mt/user->id :crowberto)
    (-> (#'agent/init-agent {:profile-id            :internal
                             :messages              messages
                             :state                 state
                             :full-context-replayed? true
                             :context               {:user_is_viewing [{:id            "item-1"
                                                                        :type          "adhoc"
                                                                        :query         (or query (orders-count-query))
                                                                        :chart_configs chart-configs}]}})
        :memory-atom
        deref
        memory/context-block)))

(defn- built-state
  "A state that holds the count of ORDERS under each of `query-ids`, and the chart `chart-1` of the first one."
  [& query-ids]
  {:queries (zipmap query-ids (repeat (orders-count-query)))
   :charts  {"chart-1" {:chart_id               "chart-1"
                        :query_id               (first query-ids)
                        :queries                [(orders-count-query)]
                        :visualization_settings {:chart_type "line"}}}})

(def ^:private built-line
  "The line that names the chart `chart-1` with the query `query-1`."
  (str "This is chart chart-1 (line), which you built in this conversation."
       " The query is the same as query query-1."))

(deftest built-query-from-a-non-replayed-row-sends-the-query-test
  (testing "precondition: with the replayed result that built it, the block names the built chart"
    (let [block (later-turn-block (built-history ["c1" "construct_notebook_query" (built-result "query-1")])
                                  (built-state "query-1"))]
      (is (str/includes? block built-line))
      (is (not (re-find #"(?m)^Query:" block)))))
  (testing "a query that the state holds but no replayed result built goes out in full"
    (let [block (later-turn-block (built-history) (built-state "query-1"))]
      (is (not (str/includes? block "which you built")))
      (is (re-find #"(?m)^Query:" block))))
  (testing "a result of another tool that names the query does not count"
    (let [block (later-turn-block (built-history ["c1" "run_query" (built-result "query-1")])
                                  (built-state "query-1"))]
      (is (not (str/includes? block "which you built"))))))

(deftest query-built-by-run-query-is-named-test
  (let [block (fn [content arguments]
                (later-turn-block (built-history ["c1" "run_query" content (json/encode arguments)])
                                  (built-state "query-1")))
        rows  (str "<query_results query_id=\"query-1\" returned=\"1\" truncated=\"false\">\n</query_results>\n"
                   "The user is now viewing this query as a chart, with `chart_id` `chart-1`.")]
    (testing "the block names a chart that `run_query` showed of a new query"
      (doseq [content [rows
                       (str "Query query-1 was run and shown to the user as chart chart-1. Its results are hidden:"
                            " query execution is turned off.")]]
        (let [block (block content {:query {:stages []}})]
          (is (str/includes? block built-line))
          (is (not (re-find #"(?m)^Query:" block))))))
    (testing "a run by `query_id` built nothing, so the query goes out in full"
      (is (re-find #"(?m)^Query:" (block rows {:query_id "query-1"}))))))

(deftest sql-edit-under-the-built-id-sends-the-query-test
  (testing "a later SQL tool result that names the built query goes out in full"
    (let [block (later-turn-block (built-history ["c1" "construct_notebook_query" (built-result "query-1")]
                                                 ["c2" "edit_sql_query" "<query type=\"sql\" id=\"query-1\">SELECT 1</query>"])
                                  (built-state "query-1"))]
      (is (not (str/includes? block "which you built")))
      (is (re-find #"(?m)^Query:" block))))
  (testing "a run_query result that names the built query keeps the line"
    (let [block (later-turn-block (built-history ["c1" "construct_notebook_query" (built-result "query-1")]
                                                 ["c2" "run_query" "<query_results query_id=\"query-1\"></query_results>"])
                                  (built-state "query-1"))]
      (is (str/includes? block built-line)))))

(deftest built-query-with-two-equal-candidates-test
  (testing "when two stored queries equal the viewed one, the one that a replayed result built is named"
    (let [block (later-turn-block (built-history ["c1" "construct_notebook_query" (built-result "query-2")])
                                  (built-state "query-1" "query-2"))]
      (is (str/includes? block "This query is the same as query query-2, which you built in this conversation."))
      (is (not (str/includes? block "chart-1"))))))

(deftest built-query-comes-from-the-state-before-this-turn-test
  (testing "the viewed item has the ID of a built query, but that query is different: the query goes out in full"
    ;; Seeding stores this turn's viewed query under the item's ID, so a gate that read the state of memory would find
    ;; the viewed query under `item-1`.
    (let [mp    (mt/metadata-provider)
          other (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                    (lib/aggregate (lib/count))
                    (dissoc :lib/metadata))
          block (later-turn-block (built-history ["c1" "construct_notebook_query" (built-result "item-1")])
                                  {:queries {"item-1" other}})]
      (is (not (str/includes? block "which you built")))
      (is (re-find #"(?m)^Query:" block)))))

(defn- edit-result
  "The text of an `edit_chart` result that made the chart `chart-id` of the query `query-id`."
  [chart-id query-id]
  (format "<chart id=\"%s\">\n<query type=\"notebook\" id=\"%s\"></query>\n</chart>" chart-id query-id))

(defn- two-chart-state
  "A state that holds the count of ORDERS as `query-1`, with its line chart `chart-1` and its bar chart `chart-2`."
  []
  (let [chart (fn [chart-id chart-type]
                {:chart_id               chart-id
                 :query_id               "query-1"
                 :queries                [(orders-count-query)]
                 :visualization_settings {:chart_type chart-type}})]
    {:queries {"query-1" (orders-count-query)}
     :charts  {"chart-1" (chart "chart-1" "line")
               "chart-2" (chart "chart-2" "bar")}}))

(deftest built-query-names-the-chart-of-the-type-on-screen-test
  ;; Turn 1 built the line chart `chart-1`. Turn 2 made the bar chart `chart-2` of the same query, so the history
  ;; names `chart-2` last.
  (let [history (built-history ["c1" "construct_notebook_query" (built-result "query-1")]
                               ["c2" "edit_chart" (edit-result "chart-2" "query-1")])]
    (testing "the user views the line chart again: the line names the line chart, not the one named last"
      (let [block (later-turn-block history (two-chart-state))]
        (is (str/includes? block built-line))
        (is (not (str/includes? block "chart-2")))))
    (testing "the user views the bar chart: the line names the bar chart"
      (let [block (later-turn-block history (two-chart-state) :chart-configs [{:display_type "bar"}])]
        (is (str/includes? block (str "This is chart chart-2 (bar), which you built in this conversation."
                                      " The query is the same as query query-1.")))))
    (testing "the user views a type that no stored chart has: the line names no chart"
      (let [block (later-turn-block history (two-chart-state) :chart-configs [{:display_type "area"}])]
        (is (str/includes? block "This query is the same as query query-1, which you built in this conversation."))
        (is (not (str/includes? block "This is chart")))
        (is (not (re-find #"(?m)^Query:" block)))))
    (testing "with no chart on screen, the line names the chart that the history names last, with no type"
      (let [block (later-turn-block history (two-chart-state) :chart-configs [])]
        (is (str/includes? block (str "This is chart chart-2, which you built in this conversation."
                                      " The query is the same as query query-1.")))))))

(defn- equal-queries-state
  "A state that holds the count of ORDERS under each of `query-ids`, and one chart per `[chart-id query-id chart-type]`
  of `charts`."
  [query-ids charts]
  {:queries (zipmap query-ids (repeat (orders-count-query)))
   :charts  (into {}
                  (map (fn [[chart-id query-id chart-type]]
                         [chart-id {:chart_id               chart-id
                                    :query_id               query-id
                                    :queries                [(orders-count-query)]
                                    :visualization_settings {:chart_type chart-type}}]))
                  charts)})

(defn- new-query-run
  "The call `call-id` of `run_query` with a new query, stored as `query-id` (see [[built-history]]). With `chart-id`,
  the call also showed that chart."
  ([call-id query-id]
   (new-query-run call-id query-id nil))
  ([call-id query-id chart-id]
   [call-id "run_query"
    (cond-> (format "<query_results query_id=\"%s\" returned=\"1\" truncated=\"false\">\n</query_results>" query-id)
      chart-id (str (format "\nThe user is now viewing this query as a chart, with `chart_id` `%s`." chart-id)))
    (json/encode {:query {:stages []}})]))

(deftest built-query-names-the-chart-of-an-equal-query-test
  (let [construct ["c1" "construct_notebook_query" (built-result "query-1")]]
    (testing "`run_query` ran the query of the chart on screen again, as `query-2`, with no chart"
      (let [history (built-history construct (new-query-run "c2" "query-2"))
            state   (equal-queries-state ["query-1" "query-2"] [["chart-1" "query-1" "line"]])]
        (testing "the line names the chart, with the query that it shows"
          (is (str/includes? (later-turn-block history state) built-line)))
        (testing "with another type on screen, the line names no chart, and the query named last"
          (let [block (later-turn-block history state :chart-configs [{:display_type "bar"}])]
            (is (str/includes? block "This query is the same as query query-2, which you built in this conversation."))
            (is (not (str/includes? block "chart-1")))))))
    (testing "`run_query` also showed `query-2` as a bar chart: the line names the chart of the type on screen"
      (let [history (built-history construct (new-query-run "c2" "query-2" "chart-2"))
            state   (equal-queries-state ["query-1" "query-2"]
                                         [["chart-1" "query-1" "line"] ["chart-2" "query-2" "bar"]])]
        (is (str/includes? (later-turn-block history state) built-line))
        (is (str/includes? (later-turn-block history state :chart-configs [{:display_type "bar"}])
                           (str "This is chart chart-2 (bar), which you built in this conversation."
                                " The query is the same as query query-2.")))))))

(deftest built-query-with-two-equal-charts-of-one-type-test
  (testing "two equal queries each have a line chart: the line names the one that the history names last"
    (is (str/includes? (later-turn-block (built-history ["c1" "construct_notebook_query" (built-result "query-1")]
                                                        (new-query-run "c2" "query-2" "chart-2"))
                                         (equal-queries-state ["query-1" "query-2"] [["chart-1" "query-1" "line"]
                                                                                     ["chart-2" "query-2" "line"]]))
                       (str "This is chart chart-2 (line), which you built in this conversation."
                            " The query is the same as query query-2.")))))

(deftest built-query-skips-the-chart-of-a-query-that-sql-changed-test
  (let [history (built-history ["c1" "construct_notebook_query" (built-result "query-1")]
                               ["c2" "edit_sql_query" "<query type=\"sql\" id=\"query-1\">SELECT 1</query>"]
                               (new-query-run "c3" "query-2"))
        state   (equal-queries-state ["query-1" "query-2"] [["chart-1" "query-1" "line"]])
        sql     (dissoc (lib/native-query (mt/metadata-provider) "SELECT 1") :lib/metadata)]
    (doseq [[case-name turn-state] {"the state holds the SQL under the old ID"
                                    (assoc-in state [:queries "query-1"] sql)
                                    "only the replayed result of the SQL tool names the old ID"
                                    state}]
      (testing case-name
        (let [block (later-turn-block history turn-state)]
          (is (str/includes? block "This query is the same as query query-2, which you built in this conversation."))
          (is (not (str/includes? block "chart-1"))))))))

(deftest built-query-names-no-chart-of-another-type-test
  (testing "the user switched the only built chart from line to bar in the UI: the line names no chart"
    (let [block (later-turn-block (built-history ["c1" "construct_notebook_query" (built-result "query-1")])
                                  (built-state "query-1")
                                  :chart-configs [{:display_type "bar"}])]
      (is (str/includes? block "This query is the same as query query-1, which you built in this conversation."))
      (is (not (str/includes? block "chart-1"))))))

(deftest built-query-that-does-not-normalize-is-not-the-viewed-one-test
  (testing "a stored query and a different viewed query that both fail to normalize are not the same query"
    (let [no-database (fn [table-id]
                        {:lib/type :mbql/query
                         :stages   [{:lib/type :mbql.stage/mbql :source-table table-id}]})
          block       (later-turn-block (built-history ["c1" "construct_notebook_query" (built-result "query-1")])
                                        {:queries {"query-1" (no-database (mt/id :venues))}}
                                        :query (no-database (mt/id :orders)))]
      (is (not (str/includes? block "which you built")))
      (is (re-find #"(?m)^Query:" block)))))
