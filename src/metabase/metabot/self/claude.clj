(ns metabase.metabot.self.claude
  (:require
   [clojure.string :as str]
   [malli.json-schema :as mjs]
   [metabase.llm.settings :as llm]
   [metabase.metabot.self.core :as core]
   [metabase.metabot.self.debug :as debug]
   [metabase.metabot.self.schema :as schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.o11y :refer [with-span]]))

(set! *warn-on-reflection* true)

(defn- claude-usage->aisdk-usage
  "Convert an Anthropic `usage` block into the AISDK `:usage` shape.

  Anthropic reports three disjoint input-token buckets; the total input sent to
  the model is the sum of all three:

      input_tokens                 — fresh (non-cached) input
      cache_creation_input_tokens  — input written to the provider cache
      cache_read_input_tokens      — input served from the provider cache

  We pre-sum these into :promptTokens so downstream analytics and ai_usage_log
  see a provider-neutral total-input count, matching OpenAI's prompt_tokens
  semantic (where cache counts are a subset breakdown of the total).

  ai_usage_log column mapping:

    without Anthropic prompt caching:
      prompt_tokens     := input_tokens
      completion_tokens := output_tokens
      total_tokens      := input_tokens + output_tokens

    with Anthropic prompt caching:
      prompt_tokens     := input_tokens + cache_creation_input_tokens + cache_read_input_tokens
      completion_tokens := output_tokens
      total_tokens      := prompt_tokens + completion_tokens

  The two are equivalent when caching is inactive (both cache buckets are 0),
  so one unified formula is used in code; the split above is purely for reader
  clarity."
  [u]
  {:promptTokens        (+ (:input_tokens u 0)
                           (:cache_creation_input_tokens u 0)
                           (:cache_read_input_tokens u 0))
   :completionTokens    (:output_tokens u 0)
   :cacheCreationTokens (:cache_creation_input_tokens u 0)
   :cacheReadTokens     (:cache_read_input_tokens u 0)})

