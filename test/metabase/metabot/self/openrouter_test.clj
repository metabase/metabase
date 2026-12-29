(ns metabase.metabot.self.openrouter-test
  (:require
   [clj-http.client :as http]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [medley.core :as m]
   [metabase.llm.settings :as llm.settings]
   [metabase.metabot.self.core :as self.core]
   [metabase.metabot.self.debug :as debug]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.premium-features.core :as premium-features]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private byok-credentials
  "What a resolved OpenRouter connection hands the adapter: adapters read credentials only, never settings."
  {:api-key "sk-or-v1-byok" :base-url "https://openrouter.ai/api"})

(defn- fixture
  "Load cached OpenRouter raw chunks, or capture from the API when `*live*` / no cache."
  [fixture-name opts]
  (metabot.tu/raw-fixture
   fixture-name
   #(openrouter/openrouter-raw (merge {:model       "anthropic/claude-haiku-4-5"
                                       :credentials byok-credentials}
                                      opts))))

;;; ──────────────────────────────────────────────────────────────────
;;; openrouter-request-body prompt-caching tests
;;; ──────────────────────────────────────────────────────────────────

(deftest ^:parallel request-body-anthropic-system-cached-block-test
  (testing "anthropic models wrap the system prompt in a single cache_control content block"
    (let [body (openrouter/openrouter-request-body
                {:model  "anthropic/claude-haiku-4.5"
                 :system "You are a helpful assistant."
                 :input  [{:role :user :content "hi"}]})]
      (is (= {:role    "system"
              :content [{:type          "text"
                         :text          "You are a helpful assistant."
                         :cache_control {:type "ephemeral"}}]}
             (-> body :messages first))))))

(deftest ^:parallel request-body-anthropic-system-sentinel-split-test
  (testing "anthropic models split the system prompt at the sentinel into cached prefix + uncached suffix"
    (let [body (openrouter/openrouter-request-body
                {:model  "anthropic/claude-haiku-4.5"
                 :system "Stable prefix content.\n\n<<<METABOT_CACHE_BREAKPOINT>>>\n\nDynamic suffix content."
                 :input  [{:role :user :content "hi"}]})]
      (is (= {:role    "system"
              :content [{:type          "text"
                         :text          "Stable prefix content."
                         :cache_control {:type "ephemeral"}}
                        {:type "text"
                         :text "Dynamic suffix content."}]}
             (-> body :messages first))))))

(deftest ^:parallel request-body-openai-system-plain-string-test
  (testing "openai models get a plain string system message with no cache markup"
    (let [body (openrouter/openrouter-request-body
                {:model  "openai/gpt-5.4"
                 :system "You are a helpful assistant."
                 :input  [{:role :user :content "hi"}]})]
      (is (= {:role "system" :content "You are a helpful assistant."}
             (-> body :messages first))))))

(deftest ^:parallel request-body-no-system-message-test
  (testing "no system message is added when system is not provided"
    (let [body (openrouter/openrouter-request-body
                {:model "anthropic/claude-haiku-4.5"
                 :input [{:role :user :content "hi"}]})]
      (is (= ["user"] (map :role (:messages body)))))))

(def ^:private history-ending-in-tool-result
  [{:role :user :content "q1"}
   {:type :tool-input :id "call-1" :function "get-time" :arguments {:tz "UTC"}}
   {:type :tool-output :id "call-1" :result {:output "12:00"}}])

