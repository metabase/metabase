(ns metabase.metabot.self.openrouter
  "OpenRouter / Chat Completions adapter.

  OpenRouter exposes an OpenAI-compatible Chat Completions API (`/v1/chat/completions`)
  which is different from the newer OpenAI Responses API (`/v1/responses`) that our
  `openai.clj` adapter speaks.

  The agent loop produces AISDK parts as its canonical message format. This
  adapter converts those directly to Chat Completions messages."
  (:require
   [clojure.string :as str]
   [metabase.metabot.self.adapter :as adapter]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.self.core :as core]
   [metabase.metabot.self.openai.chat-completions :as chat-completions]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(def ^:private default-model "anthropic/claude-haiku-4.5")

(def ^:private provider
  (adapter/provider
   {:slug              "openrouter"
    :display-name      "OpenRouter"
    ;; attribution headers OpenRouter shows on the account's activity page
    :headers           {"HTTP-Referer" "https://metabase.com"
                        "X-Title"      "Metabase"}
    :error-fallback    #(tru "OpenRouter API error (HTTP {0})" %)
    :errors            {401 #(tru "OpenRouter API key expired or invalid")
                        402 #(tru "OpenRouter has insufficient credits")
                        403 #(tru "OpenRouter API key has insufficient permissions")
                        404 #(tru "OpenRouter model listing endpoint is unavailable")
                        429 #(tru "OpenRouter has rate limited us")
                        500 #(tru "OpenRouter returned an internal server error")
                        502 #(tru "OpenRouter upstream provider returned an error")
                        503 #(tru "OpenRouter service is unavailable")}}))

(def supported-models
  "OpenRouter models offered in the Metabot model picker, keyed by model id.
  `list-models` returns the intersection of this map with the `/v1/models` catalog.
  Mirrors the models whitelisted for the direct anthropic and openai providers; note that
  OpenRouter model IDs use dots in version numbers (`claude-haiku-4.5`), unlike the
  Anthropic API's hyphenated IDs (`claude-haiku-4-5`). Context windows are OpenRouter's
  serving limits, which can differ from the model's direct-provider window; they come from
  https://openrouter.ai/api/v1/models, taking the lower of `context_length` and
  `top_provider.context_length` since a request can be routed to any backing provider.
  OpenAI rows subtract the 128k max output from that total, recording max input like
  the direct openai adapter.

  `:reasoning` classifies what each model streams back, probed live against OpenRouter on
  2026-08-31 (all 26 models then in the catalog; rows added or renamed since carry their own
  probe notes) and cross-checked with the `reasoning` metadata in
  `GET /v1/models` (https://openrouter.ai/docs/use-cases/reasoning-tokens):
  `:renderable` streams reasoning text under an explicit `reasoning {:enabled true}`;
  `:renderable-default` streams reasoning summaries under the server default but must receive
  NO directive — an explicit enable verifiably suppresses gpt-5.6's reasoning entirely;
  `:budget-only` (`supported_efforts` nil in the catalog) silently ignores the unified enable
  and would need an explicit token budget.
  `:reasoning-mandatory?` marks models where `reasoning {:enabled false}` is rejected with a 400.
  `:required-tool-choice? false` marks models that don't support `:tool_choice \"required\"`; absent means they do."
  {"anthropic/claude-fable-5.1"      {:display-name "Claude Fable 5.1"        :context-window 1000000 :reasoning :renderable :reasoning-mandatory? true :required-tool-choice? false}
   "anthropic/claude-fable-5"        {:display-name "Claude Fable 5"          :context-window 1000000 :reasoning :renderable :reasoning-mandatory? true}
   "anthropic/claude-opus-5"         {:display-name "Claude Opus 5"           :context-window 1000000 :reasoning :renderable}
   "anthropic/claude-opus-4.8"       {:display-name "Claude Opus 4.8"         :context-window 1000000 :reasoning :renderable}
   "anthropic/claude-opus-4.7"       {:display-name "Claude Opus 4.7"         :context-window 1000000 :reasoning :renderable}
   "anthropic/claude-opus-4.6"       {:display-name "Claude Opus 4.6"         :context-window 1000000 :reasoning :renderable}
   "anthropic/claude-opus-4.5"       {:display-name "Claude Opus 4.5"         :context-window  200000 :reasoning :budget-only}
   "anthropic/claude-sonnet-5"       {:display-name "Claude Sonnet 5"         :context-window 1000000 :reasoning :renderable}
   "anthropic/claude-sonnet-4.6"     {:display-name "Claude Sonnet 4.6"       :context-window 1000000 :reasoning :renderable}
   "anthropic/claude-sonnet-4.5"     {:display-name "Claude Sonnet 4.5"       :context-window 1000000 :reasoning :budget-only}
   "anthropic/claude-haiku-4.5"      {:display-name "Claude Haiku 4.5"        :context-window  200000 :reasoning :budget-only}
   "deepseek/deepseek-v4-pro"        {:display-name "DeepSeek V4 Pro 0423"    :context-window 1048576 :reasoning :renderable}
   "deepseek/deepseek-v4-pro-0813"   {:display-name "DeepSeek V4 Pro 0813"    :context-window 1048575 :reasoning :renderable}
   "deepseek/deepseek-v4-flash-0731" {:display-name "DeepSeek V4 Flash 0731"  :context-window 1048576 :reasoning :renderable}
   ;; Gemma 4 (`google/gemma-4-31b-it`, `google/gemma-4-26b-a4b-it`) is deliberately not listed:
   ;; through OpenRouter both 31B and 26B failed Metabot smoke tests with results changing between backing hosts.
   ;; See https://linear.app/metabase/issue/BOT-1932 for details
   ;; Probed 2026-10-06. The listing passes. A chat turn passes. A title-shaped forced tool call
   ;; completes at the floored budget. A 4-round Metabot tool turn passes. OpenRouter rejects the
   ;; disable with a 400. Plain chat streams `reasoning.text`. Tool-call steps carry only
   ;; `reasoning.encrypted`. The adapter does not replay `reasoning.encrypted`, and the 4-round
   ;; tool turn worked without it on 2026-10-06.
   ;; Max output: 65,536 tokens (`max_completion_tokens`, https://openrouter.ai/api/v1/models).
   "google/gemini-3.8-flash"         {:display-name "Gemini 3.8 Flash"        :context-window 1048576 :reasoning :renderable :reasoning-mandatory? true}
   ;; Classified 2026-12-23 from the catalog: reasoning is `mandatory`, with efforts low, high and max.
   ;; Metabot eval runs and title calls through OpenRouter passed with no 400s (without `temperature`).
   "mistralai/mistral-5-flash"       {:display-name "Mistral 5 Flash"         :context-window 1048576 :reasoning :renderable :reasoning-mandatory? true}
   ;; Classified 2026-12-23. The catalog lists effort `none`, but Mistral documents that the model always reasons and
   ;; rejects `none` (https://docs.mistral.ai/inference/conversations/reasoning). Metabot eval runs and title calls
   ;; through OpenRouter passed with no 400s (without `temperature`).
   "mistralai/mistral-large-4-0"     {:display-name "Mistral Large 4"         :context-window 1048576 :reasoning :renderable :reasoning-mandatory? true}
   "mistralai/mistral-medium-3-5"    {:display-name "Mistral Medium 3.5"      :context-window  262144 :reasoning :renderable}
   ;; probed 2026-09-08: OpenRouter honors `reasoning {:enabled false}` for kimi-k3 even though the
   ;; native Moonshot API cannot turn k3's thinking off — a title-shaped forced tool call under the
   ;; disable reports 0 reasoning_tokens in usage and completes within 48 completion tokens, so the
   ;; structured path needs neither a low effort nor the mandatory max_tokens floor
   "moonshotai/kimi-k3"              {:display-name "Kimi K3"                 :context-window 1048576 :reasoning :renderable}
   ;; classified 2026-11-19 from the catalog: reasoning on by default at medium effort, like gpt-5.6, but
   ;; `mandatory` with no `none` effort, like gpt-5.5-pro. Metabot runs through OpenRouter then got no 400s, and Sol
   ;; streamed reasoning summaries without a directive. Astra streamed none, on the direct OpenAI route as well.
   "openai/gpt-6.2-astra"            {:display-name "GPT-6.2 Astra"           :context-window  922000 :reasoning :renderable-default :reasoning-mandatory? true}
   "openai/gpt-6.2-sol"              {:display-name "GPT-6.2 Sol"             :context-window  922000 :reasoning :renderable-default :reasoning-mandatory? true}
   "openai/gpt-5.6-sol"              {:display-name "GPT-5.6 Sol"             :context-window  922000 :reasoning :renderable-default}
   "openai/gpt-5.6-terra"            {:display-name "GPT-5.6 Terra"           :context-window  922000 :reasoning :renderable-default}
   "openai/gpt-5.6-luna"             {:display-name "GPT-5.6 Luna"            :context-window  922000 :reasoning :renderable-default}
   "openai/gpt-5.5"                  {:display-name "GPT-5.5"                 :context-window  922000 :reasoning :renderable-default}
   "openai/gpt-5.5-pro"              {:display-name "GPT-5.5 Pro"             :context-window  922000 :reasoning :renderable-default :reasoning-mandatory? true}
   ;; re-probed 2026-09-04 (classed :encrypted-only on 2026-08-31): under the explicit enable
   ;; both stream `reasoning.summary` text through the shared xf (~100 deltas on a hard prompt)
   ;; and accept the disable; without a directive OpenAI's default is no reasoning at all —
   ;; 0 reasoning tokens, and the mini answered the probe wrong
   "openai/gpt-5.4"                  {:display-name "GPT-5.4"                 :context-window  922000 :reasoning :renderable}
   "openai/gpt-5.4-mini"             {:display-name "GPT-5.4 Mini"            :context-window  272000 :reasoning :renderable}
   "openai/gpt-5.4-pro"              {:display-name "GPT-5.4 Pro"             :context-window  922000 :reasoning :renderable-default :reasoning-mandatory? true}
   ;; classified from the 2026-08-31 and 2026-09-03 probes of the undated `qwen/qwen3.8-max`, which OpenRouter
   ;; has retired in favor of this dated id (see `:retired-models` in `metabase.llm.provider`)
   "qwen/qwen3.8-max-0902"           {:display-name "Qwen3.8 Max 0902"        :context-window 1000000 :reasoning :renderable :reasoning-mandatory? true :required-tool-choice? false}
   ;; probed 2026-09-04 (post-dating the 2026-08-31 run): the enable streams reasoning, the
   ;; disable is rejected with a 400 (thinking-only upstream, as on native z.ai), and a forced
   ;; tool call at the floored budget completes
   "z-ai/glm-5.3"                    {:display-name "GLM-5.3"                 :context-window 1048576 :reasoning :renderable :reasoning-mandatory? true}
   ;; Probed 2026-10-06. The enable streams reasoning. OpenRouter rejects the disable with a 400.
   ;; It honors tool_choice "required". A title-shaped forced tool call completes at the floored
   ;; budget.
   "z-ai/glm-5.3-flash"              {:display-name "GLM-5.3-Flash"           :context-window 1048575 :reasoning :renderable :reasoning-mandatory? true}
   "z-ai/glm-5.2"                    {:display-name "GLM-5.2"                 :context-window 1048576 :reasoning :renderable}})

(mu/defn context-window-tokens :- [:maybe :int]
  "The input context window for `model`, or nil when it isn't one we know."
  [model :- [:maybe :string]]
  (get-in supported-models [model :context-window]))

(defn- reasoning-class
  "The `:reasoning` class [[supported-models]] records for `model`, or nil."
  [model]
  (get-in supported-models [(str model) :reasoning]))

(defn reasoning-model?
  "Whether `model` streams renderable reasoning back to us through OpenRouter.

  True for the `:renderable` and `:renderable-default` classes (see [[supported-models]]).
  Excluded: the budget-only Claudes, which silently ignore the unified enable
  (https://openrouter.ai/docs/use-cases/reasoning-tokens)."
  [model]
  (contains? #{:renderable :renderable-default} (reasoning-class model)))

(mu/defn streams-reasoning? :- :boolean
  "Registry capability. OpenRouter answers from the model name."
  [{:keys [model]} :- adapter/ResolvedRef]
  (reasoning-model? model))

(defn- reasoning-mandatory?
  "Whether OpenRouter rejects `reasoning {:enabled false}` for `model` with a 400.

  Probed live; the catalog's `mandatory` flag documents the same restriction:
  https://openrouter.ai/docs/use-cases/reasoning-tokens."
  [model]
  (boolean (get-in supported-models [(str model) :reasoning-mandatory?])))

(mu/defn list-models :- adapter/ModelListing
  "List the OpenRouter models supported by this adapter (see [[supported-models]]).
  Opts map takes `:credentials` (`{:api-key ... :base-url ...}`) from the connection serving this request,
  and throws when they are missing.
  `:ai-proxy?` is not supported for OpenRouter and throws when true."
  ([] (list-models {}))
  ([opts :- adapter/ListOpts]
   (adapter/model-listing supported-models
                          (adapter/fetch-catalog provider opts "/v1/models")
                          :name)))

;;; Streaming response → AISDK v5 chunks

(def ^:private stop-reasons
  "OpenRouter normalizes each upstream model's reason into the Chat Completions set (the raw value stays in
  `native_finish_reason`), and adds `error` for a mid-generation upstream failure."
  (assoc chat-completions/stop-reasons "error" "error"))

(defn openrouter->aisdk-chunks-xf
  "Translates Chat Completions streaming chunks into AI SDK v5 protocol chunks.

  OpenRouter streams the generic Chat Completions dialect; see
  [[chat-completions/chat-completions->aisdk-chunks-xf]]. Reasoning arrives as a flat
  `delta.reasoning` string (verified identical to the concatenation of the structured
  `reasoning_details` text blocks) and is forwarded as reasoning chunks. A delta carrying both
  `reasoning` and non-empty `content` would drop its reasoning — the shared xf classifies
  content first; accepted, unprobed risk, no such chunk observed. Display-only: the
  structured `reasoning_details` (signatures included) are not captured, so tool rounds
  re-derive their reasoning rather than continuing it — extending that would touch both this
  xf and the dialect-level replay; see the \"Preserving Reasoning\" section of
  https://openrouter.ai/docs/use-cases/reasoning-tokens."
  []
  (chat-completions/chat-completions->aisdk-chunks-xf stop-reasons {:forward-reasoning? true}))

;;; HTTP request

(defn- anthropic-model?
  "Whether an OpenRouter model id routes to Anthropic (e.g. `anthropic/claude-haiku-4.5`)."
  [model]
  (str/starts-with? (str model) "anthropic/"))

(defn- model-supports-temperature?
  "Whether an OpenRouter model id accepts an explicit `temperature`."
  [model]
  (let [model (str model)]
    (not (or (re-find #"^openai/gpt-[56]" model)
             (re-find #"^openai/o\d" model)
             ;; The catalog leaves `temperature` out of `supported_parameters` (https://openrouter.ai/api/v1/models).
             ;; Mistral's own API returns a 400 for any value but 1.0:
             ;; https://github.com/langchain-ai/langchain/issues/42541
             (re-find #"^mistralai/mistral-5" model)
             (and (anthropic-model? model)
                  (claude/model-current-gen? (subs model (count "anthropic/"))))))))

(defn- supports-required-tool-choice?
  "Whether `model` accepts `:tool_choice \"required\"`: true unless its [[supported-models]] row says otherwise."
  [model]
  (get-in supported-models [(str model) :required-tool-choice?] true))

(defn- required-tool-choice->auto
  "Downgrade `:tool_choice \"required\"` to `\"auto\"`."
  [req]
  (cond-> req
    (= "required" (:tool_choice req)) (assoc :tool_choice "auto")))

(def ^:private forced-tool-call-token-floor
  "Smallest `max_tokens` a forced tool call on a mandatory-reasoning model may be capped at.

  A safety net: in theory the un-disableable reasoning bills against the same `max_tokens` budget as the tool call
  (\"max_tokens must be strictly higher than the reasoning budget\" —
  https://openrouter.ai/docs/use-cases/reasoning-tokens), so a small caller cap (the conversation-title path sends
  512) could hit `length` before the mandatory tool call is emitted. Earlier models did not need the floor. Probed
  2026-09-03, qwen3.8-max reasons only ~150 tokens on title-shaped structured calls and fits the 512 cap. Probed
  2026-09-03, claude-fable-5 emits zero reasoning under a forced tool choice. Probed 2026-09-08, gpt-5.4-pro and
  gpt-5.5-pro finish the same calls at the 512 cap with the tool call. They used 242–375 and 22 completion tokens
  across runs.

  gemini-3.8-flash has little headroom at a 512 cap. Probed 2026-10-06, a title call capped at 512 completed with 478
  completion tokens (454 reasoning). With the floor (sent as 2048), the same call used 638 completion tokens (615
  reasoning). The floor also guards against a model update or a longer-thinking mandatory model. Matches vLLM's
  probe-proven floor."
  2048)

(defn- with-reasoning-directive
  "Add OpenRouter's unified `reasoning` directive to a built request `body`.

  `:renderable`-class models get an explicit enable, or an explicit disable for structured
  output and forced tool calls — probed live: forced tool choice yields zero reasoning tokens on
  Anthropic upstreams even when enabled, so the disable mirrors what actually happens
  (https://openrouter.ai/docs/use-cases/reasoning-tokens). Mandatory-reasoning models reject the
  disable with a 400 and get no directive instead. `:renderable-default` models (the gpt-5.5/5.6
  family) never get one either way — they stream summaries under the server default, and an
  explicit enable verifiably suppresses gpt-5.6's reasoning entirely. Other models never get
  one: the server default rules, and the gate answers false. Independently of the class, a
  mandatory-reasoning model's forced tool calls get a `max_tokens` floor (see
  [[forced-tool-call-token-floor]]) — gpt-5.5-pro and gpt-5.4-pro are mandatory but
  `:renderable-default`, so the floor cannot live inside the `:renderable` branch. Reads the
  body's own `:tool_choice` so it sees the [[required-tool-choice->auto]] downgrade, not the
  incoming opts."
  [body {:keys [model reasoning? schema] :or {reasoning? true}}]
  (let [forced? (or (some? schema) (= "required" (:tool_choice body)))
        ;; Safety net: the mandatory tool call must survive the un-disableable thinking spend
        ;; (theory vs practice in [[forced-tool-call-token-floor]]); the cap is raised only
        ;; where a tool call is actually forced.
        body    (cond-> body
                  (and (reasoning-mandatory? model) forced?)
                  (update :max_tokens max forced-tool-call-token-floor))]
    (if-not (= :renderable (reasoning-class model))
      body
      (let [thinking? (and reasoning? (not forced?))]
        (cond
          thinking?                    (cond-> (assoc body :reasoning {:enabled true})
                                         ;; Anthropic rejects an explicit temperature while
                                         ;; thinking (same interlock as claude.clj); sonnet-4.6
                                         ;; and opus-4.6 keep :temperature past
                                         ;; [[model-supports-temperature?]], so drop it here
                                         (anthropic-model? model) (dissoc :temperature))
          (reasoning-mandatory? model) body
          :else                        (assoc body :reasoning {:enabled false}))))))

(defn- estimated-prompt-tokens
  "The estimated prompt tokens of the Chat Completions `body`: its JSON `messages` and `tools` in characters,
  divided by 4 and rounded up. For example, 700,000 characters of JSON give 175,000.

  OpenRouter's own admission check estimates tokens as characters ÷ 4 (probed in
  https://github.com/metabase/metabase/pull/82436), and it rejects a request whose prompt plus `max_tokens` exceeds
  the context length (https://openrouter.ai/docs/api-reference/parameters)."
  [body]
  (quot (+ (count (json/encode (select-keys body [:messages :tools]))) 3)
        4))

(defn- without-unfitting-default-cap
  "Remove the default `:max_tokens` from `body` when it does not fit the context window of `model`.

  For example, on Claude Haiku 4.5, a prompt estimated at 175,000 tokens plus the 32,000 default exceeds the
  200,000 window, so the body gets no cap.

  Only the default cap is removed: a caller's `max-tokens` is always sent. A model with no known window keeps the
  default. The bound is inclusive: an estimate plus cap equal to the window keeps the cap."
  [body max-tokens model]
  (let [window (context-window-tokens model)]
    (cond-> body
      (and (nil? max-tokens)
           window
           (> (+ (estimated-prompt-tokens body) (:max_tokens body 0)) window))
      ;; With no cap, OpenRouter uses its own per-endpoint default (64000 measured on claude-haiku-4.5).
      (dissoc :max_tokens))))

(defn- string-content->text-block
  "`message` with its non-blank string `:content` as one text block. Any other message is returned as it is.

    {:role \"user\" :content \"hi\"} ;; => {:role \"user\" :content [{:type \"text\" :text \"hi\"}]}"
  [{:keys [content] :as message}]
  ;; Blank content stays a string: Anthropic rejects an empty text block.
  (if (and (string? content) (not (str/blank? content)))
    (assoc message :content [{:type "text" :text content}])
    message))

(defn- mark-last-block-before
  "`messages`, a vector, with a `cache_control` marker on the last block that can carry one in the message before
  index `idx`."
  [messages idx]
  (let [head (-> {:messages (subvec messages 0 idx) :cache_control {:type "ephemeral"}}
                 claude/move-cache-control-to-last-block
                 :messages)]
    (into (vec head) (subvec messages idx))))

(defn- with-turn-start-cache-breakpoints
  "`body` with a `cache_control` marker on the last block, before each of its last two user messages, that can carry
  one. A user message that is the first message after the system message gets no marker before it.

    [system user-1 assistant-1 user-2 assistant-2 user-3] ;; => markers on the last blocks of assistant-1, assistant-2"
  [{:keys [messages] :as body}]
  ;; The `<context>` block goes only on the newest user message, and Slack Metabot does not replay it on the next
  ;; turn. So every marker after it is lost to the next turn, and only the history before it is sent again unchanged.
  ;; The marker before the newest user message writes that history to the cache, for the next turn to read.
  ;; The marker before the user message of the previous turn reads the entry that the previous turn wrote there. A
  ;; later marker can also find it, but Anthropic looks back at most 20 blocks from a marker, and each tool call of
  ;; the previous turn adds two blocks (https://platform.claude.com/docs/en/build-with-claude/prompt-caching).
  ;; With the system marker and the last-block marker, a later turn sends 4 markers, Anthropic's limit.
  (let [messages  (vec messages)
        first-idx (or (first (keep-indexed (fn [i m] (when (not= "system" (:role m)) i)) messages))
                      (count messages))
        user-idxs (->> messages
                       (keep-indexed (fn [i m] (when (and (= "user" (:role m)) (> i first-idx)) i)))
                       (take-last 2))]
    (assoc body :messages (reduce mark-last-block-before messages user-idxs))))

(defn- with-history-cache-breakpoint
  "`body` with every message in block form and a `cache_control` marker on the last block of the last message that
  can carry one (see [[claude/move-cache-control-to-last-block]]). A last message with `nil` or blank content gets no
  marker. A later turn also gets a marker before each of its last two user messages (see
  [[with-turn-start-cache-breakpoints]])."
  [body]
  ;; Use an explicit block marker, not a top-level `cache_control`. OpenRouter drops the top-level key on Amazon
  ;; Bedrock. It passed block markers on each route that we probed (live probes, 2026-12-08). The probes covered
  ;; Haiku 4.5 on Anthropic, Amazon Bedrock, Google Vertex and Azure, and Sonnet 4.5 on Amazon Bedrock.
  ;; Every message is in block form, not only the marked one. Otherwise the next request sends the same message as a
  ;; string, and this request is no longer a prefix of the next one (see `metabase.metabot.cache-prefix-test`).
  ;; The marker moves to the new last block on each call, and the blocks cached before are still read: "Blocks that
  ;; were marked with `cache_control` on an earlier turn aren't marked again, but a request within 5 minutes still
  ;; reads them from the cache" (https://platform.claude.com/docs/en/build-with-claude/prompt-caching).
  (-> body
      (update :messages #(mapv string-content->text-block %))
      with-turn-start-cache-breakpoints
      (assoc :cache_control {:type "ephemeral"})
      claude/move-cache-control-to-last-block))

(mu/defn openrouter-request-body
  "Build the Chat Completions request body for an LLM request.

  Delegates to the shared [[chat-completions/request-body]]. Anthropic models get a breakpoint on the system prompt
  when there is one ([[claude/system->cached-content-blocks]]). They also send each message with non-blank string
  content as one text block. A breakpoint on the last block of the last message caches the conversation history as
  it grows (see [[with-history-cache-breakpoint]]). The tools get no marker, because the system breakpoint covers
  them.

  Other models (OpenAI) keep the generic plain string system message: OpenAI prompt caching is automatic server-side
  and takes no request markup.

  `:temperature` is dropped for models that reject it (see [[model-supports-temperature?]]). Gating it in the shared
  builder instead would apply these OpenRouter-specific rules to every Chat Completions adapter, including vLLM,
  whose model names are customer-chosen free text.

  A caller that names no `:max-tokens` gets [[core/chat-max-output-tokens]], but only when it fits the context
  window with the prompt (see [[without-unfitting-default-cap]])."
  [{:keys [model system max-tokens] :as opts
    :or   {model default-model}} :- core/LLMRequestOpts]
  ;; `openai/*` models get the default too: the rate-limit metering that keeps
  ;; [[metabase.metabot.self.openai/openai-request-body]] from sending one is OpenAI's and Azure's, and uncapped,
  ;; OpenRouter substitutes a per-endpoint default (probed 2026-09-17 on deepseek/deepseek-v4-pro: 16384 on one
  ;; endpoint, 32768 on another). The fit check runs last, on the final body: the forced-call floor in
  ;; [[with-reasoning-directive]] needs a `:max_tokens` to raise.
  (-> (cond-> (chat-completions/request-body
               (assoc opts :model model :max-tokens (or max-tokens core/chat-max-output-tokens)))
        ;; No tools marker: Anthropic's prefix order is `tools`, `system`, `messages`, so the system breakpoint
        ;; covers the tools (https://platform.claude.com/docs/en/build-with-claude/prompt-caching).
        (and system (anthropic-model? model))
        (update-in [:messages 0 :content] claude/system->cached-content-blocks)

        (anthropic-model? model)
        with-history-cache-breakpoint

        (not (model-supports-temperature? model))
        (dissoc :temperature)

        (not (supports-required-tool-choice? model))
        required-tool-choice->auto)
      (with-reasoning-directive (assoc opts :model model))
      (without-unfitting-default-cap max-tokens model)))

(mu/defn openrouter-raw
  "Perform a streaming request to the Chat Completions API.

  Works with OpenRouter, or any OpenAI-compatible endpoint that supports
  `/v1/chat/completions` (e.g. vLLM, Ollama, Together, etc.).
  Opts map takes `:credentials` (`{:api-key ... :base-url ...}`) from the connection serving this request, and
  throws when they are missing.
  `:ai-proxy?` is not supported for OpenRouter and throws when true."
  [{:keys [model] :as opts
    :or   {model default-model}} :- core/LLMRequestOpts]
  (let [opts (assoc opts :model model)]
    (adapter/stream! provider opts
                     {:path "/v1/chat/completions"
                      :body (openrouter-request-body opts)})))

(defn openrouter
  "Call OpenRouter Chat Completions API, return AISDK stream."
  [& args]
  (let [raw (apply openrouter-raw args)]
    (eduction (openrouter->aisdk-chunks-xf) (chat-completions/usage-once raw))))