(def ^:private translated-chunk-type?
  "Claude content-block types we translate into AI SDK chunks. Other block types
  (e.g. `thinking`/`redacted_thinking` from extended or adaptive thinking) are
  ignored, mirroring the OpenAI adapter's handling of reasoning output."
  #{:text :tool_use})

(defn claude->aisdk-chunks-xf
  "Translates Claude /v1/messages streaming events into AI SDK v5 protocol chunks.

   https://ai-sdk.dev/docs/ai-sdk-ui/stream-protocol

   Claude Streaming Format:
   - Each event: {:type \"message_start\" :message {...}}
                 {:type \"content_block_start\" :index 0 :content_block {:type \"text\"}}
                 {:type \"content_block_delta\" :index 0 :delta {:type \"text_delta\" :text \"...\"}}
                 {:type \"content_block_stop\" :index 0}
                 {:type \"message_delta\" :delta {:stop_reason \"end_turn\"}}
                 {:type \"message_stop\"}

   AI SDK v5 Format (SSE protocol):
   - Message parts: {:type :start, :messageId ...}
   - Part types: start, text-start, text-delta, text-end, finish-step, finish
   - Ends with: 'data: [DONE]\\n'"
  []
  (fn [rf]
    (let [current-type (volatile! nil)
          current-id   (volatile! nil)
          message-id   (volatile! nil)
          model-name   (volatile! nil)
          payload      (volatile! {})
          ;; Track the latest usage we've seen (from any event) and whether we
          ;; already emitted it. Claude reports usage at message_start and
          ;; message_delta with cumulative values — we only emit at message_delta
          ;; normally, but if the stream is interrupted we flush the last known
          ;; usage in the completion arity so we don't lose data entirely.
          last-usage   (volatile! nil)
          close!       (fn [result]
                         ;; only emit an end marker for block types we translate; thinking and
                         ;; other untranslated blocks are ignored.
                         (u/prog1 (if-let [end-type (case @current-type
                                                      :text     :text-end
                                                      :tool_use :tool-input-available
                                                      nil)]
                                    (rf result (merge {:type end-type} @payload))
                                    result)
                           (vreset! current-type nil)
                           (vreset! current-id nil)
                           (vreset! payload {})))]
      (fn
        ([result]
         (cond-> result
           ;; close up latest type if incomplete
           @current-type (close!)
           ;; flush last-known usage if stream ended before message_delta.
           @last-usage   (rf {:type  :usage
                              :usage (claude-usage->aisdk-usage @last-usage)
                              :id    @message-id
                              :model @model-name})
           true          (rf)))
        ([result {t :type :keys [message content_block delta error] :as chunk}]
         (let [block-type (when content_block
                            (keyword (:type content_block)))
               chunk-id   (or (:id content_block) @current-id (core/mkid))]
           (cond-> result
             ;; start of message
             (= t "message_start")       (-> (rf {:type :start :messageId (:id message)})
                                             (u/prog1
                                               (vreset! message-id (:id message))
                                               (vreset! model-name (:model message))
                                               (vreset! last-usage (:usage message))))
             ;; start of new content block
             (= t "content_block_start") (-> (u/prog1
                                               (vreset! current-type block-type)
                                               (vreset! current-id chunk-id)
                                               (vreset! payload
                                                        (case block-type
                                                          :text     {:id chunk-id}
                                                          :tool_use {:toolCallId chunk-id
                                                                     :toolName   (:name content_block)}
                                                          nil)))
                                             (cond->
                                              (translated-chunk-type? block-type)
                                               (rf (merge (case block-type
                                                            :text     {:type :text-start}
                                                            :tool_use {:type :tool-input-start})
                                                          @payload))))

             ;; content block delta — ignore deltas for blocks we don't translate
             ;; (e.g. thinking_delta / signature_delta from extended thinking)
             (and (= t "content_block_delta")
                  (contains? #{"text_delta" "input_json_delta"} (:type delta)))
             (rf (case (:type delta)
                   "text_delta"       {:type  :text-delta
                                       :id    (:id @payload)
                                       :delta (:text delta)}
                   "input_json_delta" {:type           :tool-input-delta
                                       :toolCallId     (:toolCallId @payload)
                                       :inputTextDelta (:partial_json delta)}))

             ;; end of content block
             (= t "content_block_stop") (close!)
             ;; Claude reports usage at both message_start and message_delta,
             ;; but message_delta values are cumulative and include the earlier
             ;; counts.
             ;; https://platform.claude.com/docs/en/build-with-claude/streaming#event-types
             ;; https://platform.claude.com/docs/en/api/cli/messages#message_delta_usage
             (= t "message_delta")      (u/prog1
                                          (vreset! last-usage (:usage chunk)))
             ;; end of message
             (= t "message_stop")       identity
             ;; catch errors if any
             (= t "error")              (rf {:type      :error
                                             :errorText (:message error)}))))))))

;;; AISDK parts → Claude messages

(defn- ->content-blocks
  "Coerce content into a sequence of Claude content blocks."
  [content]
  (cond
    (and (string? content) (str/blank? content)) []
    (string? content) [{:type "text" :text content}]
    :else content))

(defn- merge-consecutive
  "Merge consecutive assistant messages into a single message with combined content.
  Claude API doesn't allow consecutive messages with the same role."
  [messages]
  (into [] (comp (partition-by :role)
                 (mapcat (fn [group]
                           [{:role    (:role (first group))
                             :content (into [] (mapcat (comp ->content-blocks :content)) group)}])))
        messages))

(defn parts->claude-messages
  "Convert a sequence of AISDK parts into Claude API messages.

  Input: flat sequence of AISDK parts and user messages:
    {:role :user, :content \"...\"}
    {:type :text, :text \"...\"}
    {:type :tool-input, :id ..., :function ..., :arguments ...}
    {:type :tool-output, :id ..., :result ...}

  Output: Claude messages with tool_use/tool_result content blocks, consecutive
  assistant messages merged."
  [parts]
  (->> parts
       (mapv (fn [part]
               (case (:type part)
                 :text        {:role    "assistant"
                               :content (:text part)}
                 :tool-input  {:role    "assistant"
                               :content [{:type  "tool_use"
                                          :id    (:id part)
                                          :name  (:function part)
                                          :input (or (:arguments part) {})}]}
                 :tool-output {:role    "user"
                               :content [{:type        "tool_result"
                                          :tool_use_id (:id part)
                                          :content     (or (get-in part [:result :output])
                                                           (when-let [err (:error part)]
                                                             (str "Error: " (:message err)))
                                                           (pr-str (:result part)))}]}
                 ;; User messages pass through
                 {:role    (name (or (:role part) "user"))
                  :content (:content part)})))
       merge-consecutive
       vec))

;;; Tool definition format

(defn- tool->claude
  "Convert a tool definition map to Claude API format.
  Accepts a ToolEntry map with :tool-name, :doc, :schema, :fn."
  [{:keys [tool-name doc schema]}]
  (let [[_:=> [_:cat params] _out] schema
        params                     (schema/filter-schema-by-features params)
        doc                        (if (str/starts-with? (or doc "") "Inputs: ")
                                     ;; strip that stuff we're appending in mu/defn
                                     (second (str/split doc #"\n\n  " 2))
                                     doc)]
    {:name         (or tool-name "unknown")
     :description  doc
     :input_schema (mjs/transform params {:additionalProperties false})}))

(defn- add-tools-cache-breakpoint
  "Attach an ephemeral cache_control marker to the last tool in `tools`.
  Anthropic caches everything in the request up to and including the block with
  `cache_control`, so a single breakpoint on the final tool covers the whole
  tool list."
  [tools]
  (if (seq tools)
    (update tools (dec (count tools)) assoc :cache_control {:type "ephemeral"})
    tools))

(def ^:private system-cache-breakpoint-sentinel
  "Literal marker placed in selmer templates to indicate where the static cacheable
  prefix ends and the dynamic per-request suffix begins. Anthropic-only; ignored
  by other provider adapters."
  "<<<METABOT_CACHE_BREAKPOINT>>>")

(defn system->cached-content-blocks
  "Wrap a rendered system prompt for Anthropic, applying ephemeral cache_control.

  If `system` contains the cache breakpoint sentinel, split it into two content
  blocks: a cached static prefix and an uncached dynamic suffix. The model sees
  the concatenation; the split is purely a wire-protocol device for caching.

  If the sentinel is absent, fall back to a single cached content block covering
  the whole prompt."
  [system]
  (let [idx (.indexOf ^String system ^String system-cache-breakpoint-sentinel)]
    (if (neg? idx)
      [{:type          "text"
        :text          system
        :cache_control {:type "ephemeral"}}]
      (let [prefix (str/trimr (subs system 0 idx))
            suffix (str/triml (subs system (+ idx (count system-cache-breakpoint-sentinel))))]
        [{:type          "text"
          :text          prefix
          :cache_control {:type "ephemeral"}}
         {:type "text"
          :text suffix}]))))

(defn- anthropic-error-msg
  "Canonical, status-specific Anthropic error message."
  [res]
  (let [status (long (:status res 0))]
    (case status
      401 (tru "Anthropic API key expired or invalid")
      403 (tru "Anthropic API key has insufficient permissions")
      404 (tru "Anthropic API endpoint is unavailable or the model was not found")
      413 (tru "Anthropic API rejected our request because it was too large")
      429 (tru "Anthropic API has rate limited us")
      500 (tru "Anthropic API is not working but not saying why")
      529 (tru "Anthropic API is overloaded and is asking us to wait")
      (tru "Anthropic API error (HTTP {0})" status))))

(def ^:private supported-models
  "Anthropic chat models offered in the Metabot model picker, as a map of model id -> display name.
  `list-models` returns the intersection of this map with the account's `/v1/models` catalog."
  {"claude-fable-5"             "Claude Fable 5"
   "claude-opus-4-8"            "Claude Opus 4.8"
   "claude-opus-4-7"            "Claude Opus 4.7"
   "claude-opus-4-6"            "Claude Opus 4.6"
   "claude-opus-4-5-20251101"   "Claude Opus 4.5"
   "claude-opus-4-1-20250805"   "Claude Opus 4.1"
   "claude-sonnet-5-6"          "Claude Sonnet 5.6"
   "claude-sonnet-5-5"          "Claude Sonnet 5.5"
   "claude-sonnet-5"            "Claude Sonnet 5"
   "claude-sonnet-4-6"          "Claude Sonnet 4.6"
   "claude-sonnet-4-5-20250929" "Claude Sonnet 4.5"
   "claude-haiku-5-5"           "Claude Haiku 5.5"
   "claude-haiku-4-5-20251001"  "Claude Haiku 4.5"})

(defn- supported-model?
  "Whether a `/v1/models` catalog entry is one of the [[supported-models]]."
  [{:keys [id]}]
  (contains? supported-models id))

(defn- list-all-models
  "Fetch the full Anthropic model catalog (`GET /v1/models`).
  No-arg uses the configured API key. Opts map supports `:credentials` (`{:api-key ...}`) and `:ai-proxy?`."
  [{:keys [credentials ai-proxy?]}]
  (try
    (let [auth (core/resolve-auth "anthropic" "Anthropic"
                                  (when-let [k (or (not-empty (:api-key credentials))
                                                   (not-empty (llm/llm-anthropic-api-key)))]
                                    {:url     (llm/llm-anthropic-api-base-url)
                                     :headers {"x-api-key" k}})
                                  ai-proxy?)
          res  (core/request auth {:method  :get
                                   :url     "/v1/models"
                                   :headers {"anthropic-version" "2023-06-01"}})]
      (:data (json/decode+kw (:body res))))
    (catch Exception e
      (core/rethrow-api-error! "anthropic" anthropic-error-msg e))))

(defn list-models
  "List the Anthropic chat models supported by this adapter (see [[supported-models]]).
  No-arg uses the configured API key. Opts map supports `:credentials` (`{:api-key ...}`) and `:ai-proxy?`."
  ([] (list-models {}))
  ([opts]
   {:models (->> (list-all-models opts)
                 (filter supported-model?)
                 (sort-by :id)
                 (mapv (fn [{:keys [id display_name]}]
                         {:id id :display_name (or display_name (supported-models id))})))}))

(defn- claude-model-version
  "`[family major minor]` for a Claude opus/sonnet/haiku model id, or nil.
  Strips an optional vendor prefix (e.g. Bedrock's `anthropic.`) before checking."
  [model]
  (when-let [[_ family major minor] (re-find #"^claude-(opus|sonnet|haiku)-(\d+)(?:-(\d{1,2})(?!\d))?"
                                             (str/replace-first (str model) #"^anthropic\." ""))]
    [family (parse-long major) (or (some-> minor parse-long) 0)]))

(defn- model-supports-temperature?
  "Whether `model` accepts an explicit `temperature` parameter.

  Sampling parameters (`temperature`, `top_p`, `top_k`) were removed starting with Claude Opus 4.7, Sonnet 5 and
  Haiku 5."
  [model]
  (not (or (str/starts-with? (str/replace-first (str model) #"^anthropic\." "") "claude-fable")
           (when-let [[family major minor] (claude-model-version model)]
             (case family
               "opus"             (or (> major 4)
                                      (and (= major 4) (>= minor 7)))
               ("sonnet" "haiku") (>= major 5))))))

(defn- model-supports-forced-tool-choice?
  "Whether `model` accepts a forced `tool_choice` (`any`, or a named tool). Opus and Sonnet reject one from 5.5."
  [model]
  (let [[family major minor] (claude-model-version model)]
    (not (and (contains? #{"opus" "sonnet"} family)
              (not (neg? (compare [major minor] [5 5])))))))

(def ^:private unforced-structured-output-token-floor
  "Smallest `max_tokens` for structured output on a model that can't be forced to call the tool.
  It thinks first, which bills against the same cap."
  2048)

(mu/defn claude-request-body
  "Build the Anthropic Messages API request body for an LLM request."
  [{:keys [model system input tools schema tool_choice temperature max-tokens]
    :or   {model "claude-haiku-4-5"}} :- core/LLMRequestOpts]
  (let [messages  (parts->claude-messages input)
        all-tools (when (seq tools) (mapv tool->claude tools))
        all-tools (if (and all-tools (not schema))
                    (add-tools-cache-breakpoint all-tools)
                    all-tools)]
    (cond-> {:model         model
             :max_tokens    (or max-tokens 4096)
             :stream        true
             :cache_control {:type "ephemeral"}
             :messages      messages}
      system            (assoc :system (system->cached-content-blocks system))
      all-tools         (assoc :tools all-tools)
      schema            (assoc :tool_choice (if (model-supports-forced-tool-choice? model)
                                              {:type "tool"
                                               :name "structured_output"}
                                              {:type "auto"})
                               :tools [{:name         "structured_output"
                                        :description  "Output structured data"
                                        :input_schema schema}])

      (and all-tools tool_choice)
      (assoc :tool_choice (case (name tool_choice)
                            "auto"     {:type "auto"}
                            "required" (if (model-supports-forced-tool-choice? model)
                                         {:type "any"}
                                         {:type "auto"})))

      (and schema max-tokens (not (model-supports-forced-tool-choice? model)))
      (update :max_tokens max unforced-structured-output-token-floor)

      (and temperature (model-supports-temperature? model))
      (assoc :temperature temperature))))

(mu/defn claude-raw
  "Perform a streaming request to Claude API."
  [{:keys [model input tools ai-proxy?] :as opts
    :or   {model "claude-haiku-4-5"}} :- core/LLMRequestOpts]
  (let [req (claude-request-body opts)]
    (with-span :info {:name       :metabot.claude/request
                      :model      model
                      :msg-count  (count input)
                      :tool-count (count tools)}
      (try
        (let [api-key  (not-empty (llm/llm-anthropic-api-key))
              auth     (core/resolve-auth "anthropic" "Anthropic"
                                          (when api-key
                                            {:url     (llm/llm-anthropic-api-base-url)
                                             :headers {"x-api-key" api-key}})
                                          ai-proxy?)
              response (core/request auth
                                     {:method  :post
                                      :url     "/v1/messages"
                                      :as      :stream
                                      :headers {"anthropic-version" "2023-06-01"
                                                "content-type"      "application/json"}
                                      :body    (json/encode req)})]
          (-> (core/sse-reducible (:body response))
              (debug/capture-stream {:provider "anthropic"
                                     :model    model
                                     :url      "/v1/messages"
                                     :request  req})))
        (catch Exception e
          (core/rethrow-api-error! "anthropic" anthropic-error-msg e))))))

(defn claude
  "Call Claude API, return AISDK stream"
  [& args]
  (let [raw (apply claude-raw args)]
    (eduction (claude->aisdk-chunks-xf) raw)))

(comment
  ;; Now just use standard `into` - no core.async needed!
  (def q (into [] (claude-raw {:input [{:role "user" :content "How are you feeling today?"}]})))

  (into [] (comp (claude->aisdk-chunks-xf) core/aisdk-xf) q))
