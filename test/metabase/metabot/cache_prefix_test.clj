(ns metabase.metabot.cache-prefix-test
  "A provider reads the conversation history from its prompt cache only when a request starts with the exact
  bytes of an earlier request. Inside a turn the agent loop keeps that true. These tests check it across the edge
  between two turns: the first request of a turn must start with the last request of the turn before it, in the
  wire format of each adapter.

  They cover these cases:

  - the `<context>` block sent before each user message
  - assistant text streamed in deltas
  - text blocks that follow each other
  - a turn with one successful tool call
  - a tool call that fails with a failure the runtime declares
  - a tool call that fails with a failure that no tool declared
  - text written after a tool call
  - tool calls that run in parallel
  - a turn that ends at its step limit
  - the SQL dialect preload when the user opens, keeps or closes the SQL editor

  The history does not replay thinking as it was sent. No conversation here has thinking, except DeepSeek's thinking
  directive. The tests with tool calls of the model leave it out: after a tool call with no signed thinking, it
  differs between the two turns. One test has a failed call that ends its turn. It does not check the prefix: it
  checks where the history replays the message that ends the turn."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [metabase.activity-feed.core :as activity-feed]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.agent.profiles :as profiles]
   [metabase.metabot.conversation-title :as conversation-title]
   [metabase.metabot.self.bedrock :as bedrock]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.self.deepseek :as deepseek]
   [metabase.metabot.self.google.stream-generate-content :as gemini]
   [metabase.metabot.self.mistral :as mistral]
   [metabase.metabot.self.moonshot :as moonshot]
   [metabase.metabot.self.openai :as openai]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.self.vllm :as vllm]
   [metabase.metabot.self.xai :as xai]
   [metabase.metabot.self.zai :as zai]
   [metabase.metabot.skills :as skills]
   [metabase.metabot.test-util :as mut]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.search.core :as search]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ The conversation ------------------------------------------------

(defn- turn-request
  "The agent-streaming request body for `turn`, as the frontend sends it. `previous` holds the ids of the turn before
  it, with no `:answer-id` for the first turn. A new turn names the previous answer as its parent. A turn with
  `:retry? true` asks for a new answer to the previous user message: it names that message, and no parent."
  [conversation-id {:keys [message context retry? profile-id]} previous answer-id user-id]
  (cond-> {:message              message
           :context              context
           :conversation_id      conversation-id
           :user_message_id      user-id
           :assistant_message_id answer-id
           :state                {}}
    profile-id                               (assoc :profile_id profile-id)
    retry?                                   (assoc :retry_message_id user-id)
    (and (:answer-id previous) (not retry?)) (assoc :parent_message_id (:answer-id previous))))

(defn- fork!
  "Fork the conversation of `previous` at its answer through the fork endpoint, as the frontend does. Returns the ids
  that the next turn continues from: the new conversation and the copy of the answer."
  [{:keys [conversation-id answer-id]}]
  (let [{:keys [conversation_id messages]} (mt/user-http-request :crowberto :post 200
                                                                 (str "metabot/conversations/" conversation-id "/fork")
                                                                 {:message_id answer-id})]
    {:conversation-id conversation_id
     :answer-id       (:id (last messages))}))