(defn- cache-control-maps
  "Every map in `x` that has a `:cache_control` key."
  [x]
  (filter #(and (map? %) (contains? % :cache_control)) (tree-seq coll? seq x)))

(defn- without-cache-control
  "`x` with every `:cache_control` key removed."
  [x]
  (walk/postwalk #(cond-> % (map? %) (dissoc :cache_control)) x))

(def ^:private ephemeral {:type "ephemeral"})

(defn- anthropic-body
  "The OpenRouter body for Claude Haiku 4.5 with a system prompt and one tool, for `input`."
  [input]
  (openrouter/openrouter-request-body
   {:model  "anthropic/claude-haiku-4.5"
    :system "You are a helpful assistant."
    :tools  [(metabot.tu/get-time-tool)]
    :input  input}))

(deftest ^:parallel request-body-anthropic-history-cache-breakpoint-test
  (let [body                     (anthropic-body history-ending-in-tool-result)
        [_system user call tool] (:messages body)]
    (testing "the tool result is a text block that carries the history marker"
      (is (= {:role         "tool"
              :tool_call_id "call-1"
              :content      [{:type "text" :text "12:00" :cache_control ephemeral}]}
             (select-keys tool [:role :tool_call_id :content]))))
    (testing "the user message is a text block with no marker"
      (is (= [{:type "text" :text "q1"}] (:content user))))
    (testing "the assistant tool-call message keeps nil content"
      (is (=? {:role "assistant" :tool_calls [{:id "call-1"}]} call))
      (is (nil? (:content call))))
    (testing "the system block keeps its marker"
      (is (= ephemeral (-> body :messages first :content first :cache_control))))
    (testing "no top-level cache_control"
      (is (not (contains? body :cache_control))))
    (testing "two markers in all, none on the tools"
      (is (= 2 (count (cache-control-maps body))))
      (is (empty? (cache-control-maps (:tools body)))))))

(deftest ^:parallel request-body-anthropic-no-system-cache-breakpoint-test
  (testing "a Claude body with no system prompt marks the last block of the last message"
    (doseq [[label extra] {"plain chat"        {}
                           "structured output" {:schema {:type       "object"
                                                         :properties {:answer {:type "string"}}}}}]
      (testing label
        (let [body (openrouter/openrouter-request-body
                    (merge {:model "anthropic/claude-haiku-4.5"
                            :input [{:role :user :content "hi"}]}
                           extra))]
          (is (= [{:type "text" :text "hi" :cache_control ephemeral}]
                 (-> body :messages last :content)))
          (is (not (contains? body :cache_control)))
          (is (= 1 (count (cache-control-maps body)))))))))

(deftest ^:parallel request-body-anthropic-shape-is-stable-across-calls-test
  (testing "every message has the same shape in the next call, so call k is a prefix of call k+1 without markers"
    (let [call-k       (:messages (anthropic-body history-ending-in-tool-result))
          call-k+1     (:messages (anthropic-body
                                   (into history-ending-in-tool-result
                                         [{:type :text :text "Checking."}
                                          {:type :tool-input :id "call-2" :function "get-time" :arguments {:tz "CET"}}
                                          {:type :tool-output :id "call-2" :result {:output "13:00"}}])))
          prefix-count (count call-k)]
      (is (= (without-cache-control call-k)
             (without-cache-control (subvec call-k+1 0 prefix-count))))
      (testing "the merged assistant message sends its text as a block with its tool calls"
        (is (=? {:role       "assistant"
                 :content    [{:type "text" :text "Checking."}]
                 :tool_calls [{:id "call-2"}]}
                (get call-k+1 prefix-count))))
      (testing "the marker moves to the last block of call k+1"
        (is (= [{:type "text" :text "13:00" :cache_control ephemeral}]
               (:content (last call-k+1))))
        (is (= [{:type "text" :text "12:00"}]
               (:content (get call-k+1 (dec prefix-count)))))))))

(deftest ^:parallel request-body-anthropic-unmarkable-last-message-test
  (testing "a last message with blank content keeps it and gets no history marker"
    (doseq [content ["" "  "]]
      (testing (pr-str content)
        (let [body (anthropic-body [{:role :user :content "q1"}
                                    {:role :assistant :content "a1"}
                                    {:role :user :content content}])]
          (is (= content (-> body :messages last :content)))
          (is (not (contains? body :cache_control)))
          (is (= ephemeral (-> body :messages first :content first :cache_control)))
          (testing "the history before it keeps its turn-start marker"
            (is (= [{:type "text" :text "a1" :cache_control ephemeral}]
                   (-> body :messages (get 2) :content)))
            (is (= 2 (count (cache-control-maps body))))))))))

(defn- marked-message-indexes
  "The indexes of the messages of `body`, after the system message, that have a block with a marker."
  [body]
  (keep-indexed (fn [i message] (when (and (pos? i) (seq (cache-control-maps (:content message)))) i))
                (:messages body)))

(defn- carried-over-indexes
  "The indexes of the marked messages of `earlier`, after the system message, whose prefix `later` sends again
  unchanged. A cache entry written at such a marker can serve `later`."
  [earlier later]
  (let [earlier-messages (without-cache-control (:messages earlier))
        later-messages   (without-cache-control (:messages later))]
    (filter #(and (< % (count later-messages))
                  (= (subvec earlier-messages 0 (inc %)) (subvec later-messages 0 (inc %))))
            (marked-message-indexes earlier))))

(def ^:private slack-turn-1
  "A first turn with one tool call, as Slack replays it: the `<context>` block of the user message is not replayed."
  [{:role :user :content "q1"}
   {:type :tool-input :id "call-1" :function "get-time" :arguments {:tz "UTC"}}
   {:type :tool-output :id "call-1" :result {:output "12:00"}}
   {:role :assistant :content "a1"}])

(deftest ^:parallel request-body-anthropic-history-carries-over-without-context-replay-test
  (testing "a later turn reads the history of an earlier turn, also when the history drops the `<context>` block"
    (let [turn-2 (anthropic-body (conj slack-turn-1 {:role :user :content "<context>t2</context>q2"}))
          turn-3 (anthropic-body (into slack-turn-1 [{:role :user :content "q2"}
                                                     {:role :assistant :content "a2"}
                                                     {:role :user :content "<context>t3</context>q3"}]))]
      (testing "turn 3 has a marker after a carried-over entry, so that it can read the entry"
        (is (some #(< % (last (marked-message-indexes turn-3)))
                  (carried-over-indexes turn-2 turn-3)))))))

(defn- sequential-tool-calls
  "`n` tool calls one after another, each a call and its result."
  [n]
  (for [i    (range n)
        part [{:type :tool-input :id (str "call-2-" i) :function "get-time" :arguments {:tz "UTC"}}
              {:type :tool-output :id (str "call-2-" i) :result {:output "12:00"}}]]
    part))

(deftest ^:parallel request-body-anthropic-history-carries-over-after-many-tool-calls-test
  (testing "turn 3 marks the exact position of the turn-2 entry, so the read does not depend on how many tool calls
            turn 2 made (Anthropic looks back at most 20 blocks from a marker)"
    (doseq [n [1 12]]
      (testing (str n " sequential tool calls in turn 2")
        (let [turn-2 (anthropic-body (conj slack-turn-1 {:role :user :content "<context>t2</context>q2"}))
              turn-3 (anthropic-body (-> slack-turn-1
                                         (conj {:role :user :content "q2"})
                                         (into (sequential-tool-calls n))
                                         (into [{:role :assistant :content "a2"}
                                                {:role :user :content "<context>t3</context>q3"}])))]
          (is (some (set (marked-message-indexes turn-3))
                    (carried-over-indexes turn-2 turn-3))))))))

(deftest ^:parallel request-body-anthropic-cache-marker-count-test
  (testing "a long conversation sends 4 markers, the Anthropic limit: system, previous turn start, turn start, last block"
    (let [turns (for [n (range 1 6)
                      part [{:role :user :content (str "q" n)}
                            {:type :tool-input :id (str "call-" n) :function "get-time" :arguments {:tz "UTC"}}
                            {:type :tool-output :id (str "call-" n) :result {:output "12:00"}}
                            {:role :assistant :content (str "a" n)}]]
                  part)
          body  (anthropic-body (conj (vec turns) {:role :user :content "q6"}))]
      (is (= 4 (count (cache-control-maps body))))))
  (testing "a first turn has no turn-start marker: only the system message and the last message have one"
    (let [body (anthropic-body [{:role :user :content "q1"}])]
      (is (= 2 (count (cache-control-maps body))))
      (is (= [1] (marked-message-indexes body))))))

(deftest ^:parallel request-body-non-anthropic-no-cache-control-test
  (testing "other models get no cache_control anywhere in the body, and string content"
    (doseq [model ["openai/gpt-5.4" "z-ai/glm-5.3" "some-vendor/anthropic-like"]]
      (testing model
        (let [body (openrouter/openrouter-request-body
                    {:model  model
                     :system "You are a helpful assistant."
                     :tools  [(metabot.tu/get-time-tool)]
                     :input  history-ending-in-tool-result})]
          (is (not (contains? body :cache_control)))
          (is (empty? (cache-control-maps body)))
          (is (every? (some-fn string? nil?) (map :content (:messages body)))))))))

;;; ──────────────────────────────────────────────────────────────────
;;; Temperature gating
;;; ──────────────────────────────────────────────────────────────────

(defn- request-body-temperature
  [model]
  (:temperature (openrouter/openrouter-request-body {:model       model
                                                     :input       [{:role :user :content "hi"}]
                                                     :temperature 0.3})))

(deftest ^:parallel request-body-drops-temperature-for-models-that-reject-it-test
  (testing "the GPT-5, GPT-6 and o-series families take no explicit temperature"
    (doseq [model ["openai/gpt-6.2-astra" "openai/gpt-6.2-sol" "openai/gpt-5.6-sol" "openai/gpt-5.5-pro" "openai/gpt-5.4"
                   "openai/gpt-5.4-mini" "openai/o1" "openai/o3-mini"]]
      (testing model
        (is (nil? (request-body-temperature model))))))
  (testing "Mistral 5 controls it by reasoning effort"
    (is (nil? (request-body-temperature "mistralai/mistral-5-flash"))))
  (testing "neither does current-generation Claude, whose OpenRouter ids use dots for the minor version"
    (doseq [model ["anthropic/claude-fable-5" "anthropic/claude-opus-5" "anthropic/claude-opus-4.8"
                   "anthropic/claude-opus-4.7" "anthropic/claude-sonnet-5"
                   "anthropic/claude-haiku-5.5"]]
      (testing model
        (is (nil? (request-body-temperature model)))))))

(deftest ^:parallel request-body-keeps-temperature-for-models-that-accept-it-test
  (testing "every other whitelisted model still gets the profile's temperature"
    (doseq [model ["anthropic/claude-opus-4.5" "anthropic/claude-sonnet-4.5" "anthropic/claude-haiku-4.5"
                   "deepseek/deepseek-v4-pro" "mistralai/mistral-large-4-0"
                   "mistralai/mistral-medium-3-5" "z-ai/glm-5.2"]]
      (testing model
        (is (= 0.3 (request-body-temperature model))))))
  (testing "the 4.6 Claudes accept temperature only while reasoning is off — enabled thinking rejects it"
    (doseq [model ["anthropic/claude-opus-4.6" "anthropic/claude-sonnet-4.6"]]
      (testing model
        (is (nil? (request-body-temperature model)))
        (is (= 0.3 (:temperature (openrouter/openrouter-request-body
                                  {:model       model
                                   :input       [{:role :user :content "hi"}]
                                   :temperature 0.3
                                   :reasoning?  false}))))))))

(deftest ^:parallel request-body-omits-temperature-when-none-is-supplied-test
  (testing "a request with no temperature is unchanged either way"
    (doseq [model ["openai/gpt-5.4" "anthropic/claude-haiku-4.5"]]
      (testing model
        (is (not (contains? (openrouter/openrouter-request-body {:model model
                                                                 :input [{:role :user :content "hi"}]})
                            :temperature)))))))

;;; ──────────────────────────────────────────────────────────────────
;;; openrouter-request-body tool_choice tests
;;; ──────────────────────────────────────────────────────────────────

(deftest ^:parallel request-body-no-required-tool-choice-model-downgrades-schema-tool-choice-test
  (testing "the structured-output forced tool call is downgraded to auto"
    (doseq [model ["qwen/qwen3.8-max-0902" "anthropic/claude-fable-5.1"]]
      (testing model
        (let [body (openrouter/openrouter-request-body
                    {:model  model
                     :input  [{:role :user :content "hi"}]
                     :schema {:type "object" :properties {:answer {:type "string"}}}})]
          (is (=? {:tool_choice "auto"
                   :tools       [{:function {:name "structured_output"}}]}
                  body)))))))

(deftest ^:parallel request-body-no-required-tool-choice-model-downgrades-explicit-tool-choice-test
  (testing "an explicit tool_choice required is downgraded too"
    (doseq [model ["qwen/qwen3.8-max-0902" "anthropic/claude-fable-5.1"]]
      (testing model
        (let [body (openrouter/openrouter-request-body
                    {:model       model
                     :input       [{:role :user :content "hi"}]
                     :tools       [{:tool-name "get_thing"
                                    :doc       "Get a thing."
                                    :schema    [:=> [:cat [:map [:id :int]]] :any]
                                    :fn        identity}]
                     :tool_choice "required"})]
          (is (= "auto" (:tool_choice body))))))))

(deftest ^:parallel request-body-no-required-tool-choice-model-leaves-auto-tool-choice-test
  (testing "a tool_choice that is already auto is left alone for qwen3.8-max"
    (let [body (openrouter/openrouter-request-body
                {:model       "qwen/qwen3.8-max-0902"
                 :input       [{:role :user :content "hi"}]
                 :tools       [{:tool-name "get_thing"
                                :doc       "Get a thing."
                                :schema    [:=> [:cat [:map [:id :int]]] :any]
                                :fn        identity}]
                 :tool_choice "auto"})]
      (is (= "auto" (:tool_choice body))))))

(deftest ^:parallel request-body-other-models-keep-required-tool-choice-test
  (testing "models that accept a forced tool call keep tool_choice required"
    (doseq [model ["anthropic/claude-haiku-4.5" "anthropic/claude-fable-5" "openai/gpt-5.4" "z-ai/glm-5.2"]]
      (testing model
        (let [body (openrouter/openrouter-request-body
                    {:model  model
                     :input  [{:role :user :content "hi"}]
                     :schema {:type "object" :properties {:answer {:type "string"}}}})]
          (is (= "required" (:tool_choice body))))))))

;;; ──────────────────────────────────────────────────────────────────
;;; Reasoning directive tests
;;; ──────────────────────────────────────────────────────────────────

(defn- body-for
  "The request body for `opts`, with a stock user message."
  [opts]
  (openrouter/openrouter-request-body (merge {:input [{:role :user :content "hi"}]} opts)))

(deftest ^:parallel reasoning-model?-test
  (are [model expected] (= expected (openrouter/reasoning-model? model))
    "anthropic/claude-sonnet-4.6" true
    "anthropic/claude-fable-5"    true
    "moonshotai/kimi-k3"          true
    "z-ai/glm-5.2"                true
    "openai/gpt-5.5"              true
    "openai/gpt-5.6-sol"          true
    "openai/gpt-5.4"              true
    "openai/gpt-5.4-mini"         true
    "anthropic/claude-haiku-4.5"  false
    "anthropic/claude-opus-4.5"   false
    "not/a-model"                 false
    nil                           false))

(deftest ^:parallel request-body-reasoning-directive-test
  (testing "renderable models get an explicit enable by default"
    (is (= {:enabled true} (:reasoning (body-for {:model "anthropic/claude-sonnet-4.6"})))))
  (testing ":reasoning? false gets an explicit disable"
    (is (= {:enabled false} (:reasoning (body-for {:model "anthropic/claude-sonnet-4.6" :reasoning? false})))))
  (testing "structured output gets an explicit disable"
    (is (= {:enabled false} (:reasoning (body-for {:model "z-ai/glm-5.2" :schema {:type "object"}})))))
  (testing "a forced tool call gets an explicit disable: probed live, Anthropic upstreams do no reasoning under it"
    (is (= {:enabled false}
           (:reasoning (body-for {:model       "anthropic/claude-sonnet-4.6"
                                  :tools       [{:tool-name "get_thing"
                                                 :doc       "Get a thing."
                                                 :schema    [:=> [:cat [:map [:id :int]]] :any]
                                                 :fn        identity}]
                                  :tool_choice "required"})))))
  (testing "qwen's required->auto downgrade lands first, so its directive stays enabled"
    (is (= {:enabled true}
           (:reasoning (body-for {:model       "qwen/qwen3.8-max-0902"
                                  :tools       [{:tool-name "get_thing"
                                                 :doc       "Get a thing."
                                                 :schema    [:=> [:cat [:map [:id :int]]] :any]
                                                 :fn        identity}]
                                  :tool_choice "required"})))))
  (testing "mandatory-reasoning models get no directive instead of a rejected disable"
    (is (not (contains? (body-for {:model "anthropic/claude-fable-5" :reasoning? false}) :reasoning)))
    (is (not (contains? (body-for {:model "qwen/qwen3.8-max-0902" :schema {:type "object"}}) :reasoning))))
  (testing "renderable-default models never get a directive, even under structured output:
            they stream summaries server-side by default and an explicit enable suppresses
            gpt-5.6's reasoning entirely"
    (is (not (contains? (body-for {:model "openai/gpt-5.5"}) :reasoning)))
    (is (not (contains? (body-for {:model "openai/gpt-5.6-sol"}) :reasoning)))
    (is (not (contains? (body-for {:model "openai/gpt-5.5" :schema {:type "object"}}) :reasoning)))
    (is (not (contains? (body-for {:model "openai/gpt-5.5" :reasoning? false}) :reasoning))))
  (testing "budget-only models never get a directive"
    (is (not (contains? (body-for {:model "anthropic/claude-haiku-4.5"}) :reasoning))))
  (testing "enabling reasoning drops :temperature for anthropic models (rejected while thinking)"
    (let [body (body-for {:model "anthropic/claude-sonnet-4.6" :temperature 0.3})]
      (is (= {:enabled true} (:reasoning body)))
      (is (not (contains? body :temperature)))))
  (testing "other renderable models keep their temperature alongside the enable"
    (is (=? {:reasoning   {:enabled true}
             :temperature 0.3}
            (body-for {:model "z-ai/glm-5.2" :temperature 0.3})))))

(deftest ^:parallel mandatory-reasoning-forced-tool-call-floor-test
  (testing "a forced tool call on a mandatory-reasoning model gets its max_tokens cap floored"
    ;; safety net — its reasoning cannot be disabled and bills against the same budget as the
    ;; tool call; theory vs practice in openrouter/forced-tool-call-token-floor
    (are [expected opts] (= expected (:max_tokens (body-for (assoc opts :model "qwen/qwen3.8-max-0902"))))
      2048  {:schema {:type "object"} :max-tokens 512}
      4096  {:schema {:type "object"} :max-tokens 4096}
      ;; uncapped by the caller, so the default cap applies — already far above the floor
      32000 {:schema {:type "object"}}
      512   {:max-tokens 512}))
  (testing "z-ai/glm-5.3-flash rejects the disable, so a forced call gets the floor and no directive"
    (let [body (body-for {:model "z-ai/glm-5.3-flash" :schema {:type "object"} :max-tokens 512})]
      (is (= 2048 (:max_tokens body)))
      (is (not (contains? body :reasoning)))))
  (testing "google/gemini-3.8-flash rejects the disable, so a forced call gets the floor and no directive"
    (let [body (body-for {:model "google/gemini-3.8-flash" :schema {:type "object"} :max-tokens 512})]
      (is (= 2048 (:max_tokens body)))
      (is (not (contains? body :reasoning)))))
  (testing "Mistral's always-reasoning models get the floor and no directive"
    (doseq [model ["mistralai/mistral-5-flash" "mistralai/mistral-large-4-0"]]
      (testing model
        (let [body (body-for {:model model :schema {:type "object"} :max-tokens 512})]
          (is (= 2048 (:max_tokens body)))
          (is (not (contains? body :reasoning)))))))
  (testing "a non-mandatory model keeps its cap — it got the disable instead"
    (let [body (body-for {:model "anthropic/claude-sonnet-4.6" :schema {:type "object"} :max-tokens 512})]
      (is (= 512 (:max_tokens body)))
      (is (= {:enabled false} (:reasoning body)))))
  (testing "the floor is keyed on the mandatory flag, not the class: the renderable-default pros get it too"
    (doseq [model ["openai/gpt-6.2-astra" "openai/gpt-6.2-sol" "openai/gpt-5.5-pro" "openai/gpt-5.4-pro"]]
      (testing model
        (let [body (body-for {:model model :schema {:type "object"} :max-tokens 512})]
          (is (= 2048 (:max_tokens body)))
          (is (not (contains? body :reasoning))))
        (is (= 512 (:max_tokens (body-for {:model model :max-tokens 512})))))))
  (testing "a non-mandatory renderable-default model keeps its cap and still gets no directive"
    (let [body (body-for {:model "openai/gpt-5.5" :schema {:type "object"} :max-tokens 512})]
      (is (= 512 (:max_tokens body)))
      (is (not (contains? body :reasoning))))))

(deftest ^:parallel reasoning-class-partition-test
  (testing "every whitelisted model is deliberately classified, and the class drives the body"
    (let [renderable         #{"anthropic/claude-fable-5.1" "anthropic/claude-fable-5" "anthropic/claude-opus-5"
                               "anthropic/claude-opus-4.8" "anthropic/claude-opus-4.7" "anthropic/claude-opus-4.6"
                               "anthropic/claude-sonnet-5"
                               "anthropic/claude-sonnet-4.6" "deepseek/deepseek-v4-pro" "deepseek/deepseek-v4-pro-0813"
                               "deepseek/deepseek-v4-flash-0731" "google/gemini-3.8-flash"
                               "mistralai/mistral-5-flash" "mistralai/mistral-large-4-0"
                               "mistralai/mistral-medium-3-5" "moonshotai/kimi-k3" "openai/gpt-5.4" "openai/gpt-5.4-mini"
                               "qwen/qwen3.8-max-0902" "z-ai/glm-5.3" "z-ai/glm-5.3-flash" "z-ai/glm-5.2"}
          renderable-default #{"openai/gpt-6.2-astra" "openai/gpt-6.2-sol" "openai/gpt-5.6-sol" "openai/gpt-5.6-terra"
                               "openai/gpt-5.6-luna" "openai/gpt-5.5" "openai/gpt-5.5-pro" "openai/gpt-5.4-pro"}
          budget             #{"anthropic/claude-opus-4.5" "anthropic/claude-sonnet-4.5" "anthropic/claude-haiku-4.5"}]
      (is (= (set (keys @#'openrouter/supported-models))
             (into renderable (concat renderable-default budget))))
      (doseq [model renderable]
        (testing model
          (is (true? (openrouter/reasoning-model? model)))
          (is (= {:enabled true} (:reasoning (body-for {:model model}))))))
      (doseq [model renderable-default]
        (testing model
          (is (true? (openrouter/reasoning-model? model)))
          (is (not (contains? (body-for {:model model}) :reasoning)))))
      (doseq [model budget]
        (testing model
          (is (false? (openrouter/reasoning-model? model)))
          (is (not (contains? (body-for {:model model}) :reasoning))))))))

(deftest ^:parallel openrouter-reasoning-deltas-become-reasoning-parts-test
  (testing "flat delta.reasoning strings stream as a reasoning part ahead of the text"
    (is (=? [{:type :start}
             {:type :reasoning :text "Let me think about 2+2."}
             {:type :text :text "4"}
             {:type :usage}]
            (into [] (comp (openrouter/openrouter->aisdk-chunks-xf)
                           (self.core/aisdk-xf))
                  [{:id      "gen-1"
                    :model   "anthropic/claude-sonnet-4.6"
                    :choices [{:delta {:role "assistant" :reasoning "Let me think"}}]}
                   {:choices [{:delta {:reasoning " about 2+2."}}]}
                   {:choices [{:delta {:content "4"}}]}
                   {:choices [{:delta {} :finish_reason "stop"}]
                    :usage   {:prompt_tokens 8 :completion_tokens 1 :total_tokens 9}}])))))

;;; ──────────────────────────────────────────────────────────────────
;;; Default cap fit check
;;; ──────────────────────────────────────────────────────────────────

;; Claude Haiku 4.5 has a 200,000-token window. With the 32,000 default cap, the largest prompt
;; estimate that fits is 168,000 tokens, which is 672,000 characters of JSON at 4 characters a token.

(def ^:private haiku "anthropic/claude-haiku-4.5")

(def ^:private stub-tool
  {:tool-name "get_thing"
   :doc       "Get a thing."
   :schema    [:=> [:cat [:map [:id :int]]] :any]
   :fn        identity})

(defn- letters
  "A string of `n` ASCII letters, which JSON encodes with no escapes."
  [n]
  (String. (char-array n \a)))

(defn- prompt-json-length
  "The number of characters in the JSON of the `messages` and `tools` of `body`."
  [body]
  (count (json/encode (select-keys body [:messages :tools]))))

(defn- padded-content
  "A user message text that makes the JSON of the `messages` and `tools` of the body for `opts` `n` characters long."
  [opts n]
  ;; Calibrate on non-blank content: a Claude body sends it as a marked text block, and blank content as a string.
  (let [base (prompt-json-length (openrouter/openrouter-request-body
                                  (assoc opts :input [{:role :user :content "a"}])))]
    (letters (inc (- n base)))))

(defn- body-with-json-length
  "The request body for `opts`, with one user message padded so the JSON of its `messages` and `tools` is `n`
  characters long."
  [opts n]
  (let [opts (merge {:model haiku} opts)
        body (openrouter/openrouter-request-body
              (assoc opts :input [{:role :user :content (padded-content opts n)}]))]
    (is (= n (prompt-json-length body)) "calibration")
    body))

(deftest ^:parallel request-body-drops-default-cap-when-prompt-does-not-fit-test
  (testing "an estimated 168,001-token prompt plus the 32,000 default cap exceeds Haiku 4.5's 200,000 window"
    (is (not (contains? (body-with-json-length {} (* 4 168001)) :max_tokens)))))

(deftest ^:parallel request-body-keeps-default-cap-when-prompt-fits-test
  (is (= 32000 (:max_tokens (body-with-json-length {} (* 4 150000))))))

(deftest ^:parallel request-body-always-sends-caller-cap-test
  (testing "a caller cap is sent even when the prompt does not fit with it"
    (is (= 512 (:max_tokens (body-with-json-length {:max-tokens 512} (* 4 200000)))))))

(deftest ^:parallel request-body-keeps-default-cap-for-unknown-window-test
  (testing "a model with no catalog window keeps the default cap"
    (is (= 32000 (:max_tokens (body-with-json-length {:model "some-vendor/unknown-model"} (* 4 200000)))))))

(deftest ^:parallel request-body-fit-check-runs-after-the-forced-call-floor-test
  (testing "a forced call on a mandatory-reasoning model is fit-checked after its max_tokens floor"
    (let [body (body-with-json-length {:model  "openai/gpt-5.4-pro"
                                       :schema {:type "object" :properties {:answer {:type "string"}}}}
                                      (* 4 900000))]
      (is (not (contains? body :max_tokens))))))

(deftest ^:parallel request-body-anthropic-system-counts-toward-the-fit-test
  (testing "the system prompt counts toward the estimate"
    (let [body (openrouter/openrouter-request-body {:model  haiku
                                                    :system (letters (* 4 168001))
                                                    :input  [{:role :user :content "hi"}]})]
      (is (not (contains? body :max_tokens))))))

(deftest ^:parallel request-body-default-cap-fit-boundary-test
  (testing "below the boundary: estimate 167,999"
    (is (= 32000 (:max_tokens (body-with-json-length {} 671996)))))
  (testing "at the boundary: estimate 168,000, so estimate plus cap equals the window"
    (is (= 32000 (:max_tokens (body-with-json-length {} 672000)))))
  (testing "above the boundary: 672,001 characters round up to an estimate of 168,001"
    (is (not (contains? (body-with-json-length {} 672001) :max_tokens))))
  (testing "tools count: the at-boundary message plus one tool does not fit"
    (let [content (padded-content {:model haiku} 672000)
          body    (openrouter/openrouter-request-body {:model haiku
                                                       :input [{:role :user :content content}]
                                                       :tools [stub-tool]})]
      (is (< 672000 (prompt-json-length body)))
      (is (not (contains? body :max_tokens))))))

;;; ──────────────────────────────────────────────────────────────────
;;; Streaming chunk conversion tests
;;; ──────────────────────────────────────────────────────────────────

(deftest ^:parallel openrouter-text-conv-test
  (let [raw-chunks (fixture "openrouter-text"
                            {:input [{:role :user :content "Say hello briefly, in under 10 words."}]})]
    (testing "text streaming chunks are mapped correctly"
      (is (=? [{:type :start} {:type :text-start} {:type :text-delta} {:type :text-end} {:type :usage}]
              (into [] (comp (openrouter/openrouter->aisdk-chunks-xf) (m/distinct-by :type)) raw-chunks))))
    (testing "through full pipeline produces text + usage"
      (is (=? [{:type :start}
               {:type :text :text #"Hello, .*"}
               {:type  :usage :model string?
                :usage {:promptTokens pos-int? :completionTokens pos-int?}}]
              (into [] (comp (openrouter/openrouter->aisdk-chunks-xf)
                             (self.core/aisdk-xf))
                    raw-chunks))))))

(deftest ^:parallel openrouter-tool-calls-conv-test
  (let [raw-chunks (fixture "openrouter-tool-calls"
                            {:input [{:role :user :content "What time is it in Kyiv?"}]
                             :tools [(metabot.tu/get-time-tool)]})]
    (testing "single tool call chunks are mapped correctly"
      (is (=? [{:type :start} {:type :tool-input-start} {:type :tool-input-delta} {:type :tool-input-available} {:type :usage}]
              (into [] (comp (openrouter/openrouter->aisdk-chunks-xf) (m/distinct-by :type)) raw-chunks))))
    (testing "through full pipeline produces tool-input + usage"
      (is (=? [{:type :start}
               {:type      :tool-input
                :id        string?
                :function  "get-time"
                :arguments {:tz string?}}
               {:type :usage :usage {:promptTokens pos-int? :completionTokens pos-int?}}]
              (into [] (comp (openrouter/openrouter->aisdk-chunks-xf)
                             (self.core/aisdk-xf))
                    raw-chunks))))))

(deftest ^:parallel openrouter-parallel-tool-calls-conv-test
  (let [raw-chunks (fixture "openrouter-parallel-tool-calls"
                            {:input [{:role :user :content "What time is it in Kyiv AND convert 100 EUR to USD? Use both tools in parallel."}]
                             :tools [(metabot.tu/get-time-tool)
                                     (metabot.tu/convert-currency-tool)]})]
    (testing "parallel tool calls are mapped correctly"
      (is (=? [{:type :start} {:type :tool-input-start} {:type :tool-input-delta} {:type :tool-input-available} {:type :usage}]
              (into [] (comp (openrouter/openrouter->aisdk-chunks-xf) (m/distinct-by :type)) raw-chunks))))
    (testing "through full pipeline produces two tool-inputs + usage"
      (is (=? [{:type :start}
               {:type      :tool-input
                :function  "get-time"
                :arguments {:tz string?}}
               {:type      :tool-input
                :function  "convert-currency"
                :arguments {:amount number? :from string? :to string?}}
               {:type :usage :usage {:promptTokens pos-int? :completionTokens pos-int?}}]
              (into [] (comp (openrouter/openrouter->aisdk-chunks-xf)
                             (self.core/aisdk-xf))
                    raw-chunks))))))

(deftest ^:parallel openrouter-text-and-tool-calls-conv-test
  (let [raw-chunks (fixture "openrouter-text-and-tool-calls"
                            {:input [{:role :user :content "Tell me what time it is in Kyiv. First explain what you're going to do, then call the tool."}]
                             :tools [(metabot.tu/get-time-tool)]})]
    (testing "text + tool call chunks contain expected types"
      (is (=? [{:type :start}
               {:type :text-start} {:type :text-delta} {:type :text-end}
               {:type :tool-input-start} {:type :tool-input-delta} {:type :tool-input-available}
               {:type :usage}]
              (into [] (comp (openrouter/openrouter->aisdk-chunks-xf) (m/distinct-by :type)) raw-chunks))))
    (testing "through full pipeline produces text + tool-input + usage"
      (is (=? [{:type :start}
               {:type :text :text #"(?s)I'm going to get.*call now:"}
               {:type      :tool-input
                :function  "get-time"
                :arguments {:tz string?}}
               {:type  :usage :model string?
                :usage {:promptTokens pos-int? :completionTokens pos-int?}}]
              (into [] (comp (openrouter/openrouter->aisdk-chunks-xf)
                             (self.core/aisdk-xf))
                    raw-chunks))))))

(deftest ^:parallel openrouter-lite-aisdk-xf-test
  (testing "lite-aisdk-xf streams text deltas for openrouter format"
    (let [raw-chunks (fixture "openrouter-text-and-tool-calls"
                              {:input [{:role :user :content "Tell me what time it is in Kyiv. First explain what you're going to do, then call the tool."}]
                               :tools [(metabot.tu/get-time-tool)]})
          res (into [] (comp (openrouter/openrouter->aisdk-chunks-xf)
                             (self.core/lite-aisdk-xf))
                    raw-chunks)]
      (is (=? [{:type :start}
               {:type      :tool-input
                :function  "get-time"
                :arguments {:tz string?}}
               {:type  :usage :model string?
                :usage {:promptTokens pos-int? :completionTokens pos-int?}}]
              (remove #(= (:type %) :text) res)))
      (is (< 10 (count (filter #(= (:type %) :text) res)))))))

(deftest ^:parallel openrouter-usage-cache-tokens-test
  (testing "cache read/write counts are extracted from prompt_tokens_details"
    (let [chunks [{:id      "gen-1"
                   :model   "anthropic/claude-haiku-4.5"
                   :choices [{:delta {:role "assistant" :content "Hello"}}]}
                  {:choices [{:delta {} :finish_reason "stop"}]}
                  ;; OpenRouter reports usage on a final chunk with empty choices.
                  ;; prompt_tokens is the total input; the cache buckets are a
                  ;; subset breakdown, so no summing happens on our side.
                  {:choices []
                   :usage   {:prompt_tokens         5000
                             :completion_tokens     7
                             :total_tokens          5007
                             :prompt_tokens_details {:cached_tokens      4200
                                                     :cache_write_tokens 250
                                                     :audio_tokens       0}}}]
          usage  (->> (into [] (openrouter/openrouter->aisdk-chunks-xf) chunks)
                      (filter #(= :usage (:type %)))
                      first)]
      (is (=? {:type  :usage
               :id    "gen-1"
               :model "anthropic/claude-haiku-4.5"
               :usage {:promptTokens        5000
                       :completionTokens    7
                       :cacheCreationTokens 250
                       :cacheReadTokens     4200}}
              usage)))))

(deftest ^:parallel openrouter-usage-missing-cache-details-test
  (testing "missing prompt_tokens_details (or missing cache fields) default to 0"
    (let [chunks [{:id      "gen-2"
                   :model   "openai/gpt-5.4"
                   :choices [{:delta {:role "assistant" :content "Hi"}}]}
                  {:choices [{:delta {} :finish_reason "stop"}]}
                  {:choices []
                   :usage   {:prompt_tokens 10 :completion_tokens 3 :total_tokens 13}}]
          usage  (->> (into [] (openrouter/openrouter->aisdk-chunks-xf) chunks)
                      (filter #(= :usage (:type %)))
                      first)]
      (is (= {:promptTokens        10
              :completionTokens    3
              :cacheCreationTokens 0
              :cacheReadTokens     0}
             (:usage usage))))))

(deftest openrouter-auth-preferences-test
  (mt/with-premium-features #{:metabase-ai-managed}
    (mt/with-dynamic-fn-redefs [premium-features/premium-embedding-token (constantly "proxy-token")]
      (mt/with-temporary-setting-values [llm.settings/llm-proxy-base-url "https://proxy.example"]
        (testing "Uses the connection's own credentials"
          (with-redefs [self.core/sse-reducible identity
                        self.core/reducible-with-api-errors (fn [r _ _] r)
                        debug/capture-stream    (fn [r _] r)
                        http/request            (fn [req] {:body req})]
            (is (=? {:method  :post
                     :url     "https://openrouter.ai/api/v1/chat/completions"
                     :headers {"Authorization" "Bearer sk-or-v1-byok"}
                     :body    string?}
                    (openrouter/openrouter-raw {:input       [{:role :user :content "hi"}]
                                                :credentials byok-credentials})))))
        (testing "Does not fall back to ai proxy when the connection carries no key"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"No OpenRouter API key is set"
               (openrouter/openrouter-raw {:input [{:role :user :content "hi"}]}))))
        (testing "Does not borrow the single-provider setting when the connection carries no key"
          (mt/with-temporary-setting-values [llm.settings/llm-openrouter-api-key "sk-or-v1-elsewhere"]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"No OpenRouter API key is set"
                 (openrouter/openrouter-raw {:input       [{:role :user :content "hi"}]
                                             :credentials {:api-key ""}})))))
        (testing "Throws an error if nothing is defined"
          (mt/with-temporary-setting-values [llm.settings/llm-proxy-base-url nil]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"No OpenRouter API key is set"
                 (openrouter/openrouter-raw {:input [{:role :user :content "hi"}]})))))))))

(deftest list-models-ai-proxy-unsupported-test
  (testing "ai-proxy? throws before credentials are even consulted"
    (mt/with-temporary-setting-values [llm.settings/llm-openrouter-api-key nil]
      (with-redefs [http/request (fn [_] (throw (ex-info "should never be called" {})))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"AI proxy is not supported for OpenRouter"
             (openrouter/list-models {:ai-proxy? true})))))))

(deftest openrouter-raw-ai-proxy-unsupported-test
  (testing "ai-proxy? throws before credentials are even consulted"
    (mt/with-temporary-setting-values [llm.settings/llm-openrouter-api-key nil]
      (with-redefs [http/request (fn [_] (throw (ex-info "should never be called" {})))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"AI proxy is not supported for OpenRouter"
             (openrouter/openrouter-raw {:model "anthropic/claude-haiku-4.5"
                                         :input [{:role :user :content "hi"}]
                                         :ai-proxy? true})))))))

;;; ──────────────────────────────────────────────────────────────────
;;; list-models tests
;;; ──────────────────────────────────────────────────────────────────

(deftest list-models-filters-catalog-to-whitelist-test
  (testing "list-models keeps only whitelisted models sorted by id, preferring the catalog display name"
    (mt/with-temporary-setting-values [llm.settings/llm-openrouter-api-key "sk-or-v1-test"]
      (with-redefs [http/request (fn [_]
                                   {:status 200
                                    :body   {:data [{:id "openai/gpt-5.6-sol"          :name "OpenAI: GPT-5.6 Sol"          :created 50}
                                                    {:id "openai/gpt-5.6-terra"        :name "OpenAI: GPT-5.6 Terra"        :created 49}
                                                    {:id "openai/gpt-5.6-luna"         :name "OpenAI: GPT-5.6 Luna"         :created 48}
                                                    {:id "qwen/qwen3.8-max-0902"       :name "Qwen: Qwen3.8 Max 0902"       :created 41}
                                                    {:id "qwen/qwen3.7-max"            :name "Qwen: Qwen3.7 Max"            :created 40}
                                                    {:id "openai/gpt-5.4"              :name "OpenAI: GPT-5.4"              :created 30}
                                                    {:id "openai/gpt-oss-120b:free"    :name "OpenAI: gpt-oss-120b (free)"  :created 28}
                                                    {:id "anthropic/claude-opus-5"     :name "Anthropic: Claude Opus 5"     :created 26}
                                                    {:id "anthropic/claude-sonnet-4.6"                                      :created 25}
                                                    {:id "anthropic/claude-opus-4.1"   :name "Anthropic: Claude Opus 4.1"   :created 21}
                                                    {:id "anthropic/claude-haiku-4.5"  :name "Anthropic: Claude Haiku 4.5"  :created 20}
                                                    {:id "z-ai/glm-5.3"                :name "Z.AI: GLM 5.3"                :created 15}
                                                    {:id "openai/gpt-4o"               :name "OpenAI: GPT-4o"               :created 10}
                                                    {:id "openai/gpt-5"                :name "OpenAI: GPT-5"                :created 5}]}})]
        (is (= [{:id "anthropic/claude-haiku-4.5"  :display_name "Anthropic: Claude Haiku 4.5"}
                {:id "anthropic/claude-opus-5"     :display_name "Anthropic: Claude Opus 5"}
                {:id "anthropic/claude-sonnet-4.6" :display_name "Claude Sonnet 4.6"}
                {:id "openai/gpt-5.4"              :display_name "OpenAI: GPT-5.4"}
                {:id "openai/gpt-5.6-luna"         :display_name "OpenAI: GPT-5.6 Luna"}
                {:id "openai/gpt-5.6-sol"          :display_name "OpenAI: GPT-5.6 Sol"}
                {:id "openai/gpt-5.6-terra"        :display_name "OpenAI: GPT-5.6 Terra"}
                {:id "qwen/qwen3.8-max-0902"       :display_name "Qwen: Qwen3.8 Max 0902"}
                {:id "z-ai/glm-5.3"                :display_name "Z.AI: GLM 5.3"}]
               (:models (openrouter/list-models {:credentials byok-credentials}))))))))

(deftest openrouter-raw-explicit-credentials-test
  (testing "a passed-in api-key and base-url are used over the configured ones"
    (mt/with-temporary-setting-values [llm.settings/llm-openrouter-api-key      "sk-or-v1-setting"
                                       llm.settings/llm-openrouter-api-base-url "https://configured.example"]
      (mt/with-dynamic-fn-redefs [http/request (fn [req]
                                                 (is (=? {:url     "https://explicit.example/v1/chat/completions"
                                                          :headers {"Authorization" "Bearer sk-or-v1-explicit"}}
                                                         req))
                                                 (throw (ex-info "stop" {::stop true})))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"stop"
             (openrouter/openrouter-raw {:input       [{:role :user :content "hi"}]
                                         :credentials {:api-key  "sk-or-v1-explicit"
                                                       :base-url "https://explicit.example"}})))))))

(deftest openrouter-raw-blank-credentials-do-not-borrow-the-setting-test
  (testing "a blank api-key does not fall back to the single-provider setting"
    (mt/with-temporary-setting-values [llm.settings/llm-openrouter-api-key "sk-or-v1-elsewhere"]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"No OpenRouter API key is set"
           (openrouter/openrouter-raw {:input       [{:role :user :content "hi"}]
                                       :credentials {:api-key ""}}))))))

(deftest list-models-explicit-credentials-test
  (testing "a passed-in api-key is used over the configured key"
    (mt/with-temporary-setting-values [llm.settings/llm-openrouter-api-key "sk-or-v1-setting"]
      (mt/with-dynamic-fn-redefs [http/request (fn [req]
                                                 (is (=? {:headers {"Authorization" "Bearer sk-or-v1-explicit"}}
                                                         req))
                                                 {:status 200 :body {:data []}})]
        (is (= {:models []}
               (openrouter/list-models {:credentials {:api-key "sk-or-v1-explicit"}})))))))

(deftest list-models-blank-credentials-do-not-borrow-the-setting-test
  (testing "a blank api-key does not fall back to the single-provider setting"
    (mt/with-temporary-setting-values [llm.settings/llm-openrouter-api-key "sk-or-v1-elsewhere"]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"No OpenRouter API key is set"
           (openrouter/list-models {:credentials {:api-key ""}}))))))

(deftest list-models-blank-credentials-without-configured-key-test
  (testing "throws when the passed-in api-key is blank and no key is configured"
    (mt/with-temporary-setting-values [llm.settings/llm-openrouter-api-key nil]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"No OpenRouter API key is set"
           (openrouter/list-models {:credentials {:api-key ""}}))))))