(defn- run-turns!
  "Send `turns` in one conversation through the agent-streaming endpoint. A turn is `{:message :context :response}`,
  where `:response` is what the provider streams back to the turn's one LLM call. A turn that makes more than one LLM
  call holds `:responses`, one per call, in place of `:response`. `:crowberto` sends every turn. A turn can also hold
  `:retry? true` (see [[turn-request]]), a `:profile-id`, and `:recent-views-enabled? false` to send it with the
  `metabot-recent-views-enabled?` setting off. A response can be a function of no arguments, called when the LLM
  call is made. A turn with `:fork? true` first forks the conversation at the previous
  answer (see [[fork!]]), and goes to the fork. A turn with `:around` sends its request inside `(around send!)`, for
  example to change the app DB for that turn only. A turn's `:context` can be a function of the ids of the turn
  before it, called just before the turn is sent. Returns the request options the adapter got on each LLM call, in
  order."
  [turns]
  (let [pending  (atom (mapcat #(or (:responses %) [(:response %)]) turns))
        requests (atom [])]
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider "anthropic/claude-opus-5-5"]
      (mt/with-dynamic-fn-redefs [claude/claude                    (fn [opts]
                                                                     (swap! requests conj opts)
                                                                     (let [response (ffirst (swap-vals! pending rest))]
                                                                       (if (fn? response) (response) response)))
                                  conversation-title/ensure-title! (constantly nil)]
        (mt/with-model-cleanup [:model/MetabotMessage
                                [:model/MetabotConversation :created_at]]
          (reduce (fn [previous {:keys [retry? fork? around recent-views-enabled?]
                                 :or   {recent-views-enabled? true around (fn [send!] (send!))}
                                 :as   turn}]
                    (let [previous        (cond-> previous fork? fork!)
                          turn            (cond-> turn (fn? (:context turn)) (update :context #(% previous)))
                          conversation-id (:conversation-id previous)
                          answer-id       (str (random-uuid))
                          ;; a retry keeps the id of the user message it retries
                          user-id         (if retry? (:user-id previous) (str (random-uuid)))]
                      (around #(mt/with-temporary-setting-values [metabot-recent-views-enabled? recent-views-enabled?]
                                 (mt/user-http-request :crowberto :post 202 "metabot/agent-streaming"
                                                       (turn-request conversation-id turn previous answer-id user-id))))
                      {:conversation-id conversation-id :answer-id answer-id :user-id user-id}))
                  {:conversation-id (str (random-uuid))}
                  turns))))
    @requests))

(defn- answer [id text]
  (mut/mock-llm-response [{:type :start :id id}
                          {:type :text :id id :text text}]))

(def ^:private two-turns
  "Two turns five minutes apart, each answered by one LLM call. The first turn's `<context>` block holds the time of
  that turn. The second turn sends only its own time and what the user is viewing. The user views nothing, so its
  block holds the time and says that the user views no item."
  [{:message  "How many orders do we have?"
    :context  {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :response (answer "msg-1" "There are 18,760 orders.")}
   {:message  "And last month?"
    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :response (answer "msg-2" "Last month there were 1,412.")}])

(defn- load-skill-call
  "A response with text and then a call to `load_skill`, which always succeeds."
  [id text]
  (mut/mock-llm-response [{:type :start :id id}
                          {:type :text :id (str id "-text") :text text}
                          {:type :tool-input :id (str id "-call") :function "load_skill"
                           :arguments {:ids ["construct-notebook-query-core"]}}]))

(def ^:private streamed-text-turns
  "Two turns, the first with three LLM calls. [[mut/mock-llm-response]] streams text in deltas of five characters,
  so each text block of the first two calls arrives in parts. The text of the second call is only whitespace, as a
  model can send before a tool call. It is longer than five characters, so it arrives in two deltas."
  [{:message   "How many orders do we have?"
    :context   {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :responses [(load-skill-call "msg-1" "Let me read how to build a query first.")
                (load-skill-call "msg-2" "\n\n   \n\n")
                (answer "msg-3" "There are 18,760 orders.")]}
   {:message  "And last month?"
    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :response (answer "msg-4" "Last month there were 1,412.")}])

(def ^:private text-block-turns
  "Two turns. The first LLM call of the first turn writes two text blocks, one after the other, and then calls
  `load_skill`."
  [{:message   "How many orders do we have?"
    :context   {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :responses [(mut/mock-llm-response [{:type :start :id "msg-1"}
                                        {:type :text :id "msg-1-text-1" :text "First I read a skill."}
                                        {:type :text :id "msg-1-text-2" :text "Then I count the orders."}
                                        {:type :tool-input :id "msg-1-call" :function "load_skill"
                                         :arguments {:ids ["construct-notebook-query-core"]}}])
                (answer "msg-2" "There are 18,760 orders.")]}
   {:message   "And last month?"
    :context   {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :responses [(answer "msg-3" "Last month there were 1,412.")]}])

(def ^:private parallel-call-turns
  "Two turns. The first LLM call of the first turn calls `load_skill` twice, and the two calls run in parallel."
  [{:message   "How many orders do we have?"
    :context   {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :responses [(mut/mock-llm-response [{:type :start :id "msg-1"}
                                        {:type :text :id "msg-1-text" :text "Let me read two skills first."}
                                        {:type :tool-input :id "msg-1-call-1" :function "load_skill"
                                         :arguments {:ids ["construct-notebook-query-core"]}}
                                        {:type :tool-input :id "msg-1-call-2" :function "load_skill"
                                         :arguments {:ids ["write-dashboard"]}}])
                (answer "msg-2" "There are 18,760 orders.")]}
   {:message  "And last month?"
    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :response (answer "msg-3" "Last month there were 1,412.")}])

(def ^:private text-after-call-turns
  "Two turns. The first LLM call of the first turn writes text, calls `load_skill`, and then writes more text. The call
  runs after the LLM call ends, so its result comes after the second text."
  [{:message   "How many orders do we have?"
    :context   {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :responses [(mut/mock-llm-response [{:type :start :id "msg-1"}
                                        {:type :text :id "msg-1-text-1" :text "Let me look that up."}
                                        {:type :tool-input :id "msg-1-call" :function "load_skill"
                                         :arguments {:ids ["construct-notebook-query-core"]}}
                                        {:type :text :id "msg-1-text-2" :text "This may take a moment."}])
                (answer "msg-2" "There are 18,760 orders.")]}
   {:message  "And last month?"
    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :response (answer "msg-3" "Last month there were 1,412.")}])

(def ^:private many-parallel-call-turns
  "Two turns. The first LLM call of the first turn calls `load_skill` ten times, and the ten calls run in parallel. A
  plain map of more than 8 entries is a hash map, so a map of the calls by id gives them in an order of its own.

  The ten calls are the same, so their results are too. Gemini sends no call ids, so its requests are the same in
  any order of the results. Each other adapter sends the id of the call with each result."
  [{:message   "How many orders do we have?"
    :context   {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :responses [(mut/mock-llm-response (into [{:type :start :id "msg-1"}]
                                             (for [i (range 1 11)]
                                               {:type :tool-input :id (str "msg-1-call-" i) :function "load_skill"
                                                :arguments {:ids ["construct-notebook-query-core"]}})))
                (answer "msg-2" "There are 18,760 orders.")]}
   {:message  "And last month?"
    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :response (answer "msg-3" "Last month there were 1,412.")}])

(def ^:private failed-call-turns
  "Two turns. The first LLM call of the first turn calls `load_skill` with no skill id. The arguments are not valid, so
  the call fails with a failure that the runtime declares, and the history replays the text that the model read."
  [{:message   "How many orders do we have?"
    :context   {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :responses [(mut/mock-llm-response [{:type :start :id "msg-1"}
                                        {:type :tool-input :id "msg-1-call" :function "load_skill"
                                         :arguments {:ids []}}])
                (answer "msg-2" "There are 18,760 orders.")]}
   {:message  "And last month?"
    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :response (answer "msg-3" "Last month there were 1,412.")}])

;;; ------------------------------------------------ Prefix comparison -----------------------------------------------

(defn- strip-cache-control
  "`body` without its `cache_control` markers. The marker at the end of the conversation moves forward on every
  request, so it always differs, and it does not invalidate the cache."
  [body]
  (walk/postwalk #(cond-> % (map? %) (dissoc :cache_control "cache_control")) body))

(defn- abbreviate [x]
  (let [s (pr-str x)]
    (cond-> s (< 200 (count s)) (-> (subs 0 200) (str "…")))))

(defn- string-around
  "The part of `s` around index `i`."
  [^String s i]
  (let [start (max 0 (- i 60))]
    (str (when (pos? start) "…") (subs s start (min (count s) (+ i 100))) "…")))

(defn- divergence
  "The innermost path where `a` and `b` differ, with both values there, or nil when they are equal."
  [path a b]
  (cond
    (= a b)
    nil

    (and (map? a) (map? b))
    (some (fn [k] (divergence (conj path k) (get a k ::absent) (get b k ::absent)))
          (sort-by str (distinct (concat (keys a) (keys b)))))

    (and (sequential? a) (sequential? b))
    (or (some (fn [i] (divergence (conj path i) (nth a i) (nth b i)))
              (range (min (count a) (count b))))
        {:path path :turn-n (str (count a) " items") :next-turn (str (count b) " items")})

    (and (string? a) (string? b))
    (let [i (count (take-while true? (map = a b)))]
      {:path path :at-char i :turn-n (string-around a i) :next-turn (string-around b i)})

    :else
    {:path path :turn-n (abbreviate a) :next-turn (abbreviate b)}))

(defn- history-break
  "Where the history of the request body `turn-n`, under `history-key`, stops being a prefix of the history of the
  request body `next-turn`, or nil when it is one. The other keys of the bodies are not compared."
  [history-key turn-n next-turn]
  (let [history (vec (get turn-n history-key))]
    (divergence [history-key] history (vec (take (count history) (get next-turn history-key))))))

(defn- prefix-break
  "Where the request body `turn-n` stops being a prefix of the request body `next-turn`, or nil when it is one.
  `history-key` holds the conversation, which `next-turn` may extend. Every other key must be equal."
  [history-key turn-n next-turn]
  (let [turn-n    (strip-cache-control turn-n)
        next-turn (strip-cache-control next-turn)]
    (or (divergence [] (dissoc turn-n history-key) (dissoc next-turn history-key))
        (history-break history-key turn-n next-turn))))

(def ^:private adapters
  "One entry per request-body builder, with the key that holds the conversation history. The builders other than
  Claude's render with their own default model. Azure and Vertex reuse the Claude and OpenAI builders. Bedrock
  reuses the Claude builder, then moves the cache marker onto a block of the last message, so it has two entries.
  Ollama is not here: its builder can ask the Ollama server about the model."
  (let [own-model #(comp % (fn [opts] (dissoc opts :model)))]
    [{:adapter "anthropic"  :history :messages :render claude/claude-request-body}
     {:adapter "bedrock-mantle" :history :messages
      :render  (comp bedrock/->mantle-anthropic-body claude/claude-request-body)}
     {:adapter "bedrock-runtime" :history :messages
      :render  (comp #'bedrock/->runtime-anthropic-body claude/claude-request-body)}
     {:adapter "deepseek"   :history :messages :render (own-model deepseek/deepseek-request-body)}
     {:adapter "openai"     :history :input    :render (own-model openai/openai-request-body)}
     {:adapter "openrouter" :history :messages :render (own-model openrouter/openrouter-request-body)}
     {:adapter "mistral"    :history :messages :render (own-model mistral/mistral-request-body)}
     {:adapter "moonshot"   :history :messages :render (own-model moonshot/moonshot-request-body)}
     {:adapter "xai"        :history :messages :render (own-model xai/xai-request-body)}
     {:adapter "zai"        :history :messages :render (own-model zai/zai-request-body)}
     {:adapter "vllm"       :history :messages :render (own-model vllm/vllm-request-body)}
     {:adapter "gemini"     :history :contents :render #(gemini/request-body (assoc % :model "google/gemini-3.8-flash"))}]))

;;; ----------------------------------------------------- Tests ------------------------------------------------------

(defn- check-turn-edge
  "Check, for each adapter, that the first request of a turn, `next-request`, starts with the last request of the
  turn before it, `request`. `ignored` maps an adapter name to the top-level body keys that the check leaves out."
  ([request next-request]
   (check-turn-edge request next-request {}))
  ([request next-request ignored]
   (doseq [{:keys [adapter history render]} adapters
           :let [render #(apply dissoc (render %) (get ignored adapter))]]
     (testing (str adapter ": turn 2's first request starts with turn 1's last request, cache markers aside")
       (is (nil? (prefix-break history (render request) (render next-request))))))))

(defn- user-messages
  "The content of each user message in the request options `opts`."
  [opts]
  (keep #(when (= :user (:role %)) (:content %)) (:input opts)))

(deftest user-message-replays-with-its-context-block-test
  (let [[turn-1 turn-2 :as requests] (run-turns! two-turns)]
    (testing "the first user message is sent with its <context> block, in every later turn too"
      (is (= 2 (count requests)))
      (is (=? [#"(?s)<context>.*2026-10-20T10:00:00Z.*</context>\nHow many orders do we have\?"]
              (user-messages turn-1)))
      (is (=? [#"(?s)<context>.*2026-10-20T10:00:00Z.*</context>\nHow many orders do we have\?"
               #"(?s)^<context>\n\nCurrent date: 2026-10-20T10:05:00Z\n.*</context>\nAnd last month\?$"]
              (user-messages turn-2))))
    (testing "the second turn, where the user views nothing, says so"
      (is (re-find #"\n\nThe user is not looking at any item now\.\n\n</context>\nAnd last month\?$"
                   (second (user-messages turn-2)))))
    (check-turn-edge turn-1 turn-2)))

(deftest turn-with-a-tool-call-replays-as-sent-test
  (search.tu/with-appdb-search
    (mt/with-temp [:model/Card _ {:name "Orders by month"}]
      (let [turns             [{:message   "Which questions show orders?"
                                :context   {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
                                :responses [(mut/mock-llm-response
                                             [{:type :start :id "msg-1"}
                                              {:type      :tool-input
                                               :id        "call-search"
                                               :function  "search"
                                               :arguments {:keyword_queries ["orders by month"] :limit 5}}])
                                            (answer "msg-2" "The question Orders by month shows them.")]}
                               {:message  "And products?"
                                :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
                                :response (answer "msg-3" "No question shows products.")}]
            requests          (do (search/reindex! {:async? false :in-place? true})
                                  (run-turns! turns))
            [_ turn-1 turn-2] requests
            tool-output       (fn [request]
                                (some #(when (= :tool-output (:type %)) %) (:input request)))]
        (testing "turn 1 makes two LLM calls, the search call and the answer; turn 2 makes one"
          (is (= 3 (count requests))))
        (testing "the search call finds the card, and turn 2 replays the call from the history"
          (is (=? {:result {:output #"(?s).*<search-results>.*Orders by month.*</search-results>.*"}}
                  (tool-output turn-1)))
          (is (not (get-in (tool-output turn-1) [:result :error])))
          (is (=? {:result {:output #"(?s).*<search-results>.*Orders by month.*</search-results>.*"}}
                  (tool-output turn-2))))
        ;; DeepSeek turns thinking off while the open turn holds a tool call with no signed thinking, and on again in
        ;; the next turn. That is part of the thinking, which the history does not replay as sent.
        (check-turn-edge turn-1 turn-2 {"deepseek" [:thinking]})))))

(deftest later-turn-sends-its-time-and-the-viewing-context-test
  (mt/with-temp [:model/Card      {card-id :id}   {:name          "Question A"
                                                   :dataset_query (let [mp (mt/metadata-provider)]
                                                                    (lib/query mp (lib.metadata/table mp (mt/id :venues))))}
                 :model/Dashboard {dash-id :id}   {:name "Dashboard B"}
                 :model/Card      {viewed-id :id} {:name "Question C"}]
    (mt/with-model-cleanup [:model/RecentViews]
      ;; The server reads the recent views from the app DB, not from the request. Record one, so that the full block
      ;; holds a recent view and the check on the later turn's block can fail.
      (activity-feed/update-users-recent-views! (mt/user->id :crowberto) :model/Card viewed-id :view)
      (let [turns                   [{:message  "How many venues are there?"
                                      :context  {:current_time_with_timezone "2026-10-20T10:00:00+00:00"
                                                 :user_is_viewing            [{:type "question" :id card-id}]}
                                      :response (answer "msg-1" "There are 100 venues.")}
                                     {:message  "What is on this dashboard?"
                                      :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"
                                                 :user_is_viewing            [{:type "dashboard" :id dash-id}]}
                                      :response (answer "msg-2" "It is empty.")}]
            [turn-1 turn-2]         (run-turns! turns)
            [first-message message] (user-messages turn-2)]
        (testing "the first turn's message replays with the full block: the time, the user, what they viewed, the recents"
          (is (re-find #"(?s)^<context>\n\nCurrent date: 2026-10-20T10:00:00Z\n.*information about the user.*Question A"
                       first-message))
          (is (re-find #"(?s)recently viewed:.*Question C.*</context>" first-message)))
        (testing "a later turn's block holds the time of that turn and what the user is viewing now"
          (is (re-find #"^<context>\n\nCurrent date: 2026-10-20T10:05:00Z\n" message))
          (is (re-find #"(?s)The user is currently looking at the details of a dashboard:.*Dashboard B" message))
          (is (re-find #"</context>\nWhat is on this dashboard\?$" message))
          (is (not (re-find #"information about the user" message)))
          (is (not (re-find #"recently viewed" message))))
        (check-turn-edge turn-1 turn-2)))))

(deftest later-turn-that-views-nothing-says-so-test
  (mt/with-temp [:model/Card {card-id :id} {:name "Question A"}]
    (let [turns                   [{:message  "How many venues are there?"
                                    :context  {:current_time_with_timezone "2026-10-20T10:00:00+00:00"
                                               :user_is_viewing            [{:type "question" :id card-id}]}
                                    :response (answer "msg-1" "There are 100 venues.")}
                                   {:message  "What does this show?"
                                    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"
                                               :user_is_viewing            []}
                                    :response (answer "msg-2" "You are not looking at any item.")}
                                   {:message  "And now?"
                                    :context  {:current_time_with_timezone "2026-10-20T10:10:00+00:00"}
                                    :response (answer "msg-3" "Still no item.")}]
          [turn-1 turn-2 turn-3]  (run-turns! turns)
          [first-message message] (user-messages turn-2)]
      (testing "the first turn's message replays with what the user viewed then"
        (is (re-find #"(?s)^<context>.*Question A" first-message)))
      (testing "a later turn where the user views nothing says so, after the earlier turn's viewing block"
        (is (re-find #"^<context>\n\nCurrent date: 2026-10-20T10:05:00Z\n" message))
        (is (re-find #"\n\nThe user is not looking at any item now\.\n\n</context>\nWhat does this show\?$" message))
        (is (not (re-find #"Question A" message))))
      (testing "the next turn replays that block with the same bytes"
        (is (= message (second (user-messages turn-3)))))
      (check-turn-edge turn-1 turn-2)
      (check-turn-edge turn-2 turn-3))))

(deftest later-turn-sends-the-full-block-when-the-first-had-no-user-info-test
  (let [lookups (atom 0)
        orig    (mt/original-fn #'entity-details/get-current-user)]
    (mt/with-dynamic-fn-redefs [entity-details/get-current-user (fn [args]
                                                                  (when (= 1 (swap! lookups inc))
                                                                    (throw (ex-info "app DB unavailable" {})))
                                                                  (orig args))]
      (let [[turn-1 turn-2]         (run-turns! two-turns)
            [first-message message] (user-messages turn-2)]
        (testing "the first turn's block has no user information, because the lookup failed"
          (is (re-find #"(?s)^<context>\n\nCurrent date: 2026-10-20T10:00:00Z\n" first-message))
          (is (not (re-find #"information about the user" first-message))))
        (testing "the next turn sends the full block again, so the model gets the user information"
          (is (re-find #"(?s)^<context>\n\nCurrent date: 2026-10-20T10:05:00Z\n.*information about the user" message))
          (is (re-find #"</context>\nAnd last month\?$" message)))
        (check-turn-edge turn-1 turn-2)))))

(deftest replayed-full-block-decides-the-recent-views-test
  ;; This pins a known trade-off, not a goal: a later turn sends no recent views, so the replayed full block decides
  ;; them for the whole conversation (see the comment in `metabase.metabot.context/add-recent-views`).
  (mt/with-temp [:model/Card {viewed-id :id} {:name "Question C"}]
    (mt/with-model-cleanup [:model/RecentViews]
      (activity-feed/update-users-recent-views! (mt/user->id :crowberto) :model/Card viewed-id :view)
      (let [turn     (fn [n & {:as more}]
                       (merge {:message  (str "Question " n "?")
                               :context  {:current_time_with_timezone (format "2026-10-20T10:0%d:00+00:00" n)}
                               :response (answer (str "msg-" n) "An answer.")}
                              more))
            recents? #(boolean (re-find #"(?s)recently viewed:.*Question C" (str/join "\n" (user-messages %))))]
        (testing "a turn that excludes recent views still replays the recent views of the full block"
          (doseq [[label second-turn] [["the setting is off" (turn 2 :recent-views-enabled? false)]
                                       ["a switch to the nlq profile" (turn 2 :profile-id "nlq")]]]
            (testing label
              (let [[turn-1 turn-2] (run-turns! [(turn 1) second-turn])]
                (is (recents? turn-1))
                (is (recents? turn-2))))))
        (testing "a full block sent without recent views counts as full, so a later turn that allows them gets none"
          (let [[turn-1 turn-2] (run-turns! [(turn 1 :profile-id "nlq") (turn 2)])]
            (is (not (recents? turn-1)))
            (is (not (re-find #"information about the user" (last (user-messages turn-2))))
                "the later turn sends no new full block")
            (is (not (recents? turn-2)))))))))

(deftest turn-after-a-failed-or-retried-first-turn-sends-the-full-context-test
  (let [first-turn {:message  "How many orders do we have?"
                    :context  {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
                    :response (answer "msg-1" "There are 18,760 orders.")}
        next-turn  {:message  "How many orders do we have?"
                    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
                    :response (answer "msg-2" "There are 18,760 orders.")}
        sent-full? (fn [request]
                     (boolean (re-find #"(?s)^<context>\n.*information about the user.*</context>\nHow many orders"
                                       (last (user-messages request)))))]
    (testing "the first turn failed, so its full block is not in the history: the next turn sends it again"
      (let [failed   (assoc first-turn :response (mut/mock-llm-response [{:type :start :id "msg-1"}
                                                                         {:type :error :error {:message "boom"}}]))
            requests (run-turns! [failed next-turn])]
        (is (= 2 (count requests)))
        (is (= 1 (count (user-messages (second requests)))) "the failed turn is not replayed")
        (is (sent-full? (second requests)))))
    (testing "a retry of the first turn deletes its answer, and the block with it: the retry sends the block again"
      (let [requests (run-turns! [first-turn (assoc next-turn :retry? true)])]
        (is (= 2 (count requests)))
        (is (= 1 (count (user-messages (second requests)))) "the retried turn is not replayed")
        (is (sent-full? (second requests)))))))

(deftest first-day-of-week-comes-from-the-setting-test
  (mt/with-temporary-setting-values [start-of-week :monday]
    (let [[turn-1 turn-2] (run-turns! two-turns)
          line            "In the system, the first day of the week (index 1) is: Monday\n"]
      (testing "the full block of the first turn and the block of the later turn name the first day from the setting"
        (is (= 1 (count (user-messages turn-1))))
        (is (= 2 (count (user-messages turn-2))))
        (doseq [message (concat (user-messages turn-1) (user-messages turn-2))]
          (is (str/includes? message line))))
      (check-turn-edge turn-1 turn-2))))

(deftest streamed-text-replays-as-one-part-test
  (let [requests                    (run-turns! streamed-text-turns)
        [_ _ last-of-turn-1 turn-2] requests
        texts                       (fn [opts] (keep #(when (= :text (:type %)) (:text %)) (:input opts)))]
    (testing "turn 1 makes three LLM calls, turn 2 makes one"
      (is (= 4 (count requests))))
    (testing "a text block streamed in deltas is sent as one part in the next call, and blank text is not sent"
      (is (= ["Let me read how to build a query first."]
             (texts last-of-turn-1))))
    ;; DeepSeek turns thinking off while the open turn holds a tool call with no signed thinking, as these mocked
    ;; calls do, and on again in the next turn. That is part of the thinking, which the history does not replay as
    ;; sent.
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(deftest text-blocks-replay-as-separate-parts-test
  (let [requests                  (run-turns! text-block-turns)
        [_ last-of-turn-1 turn-2] requests
        texts                     (fn [opts] (keep #(when (= :text (:type %)) (:text %)) (:input opts)))]
    (testing "turn 1 makes two LLM calls, turn 2 makes one"
      (is (= 3 (count requests))))
    (testing "two text blocks of one response are sent as two parts, not joined with nothing between them"
      (is (= ["First I read a skill." "Then I count the orders."]
             (texts last-of-turn-1))))
    ;; DeepSeek's thinking directive is left out, for the reason in [[streamed-text-replays-as-one-part-test]].
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(deftest parallel-tool-calls-replay-before-their-results-test
  (let [requests                  (run-turns! parallel-call-turns)
        [_ last-of-turn-1 turn-2] requests
        kinds                     (fn [opts] (mapv #(or (:type %) (:role %)) (:input opts)))]
    (testing "turn 1 makes two LLM calls, turn 2 makes one"
      (is (= 3 (count requests))))
    (testing "the calls of a step are sent before their results"
      (is (= [:user :text :tool-input :tool-input :tool-output :tool-output]
             (kinds last-of-turn-1))))
    ;; DeepSeek's thinking directive is left out, for the reason in [[streamed-text-replays-as-one-part-test]].
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(def ^:private denied-skill-message
  "The `:user-message` of the call that fails in [[terminal-error-turns]]."
  "You can't load the dashboard instructions here.")

(def ^:private terminal-error-turns
  "Two turns. The one LLM call of the first turn calls `load_skill` twice, in parallel. The second call fails with an
  unrecoverable error, so the turn ends after that call with [[denied-skill-message]] as its text."
  [{:message  "How many orders do we have?"
    :context  {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :response (mut/mock-llm-response [{:type :start :id "msg-1"}
                                      {:type :tool-input :id "msg-1-call-1" :function "load_skill"
                                       :arguments {:ids ["construct-notebook-query-core"]}}
                                      {:type :tool-input :id "msg-1-call-2" :function "load_skill"
                                       :arguments {:ids ["write-dashboard"]}}])}
   {:message  "And last month?"
    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :response (answer "msg-2" "Last month there were 1,412.")}])

(deftest terminal-error-message-replays-after-the-results-of-its-step-test
  ;; `check-turn-edge` cannot see this order: turn 1's last request ends before the step that failed.
  (let [get-skill  (mt/original-fn #'skills/get-skill-by-id-string)
        requests   (mt/with-dynamic-fn-redefs [skills/get-skill-by-id-string
                                               (fn [id]
                                                 (if (= "write-dashboard" id)
                                                   (tools/unrecoverable! ::denied {:user-message denied-skill-message})
                                                   (get-skill id)))]
                     (run-turns! terminal-error-turns))
        input      (vec (:input (second requests)))
        index-of   (fn [pred] (first (keep-indexed #(when (pred %2) %1) input)))
        result-at  (fn [id] (index-of #(and (= :tool-output (:type %)) (= id (:id %)))))
        message-at (index-of #(= denied-skill-message (:text %)))]
    (testing "the failed call ends turn 1 after its one LLM call"
      (is (= 2 (count requests))))
    (testing "turn 2 replays both results of the failed step and the message once"
      (is (some? (result-at "msg-1-call-1")))
      (is (some? (result-at "msg-1-call-2")))
      (is (= 1 (count (filter #(= denied-skill-message (:text %)) input)))))
    (testing "the message replays after both results, where the agent loop added it"
      (is (< (result-at "msg-1-call-1") message-at))
      (is (< (result-at "msg-1-call-2") message-at)))))

(deftest text-after-a-tool-call-replays-before-its-result-test
  (let [requests                  (run-turns! text-after-call-turns)
        [_ last-of-turn-1 turn-2] requests
        kinds                     (fn [opts] (mapv #(or (:type %) (:role %)) (:input opts)))]
    (testing "turn 1 makes two LLM calls, turn 2 makes one"
      (is (= 3 (count requests))))
    (testing "the text after the call is sent before the result of the call"
      (is (= [:user :text :tool-input :text :tool-output]
             (kinds last-of-turn-1))))
    ;; DeepSeek's thinking directive is left out, for the reason in [[streamed-text-replays-as-one-part-test]].
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(deftest many-parallel-tool-calls-send-their-results-in-call-order-test
  (let [requests                  (run-turns! many-parallel-call-turns)
        [_ last-of-turn-1 turn-2] requests
        ids                       (fn [kind opts] (keep #(when (= kind (:type %)) (:id %)) (:input opts)))]
    (testing "turn 1 makes two LLM calls, turn 2 makes one"
      (is (= 3 (count requests))))
    (testing "the results of ten parallel calls are sent in the order of the calls"
      (is (= 10 (count (ids :tool-output last-of-turn-1))))
      (is (= (ids :tool-input last-of-turn-1)
             (ids :tool-output last-of-turn-1))))
    ;; DeepSeek's thinking directive is left out, for the reason in [[streamed-text-replays-as-one-part-test]].
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(deftest failed-tool-call-replays-as-a-failure-test
  (let [requests                  (run-turns! failed-call-turns)
        [_ last-of-turn-1 turn-2] requests
        tool-output               (fn [opts] (some #(when (= :tool-output (:type %)) %) (:input opts)))]
    (testing "turn 1 makes two LLM calls, turn 2 makes one"
      (is (= 3 (count requests))))
    (testing "the call fails in turn 1, and turn 2 replays the text that turn 1 sent"
      (is (get-in (tool-output last-of-turn-1) [:result :error]))
      (is (= (get-in (tool-output last-of-turn-1) [:result :output])
             (get-in (tool-output turn-2) [:result :output]))))
    (testing "turn 2 replays the result as a failure"
      (is (get-in (tool-output turn-2) [:result :error])))
    (testing "turn 2 replays the class and the code of the failure in turn 1"
      (is (= (select-keys (get-in (tool-output last-of-turn-1) [:result :error]) [:class :code])
             (get-in (tool-output turn-2) [:result :error]))))
    ;; DeepSeek's thinking directive is left out, for the reason in [[streamed-text-replays-as-one-part-test]].
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(def ^:private undeclared-failure-turns
  "Two turns. The first LLM call of the first turn calls `load_skill`. The test makes the skill lookup throw an
  exception that no tool declares, so the call fails with the code `:internal`, and the turn goes on."
  [{:message   "How many orders do we have?"
    :context   {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :responses [(mut/mock-llm-response [{:type :start :id "msg-1"}
                                        {:type :tool-input :id "msg-1-call" :function "load_skill"
                                         :arguments {:ids ["construct-notebook-query-core"]}}])
                (answer "msg-2" "There are 18,760 orders.")]}
   {:message  "And last month?"
    :context  {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :response (answer "msg-3" "Last month there were 1,412.")}])

(deftest undeclared-failure-replays-as-sent-test
  (let [requests                  (mt/with-dynamic-fn-redefs [skills/get-skill-by-id-string
                                                              (fn [_] (throw (ex-info "boom" {})))]
                                    (run-turns! undeclared-failure-turns))
        [_ last-of-turn-1 turn-2] requests
        tool-output               (fn [opts] (some #(when (= :tool-output (:type %)) %) (:input opts)))]
    (testing "turn 1 makes two LLM calls, turn 2 makes one"
      (is (= 3 (count requests))))
    (testing "the call fails in turn 1 with no declared failure, and turn 2 replays the text that turn 1 sent"
      (is (= :internal (get-in (tool-output last-of-turn-1) [:result :error :code])))
      (is (= (get-in (tool-output last-of-turn-1) [:result :output])
             (get-in (tool-output turn-2) [:result :output]))))
    (testing "turn 2 replays the result as a failure"
      (is (some? (get-in (tool-output turn-2) [:result :error]))))
    ;; DeepSeek's thinking directive is left out, for the reason in [[streamed-text-replays-as-one-part-test]].
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(def ^:private step-limit-turns
  "Two turns of the `sql` profile, which must call a tool on each loop call. With a step limit of 1, the first LLM call
  of the first turn calls `list_snippets` twice, in parallel, and reaches the limit. The last call of the turn, which
  can call no tool, answers with no text, so the agent adds its step-limit notice after the results."
  [{:message    "Which snippets can I use?"
    :context    {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
    :profile-id "sql"
    :responses  [(mut/mock-llm-response [{:type :start :id "msg-1"}
                                         {:type :tool-input :id "msg-1-call-1" :function "list_snippets" :arguments {}}
                                         {:type :tool-input :id "msg-1-call-2" :function "list_snippets" :arguments {}}])
                 (mut/mock-llm-response [])]}
   {:message    "And now?"
    :context    {:current_time_with_timezone "2026-10-20T10:05:00+00:00"}
    :profile-id "sql"
    :response   (answer "msg-2" "There are no snippets.")}])

(deftest step-limit-tool-step-replays-as-the-reply-call-sent-it-test
  (let [get-profile      (mt/original-fn #'profiles/get-profile)
        requests         (mt/with-dynamic-fn-redefs [profiles/get-profile
                                                     (comp #(assoc % :max-iterations 1) get-profile)]
                           (run-turns! step-limit-turns))
        [_ reply turn-2] requests
        kinds            (fn [opts] (mapv #(or (:type %) (:role %)) (:input opts)))
        ;; what the reply call sent before the step-limit instruction, its last input
        sent             (update reply :input #(vec (butlast %)))]
    (testing "turn 1 makes the tool call and the reply call, turn 2 makes one"
      (is (= 3 (count requests))))
    (testing "the reply call sends the calls of the step before their results, then the step-limit instruction"
      (is (=? {:tool_choice "none"} reply))
      (is (= [:user :tool-input :tool-input :tool-output :tool-output :user]
             (kinds reply)))
      (is (=? {:role :user :content #(str/includes? % "step limit")} (last (:input reply))))
      (is (not-any? #(get-in % [:result :error]) (filter #(= :tool-output (:type %)) (:input reply)))))
    (testing "the reply has no text, so turn 2 replays the step-limit notice after the results"
      (is (= [:user :tool-input :tool-input :tool-output :tool-output :text :user]
             (kinds turn-2))))
    ;; `check-turn-edge` cannot compare these requests: the step-limit instruction is never stored, and the tool
    ;; choice of the reply call is `none`, while the next turn's is `required`.
    (doseq [{:keys [adapter history render]} adapters]
      (testing (str adapter ": turn 2 replays the tool step as the reply call sent it, up to the step-limit instruction")
        (is (nil? (history-break history
                                 (strip-cache-control (render sent))
                                 (strip-cache-control (render turn-2)))))))))

;;; ------------------------------------------------- SQL dialect --------------------------------------------------

(defn- sql-editor-item
  "What the frontend sends as the viewed item while the user is in the SQL editor on a database of SQL `engine`."
  [engine]
  {:type       "adhoc"
   :sql_engine engine
   :query      {:database (mt/id) :type "native" :native {:query "SELECT 1"}}})

(defn- sql-turn
  "Turn `n` of a conversation, sent from the SQL editor on `engine`, or from no item when `engine` is nil. Every turn
  can write SQL: without the capability the SQL tools are absent, and no turn gets the dialect instructions."
  [n engine]
  {:message  (str "Question " n "?")
   :context  (cond-> {:current_time_with_timezone (format "2026-10-20T10:0%d:00+00:00" n)
                      :capabilities               ["permission:write_sql_queries"]}
               engine (assoc :user_is_viewing [(sql-editor-item engine)]))
   :response (answer (str "msg-" n) "An answer.")})

(defn- input-kinds
  "The type of each input part of the request options `opts`, with the user messages as `:user`."
  [opts]
  (mapv #(or (:type %) (:role %)) (:input opts)))

(defn- preload-calls
  "The dialect skill ids of the preload calls in the request options `opts`, in order."
  [opts]
  (into []
        (comp (filter #(and (= :tool-input (:type %))
                            (str/starts-with? (str (:id %)) "skill_preload_")))
              (mapcat #(get-in % [:arguments :ids])))
        (:input opts)))

(deftest opening-the-sql-editor-keeps-the-system-prompt-test
  (let [[turn-1 turn-2] (run-turns! [(sql-turn 1 nil) (sql-turn 2 "postgres")])]
    (testing "the turn that opens the editor sends the dialect instructions after its own user message"
      (is (= [] (preload-calls turn-1)))
      (is (= ["sql-dialect-postgresql"] (preload-calls turn-2)))
      (is (= [:user :text :user :tool-input :tool-output] (input-kinds turn-2))))
    (check-turn-edge turn-1 turn-2)))

(deftest editor-open-in-two-turns-replays-the-dialect-preload-test
  (let [[turn-1 turn-2] (run-turns! [(sql-turn 1 "postgres") (sql-turn 2 "postgres")])]
    (testing "the second turn replays the first turn's preload where the first turn sent it, and sends no new one"
      (is (= ["sql-dialect-postgresql"] (preload-calls turn-1)))
      (is (= ["sql-dialect-postgresql"] (preload-calls turn-2)))
      (is (= [:user :tool-input :tool-output :text :user] (input-kinds turn-2))))
    (check-turn-edge turn-1 turn-2)))

(deftest failed-first-editor-turn-sends-the-preload-again-test
  (let [failed (assoc (sql-turn 1 "postgres")
                      :response (mut/mock-llm-response [{:type :start :id "msg-1"}
                                                        {:type :error :error {:message "boom"}}]))]
    (testing "the first editor turn failed, so the history has no preload: the next turn sends it"
      (let [[_ turn-2] (run-turns! [failed (sql-turn 2 "postgres")])]
        (is (= [:user :tool-input :tool-output] (input-kinds turn-2)))
        (is (= ["sql-dialect-postgresql"] (preload-calls turn-2)))))
    (testing "a retry deletes the first editor turn's answer and its preload: the retry sends it"
      (let [[_ turn-2] (run-turns! [(sql-turn 1 "postgres") (assoc (sql-turn 2 "postgres") :retry? true)])]
        (is (= [:user :tool-input :tool-output] (input-kinds turn-2)))
        (is (= ["sql-dialect-postgresql"] (preload-calls turn-2)))))))

(deftest engine-change-sends-the-new-dialect-test
  (let [[turn-1 turn-2 turn-3] (run-turns! [(sql-turn 1 "postgres") (sql-turn 2 "mysql") (sql-turn 3 "postgres")])]
    (testing "a turn on a new engine replays the earlier preload as sent and adds the new engine's preload"
      (is (= ["sql-dialect-postgresql" "sql-dialect-mysql"] (preload-calls turn-2)))
      (is (= [:user :tool-input :tool-output :text :user :tool-input :tool-output] (input-kinds turn-2))))
    (testing "a turn on an engine that the history already holds sends no new preload"
      (is (= ["sql-dialect-postgresql" "sql-dialect-mysql"] (preload-calls turn-3))))
    (check-turn-edge turn-1 turn-2)
    (check-turn-edge turn-2 turn-3)))

(deftest closing-the-editor-keeps-the-prefix-test
  (let [[turn-1 turn-2] (run-turns! [(sql-turn 1 "postgres") (sql-turn 2 nil)])]
    (testing "the turn after the editor closes replays the preload and sends no new one"
      (is (= ["sql-dialect-postgresql"] (preload-calls turn-2)))
      (is (= [:user :tool-input :tool-output :text :user] (input-kinds turn-2))))
    (check-turn-edge turn-1 turn-2)))

(deftest sql-editor-tool-step-replays-after-the-preload-test
  (let [sql-profile-turn          (fn [n] (assoc (sql-turn n "postgres") :profile-id "sql"))
        turn-with-a-tool-step     (assoc (dissoc (sql-profile-turn 1) :response)
                                         :responses [(mut/mock-llm-response
                                                      [{:type :start :id "msg-1-call"}
                                                       {:type :tool-input :id "msg-1-call-1" :function "list_snippets"
                                                        :arguments {}}])
                                                     (answer "msg-1" "An answer.")])
        requests                  (run-turns! [turn-with-a-tool-step (sql-profile-turn 2)])
        [_ last-of-turn-1 turn-2] requests]
    (testing "turn 1 makes the tool call and the answer call, turn 2 makes one"
      (is (= 3 (count requests))))
    (testing "turn 2 replays the preload, then the tool step, then the answer, and sends no new preload"
      (is (= ["sql-dialect-postgresql"] (preload-calls turn-2)))
      (is (= [:user :tool-input :tool-output :tool-input :tool-output :text :user] (input-kinds turn-2))))
    ;; DeepSeek's thinking directive is left out, for the reason in [[streamed-text-replays-as-one-part-test]]:
    ;; the mocked `list_snippets` call has no signed thinking.
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

;;; ---------------------------------------------- Described sections ----------------------------------------------

(defn- orders-count-item
  "What the frontend sends as the viewed item while the user views a count of ORDERS in the notebook editor."
  []
  {:type  "adhoc"
   :query {:database (mt/id) :type "query" :query {:source-table (mt/id :orders) :aggregation [["count"]]}}})

(defn- orders-table-item
  "What the frontend sends as the viewed item while the user views the rows of ORDERS in the query builder: an unsaved
  question is an `adhoc` item. The endpoint takes no `table` item."
  []
  {:type  "adhoc"
   :query {:database (mt/id) :type "query" :query {:source-table (mt/id :orders)}}})

(defn- viewing-turn
  "Turn `n` of a conversation, sent while the user views `items`, with `more` merged in."
  [n items & {:as more}]
  (merge {:message  (str "Question " n "?")
          :context  {:current_time_with_timezone (format "2026-10-20T10:0%d:00+00:00" n)
                     :user_is_viewing            items}
          :response (answer (str "msg-" n) "An answer.")}
         more))

(defn- table-sections
  "The number of `<table>` sections of the table `table-id` in `text`."
  [text table-id]
  (count (re-seq (re-pattern (str "(?m)^<table id=\"" table-id "\",")) text)))

(defn- same-orders-line
  "The line that replaces the ORDERS section when the latest earlier description is the same."
  []
  (format "Table \"ORDERS\" (ID %d): the same description as the latest one earlier in this conversation."
          (mt/id :orders)))

(defn- tool-outputs
  "The output text of each tool result in the request options `opts`."
  [opts]
  (keep #(when (= :tool-output (:type %)) (get-in % [:result :output])) (:input opts)))

(deftest later-turn-describes-a-viewed-table-once-test
  (let [[turn-1 turn-2] (run-turns! [(viewing-turn 1 [(orders-count-item)])
                                     (viewing-turn 2 [(orders-count-item)])])
        message         (last (user-messages turn-2))]
    (testing "the first turn's full block describes ORDERS, a table that the query uses"
      (is (= 1 (table-sections (str/join "\n" (user-messages turn-1)) (mt/id :orders)))))
    (testing "a later turn that views the same query does not describe ORDERS again"
      (is (= 1 (table-sections (str/join "\n" (user-messages turn-2)) (mt/id :orders))))
      (is (str/includes? message (same-orders-line)))
      (is (str/includes? message
                         "Columns the query can use: the same list as the latest one earlier in this conversation.")))
    (check-turn-edge turn-1 turn-2)))

(deftest later-turn-points-to-a-table-in-an-earlier-tool-result-test
  (let [turns                     [{:message   "Which fields does ORDERS have?"
                                    :context   {:current_time_with_timezone "2026-10-20T10:00:00+00:00"}
                                    :responses [(mut/mock-llm-response
                                                 [{:type :start :id "msg-1"}
                                                  {:type      :tool-input
                                                   :id        "call-read"
                                                   :function  "read_resource"
                                                   :arguments {:uris [(str "metabase://table/" (mt/id :orders) "/fields")]}}])
                                                (answer "msg-2" "ORDERS has nine fields.")]}
                                   (viewing-turn 2 [(orders-table-item)])]
        requests                  (run-turns! turns)
        [_ last-of-turn-1 turn-2] requests
        message                   (last (user-messages turn-2))]
    (testing "turn 1 reads ORDERS, and the result describes it"
      (is (= 3 (count requests)))
      (is (= [1] (map #(table-sections % (mt/id :orders)) (tool-outputs last-of-turn-1)))))
    (testing "turn 2 views ORDERS and points to the description in that result"
      (is (str/includes? message (same-orders-line)))
      (is (zero? (table-sections message (mt/id :orders)))))
    ;; DeepSeek's thinking directive is left out, as in [[turn-with-a-tool-call-replays-as-sent-test]].
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(deftest retried-turn-describes-the-table-in-full-test
  (let [[_ _ turn-3] (run-turns! [(viewing-turn 0 [])
                                  (viewing-turn 1 [(orders-table-item)])
                                  (viewing-turn 2 [(orders-table-item)] :retry? true)])
        messages     (user-messages turn-3)
        message      (last messages)]
    (testing "precondition: the retry replays turn 0, so its block is a later-turn block"
      (is (= 2 (count messages)))
      (is (re-find #"^<context>\n\nCurrent date: " message)))
    (testing "a retry deletes the earlier answer and its block, so the retry describes ORDERS in full"
      (is (= 1 (table-sections message (mt/id :orders))))
      (is (not (str/includes? message "earlier in this conversation"))))))

(deftest failed-middle-turn-is-not-a-description-test
  (let [changed                (viewing-turn 2 [(orders-table-item)]
                                             :response (mut/mock-llm-response [{:type :start :id "msg-2"}
                                                                               {:type :error :error {:message "boom"}}])
                                             :around   (fn [send!]
                                                         (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                                                                                  {:description "The changed description of the orders."}
                                                           (send!))))
        [turn-1 turn-2 turn-3] (run-turns! [(viewing-turn 1 [(orders-table-item)])
                                            changed
                                            (viewing-turn 3 [(orders-table-item)])])
        message                (last (user-messages turn-3))]
    (testing "the turn that fails describes ORDERS with the changed description"
      (is (str/includes? (last (user-messages turn-2)) "The changed description of the orders.")))
    (testing "the failed turn is not replayed, so the latest full description is turn 1's, which is the same"
      (is (= 2 (count (user-messages turn-3))))
      (is (str/includes? message (same-orders-line)))
      (is (zero? (table-sections message (mt/id :orders)))))
    (check-turn-edge turn-1 turn-3)))

(deftest fork-replays-the-copied-description-test
  (let [[turn-1 turn-2] (run-turns! [(viewing-turn 1 [(orders-table-item)])
                                     (viewing-turn 2 [(orders-table-item)] :fork? true)])
        message         (last (user-messages turn-2))]
    (testing "the fork copies turn 1 with its block, so the first turn of the fork points to that description"
      (is (= 2 (count (user-messages turn-2))))
      (is (str/includes? message (same-orders-line)))
      (is (zero? (table-sections message (mt/id :orders)))))
    ;; These adapters send a prompt cache key per conversation, and the fork is a new conversation.
    (check-turn-edge turn-1 turn-2 {"mistral"  [:prompt_cache_key]
                                    "moonshot" [:prompt_cache_key]
                                    "xai"      [:prompt_cache_key]})))

;;; ---------------------------------------------- Metabot's own chart ----------------------------------------------

(defn- orders-fk
  "The portable FK of the ORDERS table, as `construct_notebook_query` takes it."
  []
  (let [table (t2/select-one :model/Table :id (mt/id :orders))]
    [(t2/select-one-fn :name :model/Database :id (mt/id)) (:schema table) (:name table)]))

(defn- orders-by-month-query
  "The count of ORDERS by month of CREATED_AT, as the LLM writes the `query` of a tool call."
  []
  (let [orders (orders-fk)]
    {:lib/type "mbql/query"
     :database (first orders)
     :stages   [{:lib/type     "mbql.stage/mbql"
                 :source-table orders
                 :aggregation  [["count" {}]]
                 :breakout     [["field" {"temporal-unit" "month"} (conj orders "CREATED_AT")]]}]}))

(defn- build-orders-by-month
  "A response that calls `construct_notebook_query` for the [[orders-by-month-query]], as a line chart."
  [id]
  (mut/mock-llm-response
   [{:type :start :id id}
    {:type      :tool-input
     :id        "call-construct"
     :function  "construct_notebook_query"
     :arguments {:reasoning     "The user wants the number of orders in each month."
                 :query         (orders-by-month-query)
                 :title         "Orders by month"
                 :description   "The number of orders in each month."
                 :visualization {:chart_type "line"}
                 :show_chart    true}}]))

(defn- build-turn
  "A first turn in which the LLM builds the count of ORDERS by month, and then answers. `context` is the turn's."
  ([]
   (build-turn {:current_time_with_timezone "2026-10-20T10:01:00+00:00"}))
  ([context]
   {:message   "Show the count of orders by created month as a line chart."
    :context   context
    :responses [(build-orders-by-month "msg-1-call") (answer "msg-1" "Here is the chart.")]}))

(defn- built-ids
  "`[chart-id query-id query]` of the chart that the conversation `conversation-id` stored, other than the charts
  with an id in `excluded`."
  [conversation-id excluded]
  (let [state (t2/select-one-fn :state :model/MetabotMessage
                                :conversation_id conversation-id
                                :role            :assistant
                                {:order-by [[:id :desc]]})
        [[chart-id {query-id :query_id}] :as charts] (remove (comp (set excluded) key) (:charts state))]
    (when (= 1 (count charts))
      [chart-id query-id (get-in state [:queries query-id])])))

(defn- with-new-uuids
  "`query` with a new `:lib/uuid` in each clause, as the browser sends it after it builds the query again."
  [query]
  (walk/postwalk #(cond-> % (and (map? %) (:lib/uuid %)) (assoc :lib/uuid (str (random-uuid)))) query))

(defn- line-chart-config
  "A chart config of the count of orders by month, as the browser sends it, shown as `display-type`."
  [display-type]
  {:title        "Orders by month"
   :display_type display-type
   :series       {"count" {:x            {:name "CREATED_AT" :type "datetime"}
                           :y            {:name "count" :type "number"}
                           :x_values     ["2024-01-01" "2024-02-01" "2024-03-01" "2024-04-01"]
                           :y_values     [10 20 15 30]
                           :display_name "Count"
                           :chart_type   display-type}}})

(defn- viewing-the-built-chart
  "A `:context` function (see [[run-turns!]]) for a turn that views the query that the conversation built, as the
  ad-hoc item `item-id` with a chart of `display-type` on screen. `change` changes the query first. The function puts
  `[chart-id query-id]` of the built chart into the atom `built`. It leaves out the charts with an id in `excluded`."
  [{:keys [built item-id display-type change excluded] :or {change identity}}]
  (fn [previous]
    (let [[chart-id query-id query] (built-ids (:conversation-id previous) excluded)]
      (reset! built [chart-id query-id])
      {:current_time_with_timezone "2026-10-20T10:02:00+00:00"
       :user_is_viewing            [{:id            item-id
                                     :type          "adhoc"
                                     :query         (change (with-new-uuids query))
                                     :chart_configs [(line-chart-config display-type)]}]})))

(defn- built-chart-line
  "The line that names the chart `chart-id` that Metabot built, of `chart-type`, with the query `query-id`."
  [chart-id chart-type query-id]
  (format "This is chart %s (%s), which you built in this conversation. The query is the same as query %s."
          chart-id chart-type query-id))

(defn- query-text?
  "Whether `message` holds the text of a query."
  [message]
  (boolean (re-find #"(?m)^Query:" message)))

(deftest later-turn-names-the-chart-metabot-built-test
  (let [built                     (atom nil)
        item-id                   (str (random-uuid))
        requests                  (run-turns! [(build-turn)
                                               {:message  "Make it a bar chart."
                                                :context  (viewing-the-built-chart {:built        built
                                                                                    :item-id      item-id
                                                                                    :display-type "line"})
                                                :response (answer "msg-2" "Done.")}])
        [_ last-of-turn-1 turn-2] requests
        [chart-id query-id]       @built
        message                   (last (user-messages turn-2))]
    (testing "turn 1 builds a chart with a query that has an ID of its own"
      (is (= 3 (count requests)))
      (is (string? chart-id))
      (is (string? query-id))
      (is (not= item-id query-id)))
    (testing "turn 2 names the chart and the query that turn 1 built, in place of the query text"
      (is (str/includes? message (built-chart-line chart-id "line" query-id)))
      (is (not (query-text? message))))
    (testing "the IDs of this turn's item and the database stay"
      (is (str/includes? message (str "Query ID: " item-id "\n")))
      (is (str/includes? message (str "Chart Config IDs (for analyze_chart tool): " item-id "\n")))
      (is (str/includes? message (str "Database ID: " (mt/id) "\n"))))
    ;; DeepSeek's thinking directive is left out, as in [[turn-with-a-tool-call-replays-as-sent-test]].
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(defn- with-a-total-filter
  "`query` with one more filter: a total over 100."
  [query]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp query)
        (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :total)) 100))
        (dissoc :lib/metadata))))

(deftest later-turn-with-a-changed-query-sends-the-query-test
  (let [built                     (atom nil)
        [_ last-of-turn-1 turn-2] (run-turns! [(build-turn)
                                               {:message  "Only orders with a total over 100."
                                                :context  (viewing-the-built-chart {:built        built
                                                                                    :item-id      (str (random-uuid))
                                                                                    :display-type "line"
                                                                                    :change       with-a-total-filter})
                                                :response (answer "msg-2" "Done.")}])
        message                   (last (user-messages turn-2))]
    (testing "a query that differs from the built one goes out in full"
      (is (query-text? message))
      (is (not (str/includes? message "which you built in this conversation"))))
    ;; DeepSeek's thinking directive is left out, as in [[turn-with-a-tool-call-replays-as-sent-test]].
    (check-turn-edge last-of-turn-1 turn-2 {"deepseek" [:thinking]})))

(deftest built-query-from-a-deleted-answer-sends-the-query-test
  (let [built          (atom nil)
        [_ _ _ turn-3] (run-turns! [(viewing-turn 0 [])
                                    (build-turn)
                                    {:message  "Show the count of orders by created month as a line chart."
                                     :retry?   true
                                     :context  (viewing-the-built-chart {:built        built
                                                                         :item-id      (str (random-uuid))
                                                                         :display-type "line"})
                                     :response (answer "msg-3" "Here is the chart.")}])
        message        (last (user-messages turn-3))]
    (testing "precondition: the context function found the built chart before the retry deleted it"
      (is (some? (first @built))))
    (testing "precondition: the retry replays the first turn, so its block is a later-turn block"
      (is (= 2 (count (user-messages turn-3))))
      (is (re-find #"^<context>\n\nCurrent date: " message)))
    (testing "a retry deletes the answer that built the chart, so the query goes out in full"
      (is (query-text? message))
      (is (not (str/includes? message "which you built in this conversation"))))))

(defn- tool-call
  "A response that calls the tool `function` with `arguments`."
  [id function arguments]
  (mut/mock-llm-response [{:type :start :id id}
                          {:type :tool-input :id id :function function :arguments arguments}]))

(deftest later-turn-names-the-chart-after-run-query-ran-its-query-again-test
  (let [built    (atom nil)
        requests (run-turns! [(assoc (build-turn)
                                     :responses [(build-orders-by-month "msg-1-call")
                                                 (tool-call "msg-1-run" "run_query" {:query (orders-by-month-query)})
                                                 (answer "msg-1" "Here is the chart.")])
                              {:message  "Make it a bar chart."
                               :context  (viewing-the-built-chart {:built        built
                                                                   :item-id      (str (random-uuid))
                                                                   :display-type "line"})
                               :response (answer "msg-2" "Done.")}])
        [chart-id query-id] @built
        run-id   (some #(when (= :tool-output (:type %))
                          (second (re-find #"^<query_results query_id=\"([^\"]+)\"" (:output (:result %)))))
                       (:input (last requests)))
        message  (last (user-messages (last requests)))]
    (testing "precondition: the run stored the query again, under a second ID"
      (is (string? run-id))
      (is (not= query-id run-id)))
    (testing "the next turn names the chart on screen, with the query that it shows"
      (is (str/includes? message (built-chart-line chart-id "line" query-id)))
      (is (not (query-text? message))))))

(deftest next-turn-tools-use-the-short-line-ids-test
  (mt/with-model-cleanup [:model/Card]
    (let [built       (atom nil)
          old-id      (str (random-uuid))
          item-id     (str (random-uuid))
          turn-1      (build-turn {:current_time_with_timezone "2026-10-20T10:01:00+00:00"
                                   :user_is_viewing            [(assoc (orders-table-item)
                                                                       :id            old-id
                                                                       :chart_configs [(line-chart-config "line")])]})
          ;; The IDs of the built chart exist only after turn 1, so each call is made when the LLM call runs.
          call        (fn [id function arguments-fn]
                        #(tool-call id function (arguments-fn @built)))
          description "The number of orders in each month."
          requests    (run-turns!
                       [turn-1
                        {:message   "Analyze this chart, then make it a bar chart, run it and save it."
                         :context   (viewing-the-built-chart {:built        built
                                                              :item-id      item-id
                                                              :display-type "line"
                                                              :excluded     [old-id]})
                         :responses [(call "call-analyze" "analyze_chart" (constantly {:chart_config_id item-id}))
                                     (call "call-analyze-old" "analyze_chart" (constantly {:chart_config_id old-id}))
                                     (call "call-edit" "edit_chart" (fn [[chart-id]]
                                                                      {:chart_id         chart-id
                                                                       :new_viz_settings {:chart_type "bar"}
                                                                       :title            "Orders by month"
                                                                       :description      description}))
                                     (call "call-run" "run_query" (fn [[_ query-id]] {:query_id query-id}))
                                     (call "call-save" "save_entity" (fn [[chart-id]]
                                                                       {:chart_id    chart-id
                                                                        :name        "Orders by month"
                                                                        :description description
                                                                        :destination {:target_type   "collection"
                                                                                      :collection_id nil}}))
                                     (answer "msg-2" "Done.")]}])
          [chart-id query-id] @built
          outputs     (into {}
                            (keep #(when (= :tool-output (:type %)) [(:id %) %]))
                            (:input (last requests)))]
      (testing "turn 2 names the chart with the IDs that the tools take"
        (is (str/includes? (last (user-messages (nth requests 2))) (built-chart-line chart-id "line" query-id))))
      (testing "each tool succeeds with the ID that the block names"
        (doseq [id ["call-analyze" "call-edit" "call-run" "call-save"]]
          (testing id
            (is (=? {:result {:output string?}} (get outputs id)))
            (is (not (:error (:result (get outputs id))))))))
      (testing "analyze_chart fails with the item ID of turn 1"
        (is (=? {:result {:error {:code :metabase.metabot.tools.analyze-chart/chart-config-not-found}}}
                (get outputs "call-analyze-old"))))
      ;; DeepSeek's thinking directive is left out, as in [[turn-with-a-tool-call-replays-as-sent-test]].
      (check-turn-edge (nth requests 1) (nth requests 2) {"deepseek" [:thinking]}))))
