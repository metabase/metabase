(ns metabase.metabot.self.core
  (:require
   [clj-http.client :as http]
   [clj-http.conn-mgr :as conn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [malli.core :as mc]
   [metabase.ai-tracing.core :as ait]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.llm.settings :as llm]
   [metabase.metabot.call-records :as call-records]
   [metabase.metabot.schema.v2 :as schema.v2]
   [metabase.metabot.self.json-repair :as json-repair]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.shared :as tools.shared]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.http :as u.http]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.match :as match]
   [metabase.util.o11y :refer [with-span]]
   [metabase.util.performance :as perf])
  (:import
   (java.io BufferedReader Closeable FilterInputStream InputStream IOException)
   (java.util.concurrent CompletableFuture Executor Executors ThreadPoolExecutor)))

(set! *warn-on-reflection* true)

;;; Canonical LLM request schema
;;
;; Every provider adapter (`claude-raw`, `openai-raw`, `openrouter-raw`) must
;; accept this same opts map.  Provider-specific translation (e.g. tool_choice
;; "required" → {:type "any"} for Claude, system-message placement, tool wire
;; format) happens inside each adapter, but the **input contract is identical**.

(def ^:private MalliSchema
  "A malli schema, in schema-form or as a compiled instance."
  [:and :any [:fn {:error/message "a malli schema"} mc/schema]])

(def ^:private AnthropicProviderMetadata
  "Anthropic-specific data carried on a reasoning part: a redacted-thinking block's opaque
  payload, or a signed-thinking block's signature."
  [:map {:closed true}
   [:redactedData {:optional true} [:maybe :string]]
   [:signature    {:optional true} [:maybe :string]]])

(def ^:private OpenAIProviderMetadata
  "OpenAI-specific data carried on a reasoning part, needed to replay it across tool-call
  round-trips despite `store:false`."
  [:map {:closed true}
   [:encryptedContent {:optional true} [:maybe :string]]
   [:itemId           {:optional true} [:maybe :string]]])

(def ^:private MistralProviderMetadata
  "Mistral-specific data carried on a reasoning part: a think chunk's captured signature."
  [:map {:closed true}
   [:signature {:optional true} [:maybe :string]]])

(def ^:private GoogleProviderMetadata
  "Google-specific data carried on a tool-input part: the thought signature Gemini 3.x requires
  when a functionCall is replayed in the current turn."
  [:map {:closed true}
   [:thoughtSignature {:optional true} [:maybe :string]]])

(def ^:private ProviderMetadata
  "Vendor-specific data carried verbatim on a reasoning/tool-input part, namespaced by provider."
  [:map {:closed true}
   [:anthropic {:optional true} [:maybe AnthropicProviderMetadata]]
   [:openai    {:optional true} [:maybe OpenAIProviderMetadata]]
   [:google    {:optional true} [:maybe GoogleProviderMetadata]]
   [:mistral   {:optional true} [:maybe MistralProviderMetadata]]])

(def ToolEntry
  "One tool as the agent loop and the adapters see it, built by `metabase.metabot.tools/->entries`.
  `:fn` performs the whole call through `metabase.metabot.tools.runtime/invoke` and never throws."
  [:map {:closed true}
   [:tool-name :string]
   [:doc {:optional true} [:maybe :string]]
   [:schema MalliSchema]
   [:declaration {:optional true} [:maybe [:fn delay?]]]
   [:fn [:fn fn?]]
   [:prompt {:optional true} [:maybe :string]]
   [:title-fn {:optional true} [:maybe [:fn fn?]]]
   [:system-instructions {:optional true} [:maybe :string]]
   [:capabilities {:optional true} [:maybe [:set :keyword]]]
   [:scope {:optional true} [:maybe :string]]
   [:runs-alone? {:optional true} [:maybe :boolean]]])

(def ^:private DataPart
  "One entry of a tool's `:data-parts`: `metabase.metabot.agent.streaming`'s `{:type :data, ...}`
  constructors."
  [:map {:closed true}
   [:type      [:= :data]]
   [:data-type :string]
   [:data      {:optional true} [:maybe ::schema.v2/tool-io]]])

(def ^:private ToolResult
  "What a tool's `:fn` returns: a `metabase.metabot.tools.runtime` outcome.

  A success is the handler's result. A failure carries the text the model reads in `:output` plus the
  machine-readable `:error`, so success is the absence of `:error` and nothing has to inspect
  `:structured-output` to tell them apart."
  [:map {:closed true}
   [:output            :string]
   [:structured-output {:optional true} [:maybe ::schema.v2/tool-io]]
   [:data-parts        {:optional true} [:sequential DataPart]]
   [:non-terminal?     {:optional true} :boolean]
   [:error             {:optional true} [:map {:closed true}
                                         [:class        ::tools.error/error-class]
                                         [:code         :keyword]
                                         [:user-message {:optional true} :string]]]])

(mr/def ::decoded-json
  "A value decoded from JSON with `json/decode`, with string object keys at every depth.

  `{\"stages\" [{\"limit\" 1}]}` passes and `{:stages [{:limit 1}]}` does not. [[stringify-nested-keys]] gives this
  shape below the argument names."
  [:or
   :string
   :keyword
   number?
   :boolean
   :nil
   [:sequential [:ref ::decoded-json]]
   [:map-of :string [:ref ::decoded-json]]])

(def ^:private ToolCallArguments
  "A tool call's arguments as the LLM wrote them against the tool's own schema, keyed by its argument names as keywords.

  `{:query {\"stages\" []}}` passes. `{\"query\" {\"stages\" []}}` and `{:query {:stages []}}` do not: the argument
  names are keywords, and the values are `::decoded-json`, with string keys."
  [:map-of :keyword ::decoded-json])

(def ^:private AISDKPart
  "One element of the `:input` sequence passed to a provider adapter: an AISDK part keyed by
  `:type` (`:text`, `:reasoning`, `:tool-input`, `:tool-output`), or a plain role message keyed
  by `:role` instead."
  [:map {:closed true}
   [:type              {:optional true} [:maybe :keyword]]
   [:role              {:optional true} [:maybe (ms/enum-keywords-and-strings :user :system :assistant :tool)]]
   [:id                {:optional true} [:maybe :string]]
   [:text              {:optional true} [:maybe :string]]
   [:content           {:optional true} [:maybe :string]]
   [:function          {:optional true} [:maybe :string]]
   [:title             {:optional true} [:maybe :string]]
   [:arguments         {:optional true} [:maybe ToolCallArguments]]
   [:result            {:optional true} [:maybe ToolResult]]
   [:duration-ms       {:optional true} [:maybe number?]]
   [:error             {:optional true} [:maybe [:map {:closed true}
                                                 [:message {:optional true} [:maybe :string]]
                                                 [:type    {:optional true} [:maybe :string]]]]]
   [:provider-metadata {:optional true} [:maybe ProviderMetadata]]])

(def ^:private ApiKeyCredentials
  "The `{:api-key ... :base-url ...}` connection shape shared by most providers. `:model-reasoning`,
  `:forced-tool-calls` and `:probed-model` are not admin-entered: a connect-time probe records them on the
  connection (vLLM and OpenAI-compatible). An OpenAI-compatible connection names its model in `:model-id`."
  [:map {:closed true}
   [:api-key           {:optional true} [:maybe :string]]
   [:base-url          {:optional true} [:maybe :string]]
   [:model-id          {:optional true} [:maybe :string]]
   [:model-reasoning   {:optional true} [:maybe [:or :boolean :string]]]
   [:forced-tool-calls {:optional true} [:maybe [:or :boolean :string]]]
   [:probed-model      {:optional true} [:maybe :string]]
   [:mini-model        {:optional true} [:maybe :string]]])

(def ^:private AzureCredentials
  "An Azure connection's config: the API-key pair plus the model family and deployment name its model is composed from."
  [:map {:closed true}
   [:api-key         {:optional true} [:maybe :string]]
   [:base-url        {:optional true} [:maybe :string]]
   [:model-family    {:optional true} [:maybe :string]]
   [:deployment-name {:optional true} [:maybe :string]]
   [:mini-model      {:optional true} [:maybe :string]]])

(def ^:private BedrockCredentials
  [:map {:closed true}
   [:access-key-id     {:optional true} [:maybe :string]]
   [:secret-access-key {:optional true} [:maybe :string]]
   [:session-token     {:optional true} [:maybe :string]]
   [:region            {:optional true} [:maybe :string]]
   [:model-id          {:optional true} [:maybe :string]]
   [:mini-model        {:optional true} [:maybe :string]]])

(def ^:private GoogleCredentials
  [:map {:closed true}
   [:service-account-key {:optional true} [:maybe :string]]
   [:oauth-access-token  {:optional true} [:maybe :string]]
   [:project-id          {:optional true} [:maybe :string]]
   [:location            {:optional true} [:maybe :string]]
   [:auth-method         {:optional true} [:maybe :string]]
   [:base-url            {:optional true} [:maybe :string]]
   [:endpoint-id         {:optional true} [:maybe :string]]
   ;; recorded by the connect-time probe, not entered by the admin
   [:probed-model        {:optional true} [:maybe :string]]
   [:mini-model          {:optional true} [:maybe :string]]])

(def LLMCredentials
  "A connection's credentials, in whichever provider shape it carries. Public so the adapter layer can say
  `:credentials` once rather than restating an open map at each schema that carries one."
  [:or ApiKeyCredentials AzureCredentials BedrockCredentials GoogleCredentials])

(def ^:private ReasoningConfig
  "A dialect-shaped reasoning/thinking directive, sent verbatim to the provider."
  [:map {:closed true}
   [:type    :string]
   [:display {:optional true} [:maybe :string]]])

(mr/def ::json-schema-node
  "A JSON Schema node, sent verbatim to an LLM provider as the structured-output schema, or one of its children.

  Recursive, so a schema can hold arrays of objects and objects nested in objects. Closed to the keywords
  [[metabase.metabot.ai]] gets from `malli.json-schema/transform` for the usual Malli schemas (maps, sequences,
  enums, strings with a pattern or format, unions, intersections and constants), so a keyword an adapter would pass on
  without understanding fails here. `:properties` keys are the field names the schema itself declares: string keys
  off the wire, keyword keys when built in Clojure."
  [:map {:closed true}
   [:type                 {:optional true} [:maybe [:or :string [:sequential :string]]]]
   [:description          {:optional true} [:maybe :string]]
   [:title                {:optional true} [:maybe :string]]
   [:properties           {:optional true} [:map-of [:or :string :keyword] [:ref ::json-schema-node]]]
   [:required             {:optional true} [:sequential :string]]
   [:additionalProperties {:optional true} [:or :boolean [:ref ::json-schema-node]]]
   [:items                {:optional true} [:ref ::json-schema-node]]
   [:enum                 {:optional true} [:sequential [:or :string number? :boolean :nil]]]
   [:minimum              {:optional true} number?]
   [:maximum              {:optional true} number?]
   [:minItems             {:optional true} :int]
   [:maxItems             {:optional true} :int]
   [:minLength            {:optional true} :int]
   [:maxLength            {:optional true} :int]
   [:exclusiveMinimum     {:optional true} number?]
   [:exclusiveMaximum     {:optional true} number?]
   [:pattern              {:optional true} :string]
   [:format               {:optional true} :string]
   [:const                {:optional true} [:or :string number? :boolean :nil]]
   [:anyOf                {:optional true} [:sequential [:ref ::json-schema-node]]]
   [:allOf                {:optional true} [:sequential [:ref ::json-schema-node]]]])

(def LLMRequestOpts
  "Canonical schema for the opts map passed to every LLM provider adapter.

  Optional:
    :model            - Model name string (e.g. \"claude-haiku-4-5\", \"gpt-5.4\")
    :system           - System prompt string
    :input            - Sequence of AISDK parts and user messages
    :tools            - Sequence of tool definition maps
    :tool_choice      - \"auto\", \"required\" or \"none\"
    :temperature      - Sampling temperature
    :max-tokens       - Maximum tokens in the response
    :schema           - JSON Schema map for structured output; each provider forces a
                        tool call (Claude, OpenRouter) or uses json_schema mode (OpenAI)
    :credentials      - Credentials of the provider connection serving this request, in that provider
                        type's `:config` shape (e.g. `{:api-key ...}`), with the type's field defaults
                        filled in. An adapter serves a request from these alone and throws without them.
    :ai-proxy?        - When true, skip provider auth and use the Metabase AI proxy
    :reasoning?       - When false, don't request thinking/reasoning and strip
                        :reasoning parts from the replayed input (defaults true)
    :reasoning-config - Explicit reasoning directive for an adapter re-hosting a non-native
                        model on another provider's dialect, where the model-derived config
                        does not apply. Dialect-shaped, not portable: on the Anthropic dialect
                        it is the `thinking` block, sent verbatim. When set it wins over both
                        the derived config and the suppression rules, and :reasoning parts
                        survive into the replayed input.
    :fast?            - When true, request the provider's fast mode where the model
                        supports it (Anthropic Opus fast mode); adapters without one
                        ignore it
    :prompt-cache-key - prompt-cache affinity hint (the conversation id); adapters whose
                        provider caches opt-in per key forward it (Mistral), others ignore it
    :deadline-nanos   - `System/nanoTime` by which the call must finish; the request's
                        timeouts are clamped to the time left (see [[clamp-to-deadline]])"
  [:map {:closed true}
   [:model            {:optional true} :string]
   [:system           {:optional true} [:maybe :string]]
   [:input            {:optional true} [:sequential AISDKPart]]
   [:tools            {:optional true} [:maybe [:sequential ToolEntry]]]
   [:tool_choice      {:optional true} [:maybe [:enum "auto" "required" "none"]]]
   [:temperature      {:optional true} [:maybe number?]]
   [:max-tokens       {:optional true} [:maybe :int]]
   [:schema           {:optional true} [:maybe ::json-schema-node]]
   [:credentials      {:optional true} [:maybe LLMCredentials]]
   [:ai-proxy?        {:optional true} [:maybe :boolean]]
   [:reasoning?       {:optional true} [:maybe :boolean]]
   [:reasoning-config {:optional true} [:maybe ReasoningConfig]]
   [:fast?            {:optional true} [:maybe :boolean]]
   [:prompt-cache-key {:optional true} [:maybe :string]]
   [:deadline-nanos   {:optional true} [:maybe :int]]])

(def chat-max-output-tokens
  "The output-token cap for Metabot chat, sent when the caller passes no `:max-tokens` — only the agent loop does.

  Sized for Metabot's chat rather than for any model: production chat output has a p99.9 of about 7,300 tokens, so
  32000 truncates only a runaway generation, and it is at or below every catalog model's documented maximum, the
  lowest being Claude Opus 4.1's 32,000
  (https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-anthropic-claude-opus-4-1.html).

  A constant rather than a setting: the output distribution is the same on every instance, telemetry records no
  finish reason so a lowered value would truncate tool calls invisibly, and some surfaces deliberately send no cap
  (see the OpenAI builder, and Google Model Garden endpoints, which reach the vLLM builder with no context window)
  or send it only when it fits the context window (see the vLLM and OpenRouter builders), so one global knob would
  mislead.

  Some providers document that the cap takes room from the prompt. Mistral documents a 400 when the prompt plus
  `max_tokens` exceeds the window (https://docs.mistral.ai/api/endpoint/chat). But a probe on mistral-medium-3-5
  with a 240,000-token prompt and this cap got no 400: it got a 504 after about 5 minutes (probed 2026-10-09,
  https://github.com/metabase/metabase/pull/83989). Moonshot documents the error for `max_completion_tokens`
  (https://platform.kimi.ai/docs/api/chat), which Metabot sends (https://github.com/metabase/metabase/pull/83984).
  The agent loop resends the full history and does not compact it, so a long enough conversation reaches the
  window."
  32000)

(defn mkid
  "Generate a random id"
  []
  (str "mb-" (random-uuid)))

(defn reducible?
  "Checks if argument implements IReduceInit (reducible source)."
  [x]
  (instance? clojure.lang.IReduceInit x))

(defn sse-reducible
  "Turn an SSE InputStream into a reducible source of parsed JSON events.

  Returns an IReduceInit that:
  - Parses SSE 'data: {...}' lines as JSON
  - Stops on 'data: [DONE]' or EOF
  - Supports early termination via `reduced`
  - Closes the input stream on completion or early termination

  Also implements Closeable for explicit cleanup if needed."
  [^InputStream input]
  (reify
    clojure.lang.IReduceInit
    (reduce [_ rf init]
      ;; Java's gzip stream always reports that more data is available, so the reader would block until its buffer
      ;; is full. With 0, it returns each event as it arrives.
      (with-open [r (io/reader (proxy [FilterInputStream] [input] (available [] 0)))]
        (loop [acc init]
          (if (reduced? acc)
            @acc
            (if-let [line (.readLine ^BufferedReader r)]
              ;; spec: https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation
              (cond
                (= line "data: [DONE]")
                acc

                (str/starts-with? line "data: ")
                ;; NOTE: we can do that since not one of providers spit json in multiple lines
                (recur (rf acc (json/decode+kw (subs line 6))))

                (= line "")
                (recur acc)

                (str/starts-with? line ":")
                (recur acc)

                (str/starts-with? line "event:")
                (recur acc)

                :else
                (do
                  (log/warn "SSE unexpected line" {:line-len (count line)})
                  (recur acc)))
              acc)))))

    Closeable
    (close [_]
      (.close input))))

(defn- close-released-body!
  "Close a streamed `body` whose client is already closed. Ignore the error that this close is known to throw,
  and log it at debug level."
  [^InputStream body]
  ;; The body close releases the connection to a manager that is shut down. Apache HttpClient then throws
  ;; `IllegalStateException: Connection not obtained from this manager`, or an `IOException` from the closed
  ;; socket. See https://github.com/dakrone/clj-http/issues/627
  (try
    (.close body)
    (catch IllegalStateException e
      (log/debug e "Ignored the error from the body close after the client close"))
    (catch IOException e
      (log/debug e "Ignored the error from the body close after the client close"))))

(defn- own-client?
  "True when clj-http made the client of a request for that request only.

  A bound or passed connection manager, or a passed client, can serve other requests."
  [request-options]
  (and (nil? conn/*connection-manager*)
       (nil? (:connection-manager request-options))
       (nil? (:http-client request-options))))

(defn abort-on-close
  "Return the body of a streamed clj-http `response`, changed so that a close drops the connection.

  A close of the returned body closes the request's own `:http-client` first, so the provider sees a disconnect.
  Then it closes the body, and it does not read the rest of the body. Over TLS 1.3 the client close can wait for
  the next byte from the provider, up to the socket timeout.

  Returns `:body` unchanged when it is not an `InputStream`, when the response has no `Closeable` `:http-client`,
  or when `request-options` (the clj-http options of the request) share a client or a connection manager with
  other requests. Call it on the thread that made the request, so it sees the same bound connection manager.
  This is the workaround from https://github.com/dakrone/clj-http/issues/627."
  [{:keys [body http-client]} request-options]
  (if (and (instance? InputStream body)
           (instance? Closeable http-client)
           (own-client? request-options))
    ;; Without this wrapper, a close of a chunked body reads the rest of the body. It returns only when the provider
    ;; finishes, and the provider continues to generate until then.
    (proxy [FilterInputStream] [body]
      (close []
        (try
          (.close ^Closeable http-client)
          (finally
            (close-released-body! body)))))
    body))

;;; AISDK5

(def finish-reasons
  "The AI SDK v5 `FinishReason` values a provider stop reason may be translated to."
  #{"stop" "length" "content-filter" "tool-calls" "error" "other"})

(defn stop-reason->finish-reason
  "Translate a raw provider stop reason to an AI SDK v5 `FinishReason` through that provider's `stop-reasons` table.
  Unmapped reasons → \"other\"; nil → nil."
  [stop-reasons raw]
  (when raw
    (get stop-reasons raw "other")))

(defn- decode-tool-input
  "Decode `raw`, the JSON that a model wrote as a tool's arguments. When the JSON of a notebook `query` lacks one closing
  bracket, and it is certain where that goes, it is decoded with the bracket added (see
  [[json-repair/add-missing-bracket]]). Throws for any other malformed JSON. `tool-call-id` is for the log."
  [raw tool-call-id]
  (try
    (json/decode raw)
    (catch Exception e
      ;; For Qwen, which often leaves out one closing bracket in a deeply nested argument. Asking it again costs a model
      ;; call, and it can make the same mistake again.
      (if-let [repaired (json-repair/add-missing-bracket raw)]
        (u/prog1 (json/decode repaired)
          (log/info "Added a missing closing bracket to tool arguments"
                    {:tool-call-id tool-call-id
                     :raw-len      (count raw)}))
        (throw e)))))

(defn- parse-tool-arguments
  "Parse concatenated tool input deltas as a JSON object with keyword argument names.

  `{\"query\":{\"stages\":[]}}` becomes `{:query {\"stages\" []}}`: only the top-level names are keywordized. Blank
  input (a call to a tool with no arguments) parses to nil. Anything else comes back as a sentinel map that
  [[unparsed-arguments]] describes and [[reject-unparsed-arguments!]] turns into an error for the model:
  `{::raw-arguments raw}` for malformed JSON that [[decode-tool-input]] does not repair, and
  `{::non-object-arguments decoded}` for valid JSON that isn't an object, e.g. `[\"orders\"]`. The keys are
  namespaced so they don't clash with a tool's argument names."
  [chunks]
  (let [raw          (->> (map :inputTextDelta chunks)
                          (str/join ""))
        tool-call-id (:toolCallId (first chunks))]
    (try
      ;; Keywordize only the top-level argument names. Nested objects are data the model wrote and stay string-keyed
      ;; JSON. The executor and title-fn keywordize the full arguments themselves.
      (let [arguments (decode-tool-input raw tool-call-id)]
        (cond
          (map? arguments) (update-keys arguments keyword)
          (nil? arguments) nil
          :else            {::non-object-arguments arguments}))
      (catch Exception e
        (log/debug "Failed to parse tool arguments as JSON, passing raw string"
                   {:tool-call-id tool-call-id
                    :error        (.getMessage e)
                    :raw-len      (count raw)})
        ;; Return a sentinel map so the model gets a repair message from [[reject-unparsed-arguments!]]
        ;; rather than a cryptic JSON parse stacktrace.
        {::raw-arguments raw}))))

(defn unparsed-arguments
  "Diagnostic data for tool `arguments` that are a [[parse-tool-arguments]] sentinel, or nil for parsed arguments.

  `{::raw-arguments \"{oops\"}` gives `{:raw-arguments \"{oops\"}`, `{::non-object-arguments [\"orders\"]}` gives
  `{:non-object-arguments [\"orders\"]}`, and `{:table \"orders\"}` or nil gives nil."
  [arguments]
  (when (map? arguments)
    (cond
      (contains? arguments ::raw-arguments)        {:raw-arguments (::raw-arguments arguments)}
      (contains? arguments ::non-object-arguments) {:non-object-arguments (::non-object-arguments arguments)})))

(defn stringify-nested-keys
  "Return `arguments` with every map key below the top level as a string.

  `{:query {:stages [{:limit 1}]}}` becomes `{:query {\"stages\" [{\"limit\" 1}]}}`. The top-level keys do not change,
  so the argument names and the [[parse-tool-arguments]] sentinel keys stay keywords. A namespaced keyword key
  becomes `\"ns/name\"`, the key `json/encode` writes for it."
  [arguments]
  (letfn [(below [x]
            (cond
              (map? x)        (u/for-map [[k v] x]
                                [(cond-> k (keyword? k) u/qualified-name) (below v)])
              (sequential? x) (mapv below x)
              :else           x))]
    (cond-> arguments
      (map? arguments) (update-vals below))))

(defn- try-decode-json-string
  "If `v` is a string that looks like a JSON object or array, decode it.
  Returns the decoded value on success, or the original value on failure."
  [v]
  (if (tools.runtime/json-text? v)
    (try
      (json/decode+kw v)
      (catch Exception _ v))
    v))

(defn- coerce-stringified-json
  "Walk tool arguments and decode any string values that are actually stringified
  JSON objects/arrays. LLMs sometimes double-encode nested arguments."
  [args]
  (if (map? args)
    (reduce-kv (fn [m k v]
                 (assoc m k (cond
                              (string? v) (try-decode-json-string v)
                              (map? v)    (coerce-stringified-json v)
                              :else       v)))
               {}
               args)
    args))

(defn error-chunk
  "The AI SDK `:error` chunk for `error-text`, with the provider's `error` object when it sent one.

  The object keeps fields that the text loses, such as OpenRouter's `metadata.error_type` or an error code, so that
  Metabot can classify the failure. Its `:message` is `error-text`."
  [error error-text]
  (cond-> {:type :error :errorText error-text}
    (map? error) (assoc :error (assoc error :message error-text))))

(defn- aisdk-chunks->part [[chunk :as chunks]]
  (case (:type chunk)
    :start                 {:type :start
                            :id   (:messageId chunk)}
    :usage                 chunk
    ;; Provider adapters emit AI SDK v5 error chunks (`{:type :error :errorText "..."}`). The rest of the
    ;; pipeline — `format-error-line` and `metabot.persistence`'s turn finalize — keys off an internal
    ;; `{:error {:message ...}}` part instead, so translate here. Internally-generated error parts (usage
    ;; limits, agent-loop exceptions) and the error chunks that keep the provider's own error object (Claude's, and
    ;; [[error-chunk]]'s), already carry an `:error` map; pass those through unchanged.
    :error                 (if (:error chunk)
                             chunk
                             {:type :error :error {:message (:errorText chunk)}})
    :text-start            {:type :text
                            :id   (:id chunk)
                            :text (->> (map :delta chunks)
                                       (str/join ""))}
    :reasoning-start       (let [pm (some :providerMetadata chunks)]
                             (cond-> {:type :reasoning
                                      :id   (:id chunk)
                                      :text (->> (map :delta chunks)
                                                 (str/join ""))}
                               pm (assoc :provider-metadata pm)))
    :tool-input-start      (let [pm (:providerMetadata chunk)]
                             (cond-> {:type      :tool-input
                                      :id        (:toolCallId chunk)
                                      :function  (:toolName chunk)
                                      :arguments (parse-tool-arguments chunks)}
                               pm (assoc :provider-metadata pm)))
    ;; A failed call carries its `:error` inside `:result`, not on the part.
    :tool-output-available {:type        :tool-output
                            :id          (:toolCallId chunk)
                            :function    (:toolName chunk)
                            :result      (:result chunk)
                            :duration-ms (::duration-ms chunk)}
    ;; A group opening with a continuation chunk (:tool-input-delta, :text-delta, ...) has lost its start chunk,
    ;; and with it the data the part needs (a tool call's name), so it cannot be assembled.
    (let [id (or (:id chunk) (:toolCallId chunk))]
      (throw (ex-info (format "Model stream sent a %s chunk for %s without its start chunk" (:type chunk) (pr-str id))
                      {:chunk-type (:type chunk)
                       :id         id})))))

(defn aisdk-xf
  "Collect a stream of AI SDK v5 chunks into a list of parts (joins by id).

  Producers must emit the chunks of each id contiguously, the start chunk first. A group that does not open
  with its start chunk throws."
  ([] (aisdk-xf nil))
  ([{:keys [stream-text?]}]
   (fn [rf]
     ;; NOTE: logic relies on chunks pieces not being interleaved, but even `tool-executor-xf` doesn't break that rule
     ;; if we ever change it to stream tools rather than collect them in one piece, we'd need to improve logic here too
     (let [current-id (volatile! nil)
           acc        (volatile! [])
           ;; is it not nice how consistent the AI SDK format is?
           getid      #(or (:id %) (:messageId %) (:toolCallId %))
           flush!     (fn [result]
                        (u/prog1 (cond-> result
                                   (seq @acc) (rf (aisdk-chunks->part @acc)))
                          (vreset! current-id nil)
                          (vreset! acc [])))]
       (fn
         ([result]
          (cond-> result
            (seq @acc) (rf (aisdk-chunks->part @acc))
            true       rf))
         ([result chunk]
          (let [chunk-id (getid chunk)]
            (cond
              ;; Self-contained chunk types: flush previous group, emit immediately.
              ;; :tool-output-available shares toolCallId with preceding :tool-input-*
              ;; chunks, so the id-based grouping below would incorrectly merge them.
              (#{:tool-output-available :start :usage :error} (:type chunk))
              (-> (flush! result)
                  (rf (aisdk-chunks->part [chunk])))

              (and stream-text? (#{:text-start :text-end} (:type chunk)))
              (flush! result)

              (and stream-text? (#{:text-delta :text-start :text-end} (:type chunk)))
              (-> (flush! result)
                  ;; TODO: check if I can just pass through text-delta?
                  (rf {:type :text :id (:id chunk) :text (:delta chunk)}))

              (and stream-text? (#{:reasoning-start :reasoning-end} (:type chunk)))
              (cond-> (flush! result)
                (:providerMetadata chunk)
                (rf {:type :reasoning :id (:id chunk) :text "" :provider-metadata (:providerMetadata chunk)}))

              (and stream-text? (= :reasoning-delta (:type chunk)))
              (-> (flush! result)
                  (rf {:type :reasoning :id (:id chunk) :text (:delta chunk)}))

              (not= chunk-id @current-id)
              (u/prog1 (flush! result)
                (vreset! current-id chunk-id)
                (vreset! acc [chunk]))

              :else
              (u/prog1 result
                (vswap! acc conj chunk))))))))))

(defn lite-aisdk-xf
  "Like `aisdk-xf` but text is streamed through as chunks"
  []
  (aisdk-xf {:stream-text? true}))

(defn merge-reasoning-parts
  "Joins consecutive same-id :reasoning parts into one, carrying the block's provider metadata.

  A reasoning block streams as many small parts plus a possible empty-text metadata carrier;
  every replay channel needs the block back as ONE part — replaying one fragment apiece costs
  wrapper tokens (~3 prompt tokens each, measured on Mistral 2026-09-01) and would split a
  signed Anthropic thinking block from its signature. Non-reasoning parts pass through
  untouched, in order."
  [parts]
  (into []
        (comp (partition-by (fn [p] (if (= :reasoning (:type p)) [:reasoning (:id p)] :other)))
              (mapcat (fn [group]
                        (if (= :reasoning (:type (first group)))
                          (let [metadata (some :provider-metadata group)]
                            [(cond-> {:type :reasoning
                                      :id   (:id (first group))
                                      :text (apply str (map :text group))}
                               metadata (assoc :provider-metadata metadata))])
                          group))))
        parts))

(def failed-tool-result-text
  "The text of a failed tool call whose result text is missing, empty or only whitespace."
  "Tool execution failed")

(defn tool-result-text
  "The text that a provider adapter sends to the model for the `:result` of a `:tool-output` part.

  History replays the same text (see [[metabase.metabot.persistence/history]]), so the next turn's request starts
  with the bytes that this turn sent. [[metabase.metabot.persistence/tool-part->llm-messages]] names the cases that
  replay other text.

  The text is the `str` of the `:output` of a map result, and the `str` of any other result. So a successful map
  without `:output` gets `\"\"`. The other keys of a map, such as `:structured-output` and `:data-parts`, do not go
  to the model. `ToolResult` requires a map with a string `:output`, but `mu/defn` checks its schemas only in dev and
  test.

  A failed call whose text is blank (empty or only whitespace) gets [[failed-tool-result-text]]. The model must read
  that the call failed, and whitespace does not tell it that. Also, the Anthropic API rejects a failed result with
  empty content: it answers HTTP 400 \"content cannot be empty if `is_error` is true\". It accepts whitespace-only
  content. No Anthropic doc page states this rule; we observed it on the live API on 2026-11-24."
  [result]
  (let [text (str (if (map? result) (:output result) result))]
    (if (and (str/blank? text) (:error result))
      failed-tool-result-text
      text)))

(defn stamp-tool-titles-xf
  "Stamp a client-facing `:title` onto `:tool-input` parts via each tool's
  optional `:title-fn`. Stringified JSON is coerced first, so the title describes the arguments the
  tool will run with. A throwing title-fn leaves the part untitled."
  [tools]
  (map (fn [part]
         (let [{:keys [title-fn]} (when (= :tool-input (:type part))
                                    (get tools (:function part)))]
           (if title-fn
             (let [title (try
                           (title-fn (perf/keywordize-keys (coerce-stringified-json (:arguments part))))
                           (catch Throwable e
                             (log/debug e "tool title-fn failed" {:tool (:function part)})
                             nil))]
               (cond-> part
                 (string? title) (assoc :title title)))
             part)))))

;;; AI SDK SSE Output
;;
;; Converts internal parts to the AI SDK v5+ SSE protocol: typed `UIMessageChunk`
;; events (see `:metabase.metabot.schema.v2/ui-message-chunk`), one per
;; `data: {json}` line, terminated by `data: [DONE]`.

(def done-sse-line
  "AI SDK stream terminator line."
  "data: [DONE]\n")

(def ^:private keepalive-sse-line
  "SSE comment line, sent for each empty reasoning part. Clients ignore it, but a proxy sees traffic."
  ": keepalive\n")

(defn format-sse-event
  "Format a payload map as an SSE event line: data: {JSON}\\n. The streaming
  writer appends another newline, forming the blank-line event boundary."
  [payload]
  (str "data: "
       (json/encode (schema.v2/check-ui-message-chunk "SSE event" payload))
       "\n"))

(def context-full-error-code
  "The error code of a turn the provider rejected because the conversation does not fit the context window.

  One name for the value the `error` column stores, the `finish` event streams as `messageMetadata.errorCode`,
  and the client reads back as `error.type`."
  "ai_provider_context_full")

(defn format-error-line
  "An `:error` part's AI SDK `error` SSE event line."
  [{:keys [error]}]
  (format-sse-event {:type "error" :errorText (or (:message error) (str error))}))

(defn format-error-frames
  "SSE frames that close a stream which failed mid-flight: the `error` event, a
  `finish` (finishReason \"error\"), and the `[DONE]` terminator — so the client
  consumes a well-formed end instead of a truncated close.

  `elapsed-ms`, when given, is how long the server worked on the turn; the `finish` carries it as
  `messageMetadata.elapsedMs`, as the `finish` of [[parts->aisdk-sse-xf]] does."
  ([error-part]
   (format-error-frames error-part nil))
  ([error-part elapsed-ms]
   (str (format-error-line error-part) "\n"
        (format-sse-event (cond-> {:type "finish" :finishReason "error"}
                            elapsed-ms (assoc :messageMetadata {:elapsedMs elapsed-ms})))
        "\n"
        done-sse-line "\n")))

(defn- ->message-metadata
  "Translate accumulated per-model usage into the `finish` event's message
  metadata.

  Input: `usage-by-model` is `{\"provider/model\" {:promptTokens N :completionTokens N}}`
  cumulative over the turn; `last-call` is `{:promptTokens N :completionTokens N}` for the
  turn's final LLM call alone.

  Output: `{:usage {:inputTokens N :outputTokens N :totalTokens N
                    :cacheCreationTokens N :cacheReadTokens N :cachedInputTokens N}
            :usageByModel {\"provider/model\" {…}}
            :contextWindowTokens N
            :contextTokens N}`

  `:contextTokens` is the final call's prompt + completion — how much of the window the
  conversation now occupies, measured against the same model `:contextWindowTokens`
  describes. Both context keys are omitted when unknown.

  Returns nil if no usage was observed. The cache counts are a subset of
  :inputTokens (`:cachedInputTokens` mirrors cache-read), 0 without provider caching."
  [usage-by-model last-call context-window-tokens]
  (when (seq usage-by-model)
    (let [by-model (update-vals
                    usage-by-model
                    (fn [{:keys [promptTokens completionTokens
                                 cacheCreationTokens cacheReadTokens]
                          :or   {promptTokens 0 completionTokens 0
                                 cacheCreationTokens 0 cacheReadTokens 0}}]
                      {:inputTokens         promptTokens
                       :outputTokens        completionTokens
                       :totalTokens         (+ promptTokens completionTokens)
                       :cacheCreationTokens cacheCreationTokens
                       :cacheReadTokens     cacheReadTokens
                       :cachedInputTokens   cacheReadTokens}))
          totals   (reduce (partial merge-with +)
                           {:inputTokens 0 :outputTokens 0 :totalTokens 0
                            :cacheCreationTokens 0 :cacheReadTokens 0
                            :cachedInputTokens 0}
                           (vals by-model))
          {:keys [promptTokens completionTokens]} last-call]
      (cond-> {:usage        totals
               :usageByModel by-model}
        context-window-tokens (assoc :contextWindowTokens context-window-tokens)
        promptTokens          (assoc :contextTokens (+ promptTokens (or completionTokens 0)))))))

(defn- last-part-value
  "The last non-nil `k` among the `part-type` parts of `parts`."
  [parts part-type k]
  (last (keep #(when (= part-type (:type %)) (k %)) parts)))

(defn incomplete-finish-reason
  "Why a turn stopped early — `\"length\"`, `\"content-filter\"` or `\"tool-calls\"` — or nil when it ran
  to a normal stop.

  A provider `length` or `content-filter` outranks a loop that stopped at `:max-iterations`, which is
  what surfaces as `\"tool-calls\"`. A provider `tool-calls` is not incomplete on its own: a turn ending
  on a terminal tool call is a normal completion."
  [finish-reason loop-finish-reason]
  (cond
    (= finish-reason "length")             "length"
    (= finish-reason "content-filter")     "content-filter"
    (= loop-finish-reason :max-iterations) "tool-calls"))

(defn parts->incomplete-finish-reason
  "[[incomplete-finish-reason]] for a finished turn's `parts`.

  Takes the provider reason from the last `:usage` part carrying one and the loop reason from the last
  `:finish` part carrying one, so a turn read back from storage reports what the live SSE stream did."
  [parts]
  (incomplete-finish-reason (last-part-value parts :usage :finish-reason)
                            (last-part-value parts :finish :finish-reason)))

(defn parts->raw-finish-reason
  "The provider's own stop reason for a finished turn, before translation to a [[finish-reasons]]
  value, or nil. Taken from the last `:usage` part carrying one."
  [parts]
  (last-part-value parts :usage :raw-finish-reason))

(defn- completion-finish-reason
  "The wire `finishReason` for a completed turn: an [[incomplete-finish-reason]], `\"error\"` or `\"stop\"`.
  A `length` truncation outranks an in-turn error; every other error outranks an incomplete reason."
  [finish-reason error? loop-finish-reason]
  (cond
    (= finish-reason "length") "length"
    error?                     "error"
    :else                      (or (incomplete-finish-reason finish-reason loop-finish-reason) "stop")))

(defn- tool-output->wire-output
  "The `tool-output-available` event's `:output` value: the LLM-facing output
  string. The full result map (`:structured-output`, `:data-parts`, …) stays off the
  wire — anything the client renders arrives as its own `:data` part."
  [result]
  (cond
    (string? result) result
    (map? result)    (or (:output result) "")
    (nil? result)    ""
    :else            (str result)))

(defn parts->aisdk-sse-xf
  "Transducer that converts internal parts to AI SDK SSE events: strings ready
  to be written to the output stream, one `data: {json}\\n` per event, ending
  with `data: [DONE]\\n`. An empty reasoning part gives an SSE comment line instead.

  The agent loop emits `:start` per LLM call (iteration), but the protocol
  expects a single `start` for the whole message, so subsequent `:start` parts
  become step boundaries (`finish-step` + `start-step`).

  Consecutive `:text` parts sharing an `:id` coalesce into one text block —
  one `text-start`, many `text-delta`s, one `text-end`. Any intervening
  non-text part (or end of stream) closes the open block first.

  Options:
    :message-id            - When set, force this id into the `start` event so the client
                             sees the same id we persist as `metabot_message.external_id`.
    :message-metadata      - When set, emitted as the `start` event's `messageMetadata`.
    :context-window-tokens - When set, echoed as `finish.messageMetadata.contextWindowTokens`.
    :elapsed-ms            - When set, a function of no arguments that returns how long the server worked on
                             the turn, in milliseconds. Called once, at completion; its value is emitted as
                             `finish.messageMetadata.elapsedMs`.

  Input types and their SSE events:
    :start (1st)      -> start + start-step
    :start (Nth)      -> finish-step + start-step
    :text             -> [text-end]? [text-start]? text-delta
    :reasoning        -> [reasoning-end]? [reasoning-start]? reasoning-delta (empty text -> keepalive comment)
    :tool-input-start -> tool-input-start
    :tool-input       -> tool-input-available
    :tool-output      -> tool-output-available | tool-output-error
    :data             -> data-<data-type>
    :error            -> [start + start-step]? error (`:provider-failure` sets finish.messageMetadata.providerFailure)
    :usage            -> (accumulated; emitted as finish.message_metadata)
    :finish           -> (recorded — the completion arity emits the finish)
    completion        -> [text-end]? finish-step + finish + [DONE]"
  ([] (parts->aisdk-sse-xf nil))
  ([{:keys [message-id message-metadata context-window-tokens elapsed-ms]}]
   (fn [rf]
     (let [error?            (volatile! false)
           finish-error-code (volatile! nil)
           provider-failure  (volatile! nil)
           finish-reason     (volatile! nil)
           loop-finish-reason (volatile! nil)
           started?          (volatile! false)
           usage-by-model    (volatile! {})
           ;; usage of the latest LLM call alone — the delta between consecutive
           ;; cumulative snapshots for that call's model
           last-call         (volatile! nil)
           ;; non-nil while a text block is open; holds the block id so we can
           ;; emit a matching text-end when the block closes
           current-text-id   (volatile! nil)
           ;; providers' native reasoning ids are long; emit short sequential wire
           ;; ids, keeping the provider id only to detect block boundaries
           current-reasoning-id (volatile! nil)
           reasoning-n          (volatile! 0)
           reasoning-wire-id    (volatile! nil)
           start-event       (fn [id]
                               (format-sse-event
                                (cond-> {:type "start" :messageId id}
                                  message-metadata (assoc :messageMetadata message-metadata))))
           close-text-block  (fn [result]
                               (if-let [id @current-text-id]
                                 (do (vreset! current-text-id nil)
                                     (rf result (format-sse-event {:type "text-end" :id id})))
                                 result))
           close-reasoning-block (fn [result]
                                   (if @current-reasoning-id
                                     (let [wid @reasoning-wire-id]
                                       (vreset! current-reasoning-id nil)
                                       (rf result (format-sse-event {:type "reasoning-end" :id wid})))
                                     result))
           ensure-started    (fn [result]
                               (if @started?
                                 result
                                 (do (vreset! started? true)
                                     (-> result
                                         (rf (start-event (or message-id (mkid))))
                                         (rf (format-sse-event {:type "start-step"}))))))]
       (fn
         ([] (rf))
         ([result]
          (let [metadata (merge (->message-metadata @usage-by-model @last-call context-window-tokens)
                                (when @finish-error-code {:errorCode @finish-error-code})
                                (when @provider-failure {:providerFailure @provider-failure})
                                (when-let [ms (when elapsed-ms (elapsed-ms))] {:elapsedMs ms}))
                finish   (cond-> {:type         "finish"
                                  :finishReason (completion-finish-reason @finish-reason @error? @loop-finish-reason)}
                           (seq metadata) (assoc :messageMetadata metadata))]
            (-> result
                close-text-block
                close-reasoning-block
                (cond-> @started? (rf (format-sse-event {:type "finish-step"})))
                (rf (format-sse-event finish))
                (rf done-sse-line)
                (rf))))
         ([result part]
          ;; Any part of a different kind implicitly closes the open text or
          ;; reasoning block before its own events are emitted; the :text and
          ;; :reasoning branches handle their own closing (only on id change).
          (let [result (cond-> result
                         (not= :text (:type part))      close-text-block
                         (not= :reasoning (:type part)) close-reasoning-block)]
            (case (:type part)
              :start
              (if @started?
                (-> result
                    (rf (format-sse-event {:type "finish-step"}))
                    (rf (format-sse-event {:type "start-step"})))
                (do
                  (vreset! started? true)
                  (-> result
                      (rf (start-event (or message-id (:id part) (mkid))))
                      (rf (format-sse-event {:type "start-step"})))))

              :text
              (let [id (or (:id part) (mkid))]
                (if (= id @current-text-id)
                  (rf result (format-sse-event {:type "text-delta" :id id :delta (:text part)}))
                  (let [result (close-text-block result)]
                    (vreset! current-text-id id)
                    (-> result
                        (rf (format-sse-event {:type "text-start" :id id}))
                        (rf (format-sse-event {:type "text-delta" :id id :delta (:text part)}))))))

              ;; Empty parts (thinking whose text is withheld, signature/metadata carriers, redacted blocks) open no
              ;; reasoning block. They send a keepalive, because Claude Opus and Sonnet 5.6 stream only these until
              ;; their thinking ends. Whitespace-only deltas (paragraph separators) flow.
              :reasoning
              (if (empty? (:text part))
                (rf result keepalive-sse-line)
                (let [id (or (:id part) (mkid))]
                  (if (= id @current-reasoning-id)
                    (rf result (format-sse-event {:type "reasoning-delta" :id @reasoning-wire-id :delta (:text part)}))
                    (let [result (close-reasoning-block result)]
                      (vreset! current-reasoning-id id)
                      (vreset! reasoning-wire-id (str (vswap! reasoning-n inc)))
                      (-> result
                          (rf (format-sse-event {:type "reasoning-start" :id @reasoning-wire-id}))
                          (rf (format-sse-event {:type "reasoning-delta" :id @reasoning-wire-id :delta (:text part)})))))))

              :tool-input-start
              (rf result (format-sse-event {:type       "tool-input-start"
                                            :toolCallId (:id part)
                                            :toolName   (:function part)}))

              :tool-input
              (rf result (format-sse-event (cond-> {:type       "tool-input-available"
                                                    :toolCallId (:id part)
                                                    :toolName   (:function part)
                                                    :input      (:arguments part)}
                                             (:title part) (assoc :title (:title part)))))

              :tool-output
              (rf result
                  (format-sse-event
                   (if-let [error (get-in part [:result :error])]
                     {:type       "tool-output-error"
                      :toolCallId (:id part)
                      ;; Not `:output`, which is written for the model; see `step-failure-text`.
                      :errorText  (tools.error/step-failure-text error)}
                     {:type       "tool-output-available"
                      :toolCallId (:id part)
                      :output     (tool-output->wire-output (:result part))})))

              :data
              (rf result (format-sse-event {:type (str "data-" (or (:data-type part) "data"))
                                            :id   (or (:id part) (mkid))
                                            :data (:data part)}))

              :error
              (do
                (vreset! error? true)
                (when-let [code (some-> (:error-code (:error part)) name)]
                  (vreset! finish-error-code code))
                (when-let [kind (:provider-failure part)]
                  (vreset! provider-failure (u/kebab->snake (name kind))))
                (rf (ensure-started result) (format-error-line part)))

              :finish
              (do
                (when-let [fr (:finish-reason part)]
                  (vreset! loop-finish-reason fr))
                result)

              :usage
              ;; cumulative per-model snapshot; last-wins, emitted on finish
              (let [model (or (:model part) "unknown")
                    usage (:usage part)
                    prev  (get @usage-by-model model)]
                (vreset! last-call
                         {:promptTokens     (- (:promptTokens usage 0) (:promptTokens prev 0))
                          :completionTokens (- (:completionTokens usage 0) (:completionTokens prev 0))})
                (vswap! usage-by-model assoc model usage)
                (when-let [fr (:finish-reason part)]
                  (vreset! finish-reason fr))
                result)

              ;; Unknown types: emit as data parts
              (rf result (format-sse-event {:type (str "data-" (name (:type part)))
                                            :id   (or (:id part) (mkid))
                                            :data part}))))))))))

;;; Tool executor

(defonce ^:private ^ThreadPoolExecutor tool-executor
  ;; One pool per instance, shared by every user and conversation. A call waits here when 20 calls already run.
  (Executors/newFixedThreadPool
   20
   (.. (Thread/ofVirtual) (name "tool-executor-") factory)))

(defmethod analytics.core/pull-collector ::tool-executor [_]
  ;; Reading the pool's counters is cheap, so every scrape refreshes them.
  {:min-interval-s 0
   :f (fn []
        (analytics/set-gauge! :metabase-metabot/tool-executor-pool-size (.getMaximumPoolSize tool-executor))
        (analytics/set-gauge! :metabase-metabot/tool-executor-active (.getActiveCount tool-executor))
        (analytics/set-gauge! :metabase-metabot/tool-executor-queued (.size (.getQueue tool-executor))))})

(def ^:private ^Executor observed-tool-executor
  "Runs each task on [[tool-executor]] and observes the time the task waits there for a free thread."
  (reify Executor
    (execute [_ task]
      (let [submitted (u/start-timer)]
        (.execute tool-executor
                  ^Runnable (fn []
                              ;; The task completes the call's future, so it runs even if the observation throws
                              (try
                                (analytics/observe! :metabase-metabot/tool-executor-wait-ms
                                                    (u/since-ms submitted))
                                (finally
                                  (.run task)))))))))

(defn- submit-virtual
  "Submit a thunk to run on a virtual thread, bounded by pool size, once every future in `after` has completed.
  Waiting takes no thread from the pool. Returns a CompletableFuture of the thunk's value."
  [after thunk]
  (if (seq after)
    ;; `handleAsync` hands the thunk to the executor only when `after` completes, so the wait timer starts when the
    ;; thunk reaches the pool and the wait on `after` is in no metric.
    (.handleAsync (CompletableFuture/allOf (into-array CompletableFuture after))
                  (fn [_ _] (thunk))
                  observed-tool-executor)
    (CompletableFuture/supplyAsync thunk observed-tool-executor)))

(defn- collect-tool-result
  "Normalize tool result into a vector of output chunks.

  Tools can return:
  - Plain value (map): wrapped as single :tool-output-available
  - IReduceInit (reducible): reduced into chunks, filtering :start/:finish"
  [tool-call-id tool-name result]
  (let [ids {:toolCallId tool-call-id :toolName tool-name}]
    (if (reducible? result)
      (into []
            (comp (remove #(#{:start :finish} (:type %)))
                  (map #(merge % ids)))
            result)
      [(assoc ids :type :tool-output-available :result result)])))

(defn- json-type-name
  [v]
  (cond
    (nil? v)        "null"
    (string? v)     "a string"
    (boolean? v)    "a boolean"
    (number? v)     "a number"
    (map? v)        "an object"
    (sequential? v) "an array"
    :else           "an unsupported value"))

(defn- non-object-arguments-message
  "The error for tool `arguments` that are not a JSON object, e.g. `[\"orders\"]`."
  [arguments]
  (str "Invalid tool arguments: expected an object of named arguments; received " (json-type-name arguments) "."))

(defn- unparsed-arguments-outcome
  "The validation outcome for `arguments` that came off the stream as a [[parse-tool-arguments]]
  sentinel rather than a JSON object, or nil when they parsed.

  Diagnosed here and not in `metabase.metabot.tools.runtime`, which otherwise owns every argument
  check: the sentinel is an artifact of reading the stream, which is this namespace's job and
  something the runtime never sees. The runtime's question is whether a parsed object matches the
  tool's schema.

  Returns an outcome rather than throwing so the class stays `:validation` — the model can repair
  this by resending the call — instead of landing in `run-tool`'s catch as an `:internal` fault."
  [arguments]
  (when-let [unparsed (unparsed-arguments arguments)]
    (if (contains? unparsed :raw-arguments)
      {:output "Invalid tool arguments: the arguments were not valid JSON. Send the call again as a JSON object."
       :error  {:class :validation :code :invalid-json}}
      {:output (non-object-arguments-message (:non-object-arguments unparsed))
       :error  {:class :validation :code :invalid-arguments}})))

(defn- run-tool
  "Execute a tool and return output chunks.

  Everything about the call itself belongs to `metabase.metabot.tools.runtime/invoke`, which an
  entry's `:fn` reaches: argument coercion, argument validation against the tool's schema, the scope
  check, the call, the result check, and turning any failure into text for the right audience. It
  does not throw, so a `tool_use` always gets a `tool_result`.

  A call to a tool outside `tools` gets an error listing the ones it can call. Its name is model
  output, so logs and span data record it as \"unknown\".

  Chunks have a ::duration-ms key added for internal use which is not part of the aisdk spec, and a ::trace-id key,
  the id of the trace the tool ran in, when tracing is on."
  [tool-call-id tool-name tools chunks]
  (let [tool      (get tools tool-name)
        safe-name (if tool tool-name "unknown")]
    (ait/with-tool-call {:ai/tool-name    tool-name
                         :ai/tool-call-id tool-call-id}
      (with-span :info {:name         :metabot.agent/run-tool
                        :tool-name    safe-name
                        :tool-call-id tool-call-id}
        (let [start-ms (u/start-timer)
              ;; Read inside the span: the tool's thread has no trace once the span ends.
              trace-id (tracing/current-trace-id)
              assoc-ms (fn [duration-ms]
                         (fn [chunk]
                           (cond-> chunk
                             (= (:type chunk) :tool-output-available) (assoc ::duration-ms duration-ms)
                             (and trace-id
                                  (= (:type chunk) :tool-output-available)) (assoc ::trace-id trace-id))))
              outcome  (let [{input :arguments} (into {} (aisdk-xf) chunks)
                             raw                (::raw-arguments input)
                             ;; Checked before coercion, which would decode a double-encoded
                             ;; `{::non-object-arguments "{…}"}` into an object and garble the message.
                             unparsed           (unparsed-arguments-outcome input)
                             arguments          (if unparsed
                                                  input
                                                  (perf/keywordize-keys (or (coerce-stringified-json input) {})))]
                         ;; Valid JSON can set `::raw-arguments` too, to a value that isn't a string.
                         (when (string? raw)
                           (log/warn "Failed to parse tool arguments as JSON"
                                     {:tool-name    safe-name
                                      :tool-call-id tool-call-id
                                      :raw-len      (count raw)}))
                         (cond
                           (not tool)
                           (do (log/debugf "Tool call %s: unknown tool" tool-call-id)
                               (with-meta (tools.runtime/unknown-tool-outcome tool-name (keys tools))
                                          {::tools.runtime/retry-args arguments}))

                           unparsed unparsed

                           :else
                           (do
                             (log/debug "Executing tool" {:tool-name safe-name})
                             (when (ait/capture-active?)
                               (ait/record! {:ai/tool-args arguments}))
                             (try
                               (binding [tools.shared/*tool-call-id* tool-call-id]
                                 ((:fn tool) arguments))
                               (catch Throwable e
                                 ;; `invoke` does not throw. If something gets past it, pairing the
                                 ;; call with a result still matters more than the diagnosis, so
                                 ;; log it and report it the way `invoke` reports a failure.
                                 (log/error e "Tool invocation escaped the runtime"
                                            {:tool-name safe-name})
                                 (tools.runtime/render (tools.error/classify e) (keys tools)))))))
              results  (collect-tool-result tool-call-id tool-name outcome)]
          (when (ait/capture-active?)
            (ait/record! {:ai/tool-output results}))
          (mapv (assoc-ms (u/since-ms start-ms))
                results))))))

(defn- run-recorded-tool
  "[[run-tool]], with the end of the call recorded on the MetabotToolCall with `record-id`: when the tool started,
  its last result, and the trace it ran in. `run-tool` does not throw; if it does, the record ends with `error` and
  the exception goes on."
  [record-id tool-call-id tool-name tools chunks]
  (let [started-at (call-records/now)]
    (try
      (u/prog1 (run-tool tool-call-id tool-name tools chunks)
        (let [output (last (filter #(= :tool-output-available (:type %)) <>))]
          (call-records/record-tool-call-end!
           record-id
           {:started-at started-at
            :result     (:result output)
            :trace-id   (::trace-id output)})))
      (catch Throwable e
        (call-records/record-tool-call-end!
         record-id
         {:started-at started-at :status "error" :error-class (.getSimpleName (class e))})
        (throw e)))))

(defn tool-executor-xf
  "Transducer that executes tool calls in parallel on virtual threads.

  Behavior:
  - Passes chunks through unchanged as they arrive
  - Tracks tool calls from :tool-input-start through :tool-input-available
  - Spawns virtual thread for each tool when input is complete
  - A call to a tool whose entry sets `:runs-alone?` starts once the calls before it have finished, and the calls
    after it start once it has finished
  - Once an :error chunk comes through, starts no more tools, the calls already waiting to start included, and drops
    the tool-input chunks after it
  - At completion, waits for all tools and appends their results in call order
  - Records each call whose input is complete as one MetabotToolCall (see [[call-records]]): at its submit here, and
    its end on the tool's thread. `record-opts` names what the records belong to: `:llm-call-id`, the record of the
    LLM call attempt that made the calls, and `:message-id`, the assistant MetabotMessage of the turn.

  Tools can return: plain values, IReduceInit (reducible), or channels (legacy)."
  [tools & [record-opts]]
  (fn [rf]
    (let [active   (volatile! {}) ;; tool-call-id -> {:chunks [...]} or {:task derefable}
          errored? (volatile! false)
          started  (volatile! []) ;; the tasks of the calls so far, in the order their input completed
          alone    (volatile! nil)] ;; the last of those tasks that runs alone
      (fn
        ([result]
         (let [{chunks false} (group-by #(contains? (val %) :task) @active)]
           (when (seq chunks)
             (log/warn "Multiple tool calls were not collected fully before stream finish"
                       {:tool-calls (map first chunks)}))
           ;; The agent loop stores the queries in results in arrival order, so edits must arrive in call order
           (if-let [tasks (seq @started)]
             (rf (reduce rf result (mapcat deref tasks)))
             (rf result))))

        ([result {:keys [type toolCallId toolName] :as chunk}]
         (if (and @errored? (#{:tool-input-start :tool-input-delta :tool-input-available} type))
           result
           (do
             (case type
               :tool-input-start
               (vswap! active assoc toolCallId {:chunks [chunk]})

               :tool-input-delta
               (when (contains? @active toolCallId)
                 (vswap! active update-in [toolCallId :chunks] conj chunk))

               :tool-input-available
               (when-let [{:keys [chunks]} (get @active toolCallId)]
                 (let [runs-alone? (:runs-alone? (get tools toolName))
                       after       (if runs-alone? @started (some-> @alone list))
                       record-id   (call-records/record-tool-call-submit!
                                    (assoc record-opts
                                           :tool-call-id toolCallId
                                           :tool-name    toolName
                                           :input        (delay (:arguments (into {} (aisdk-xf) chunks)))))
                       task        (submit-virtual after (bound-fn* #(if @errored?
                                                                       (do (call-records/record-tool-call-end!
                                                                            record-id {:status "skipped"})
                                                                           [])
                                                                       (run-recorded-tool record-id toolCallId toolName
                                                                                          tools chunks))))]
                   (vswap! started conj task)
                   (when runs-alone?
                     (vreset! alone task))
                   (vswap! active assoc toolCallId {:task task})))

               :error
               (let [cut-off (u/for-map [[id {:keys [task chunks]}] @active
                                         :when (not task)
                                         :let  [tool-name (:toolName (first chunks))]]
                               [id (if (contains? tools tool-name) tool-name "unknown")])]
                 (vreset! errored? true)
                 (when (seq cut-off)
                   (log/warn "Dropping tool calls that a stream error cut off" {:tool-calls cut-off})
                   (vswap! active #(apply dissoc % (keys cut-off)))))

               ;; otherwise: do nothing
               nil)
             (rf result chunk))))))))

(def ^:private max-body-preview-chars
  "Cap on the body snippet spliced into provider error messages."
  500)

(defn- extract-error-message
  "First non-blank string under `[:error :message]`, `:error`, `:detail`, or `:message`.
  Non-strings and whitespace-only strings fall through to the next key."
  [m]
  ;; Filter per-lookup so a structured value (e.g. {:error {:code 500}}) never gets
  ;; str-coerced into the user-facing exception message — bad shapes fall through to
  ;; the next key instead.
  (letfn [(s [v] (when (string? v) (not-empty (str/trim v))))]
    (or (s (get-in m [:error :message]))
        (s (:error m))
        (s (:detail m))
        (s (:message m)))))

(def ^:private body-slurp-chunk-chars
  "Read-chunk size for [[slurp-bounded]]. Keeps the transient buffer small so a tiny error
  envelope costs a tiny allocation; only a body that actually reaches the cap pays for it."
  8192)

(defn- slurp-bounded
  "Read at most `limit` chars from `r` as UTF-8, returning nil on read error or empty input.
  Grows a `StringBuilder` in [[body-slurp-chunk-chars]] chunks so memory scales with the real
  body rather than pre-allocating the worst-case `limit`-sized buffer up front."
  [r limit]
  (try
    (with-open [rdr (io/reader r :encoding "UTF-8")]
      (let [buf (char-array body-slurp-chunk-chars)
            sb  (StringBuilder.)]
        (loop []
          (let [remaining (- limit (.length sb))]
            (if (<= remaining 0)
              (str sb)
              (let [n (.read ^java.io.Reader rdr buf 0 (min remaining body-slurp-chunk-chars))]
                (if (neg? n)
                  (when (pos? (.length sb)) (str sb))
                  (do (.append sb buf 0 n)
                      (recur)))))))))
    (catch Exception _ nil)))

(def ^:private max-body-slurp-chars
  "Cap on how many chars we read off an upstream InputStream body when decoding for error surfacing."
  ;; Large enough to cover any realistic JSON error envelope; small enough to bound the
  ;; pathological multi-MB case (e.g. a stuck stream from a misbehaving upstream).
  1000000)

(def ^:private max-body-log-chars
  "Cap on the body `pr-str` spliced into warn/error log lines. Larger than the user-facing
  preview cap since operators want more context, but still bounded so a multi-MB body — or
  a near-cap slurped stream — can't flood the logs. The full body always survives in `ex-data`."
  2000)

(defn- decode-bounded-body
  "Decode a clj-http response map's `:body` for error surfacing.
  Returns the response map with `:body` set to the decoded value, or — on parse failure —
  to the raw bounded string so [[body-preview]] still has something to surface."
  [res]
  ;; Bound-slurp InputStream bodies first so a giant upstream payload doesn't get pulled
  ;; fully into memory. On parse failure (e.g. the cap truncated us mid-envelope) we keep
  ;; the bounded string in :body rather than nil-ing it out.
  (let [bounded (cond-> res
                  (instance? InputStream (:body res))
                  (update :body #(or (slurp-bounded % max-body-slurp-chars) "")))]
    (try
      (json/decode-body bounded)
      (catch Exception _ bounded))))

(defn- truncate-to
  "Cap `s` at `limit` with a trailing ellipsis when it overflows."
  [s limit]
  (if (<= (count s) limit)
    s
    (str (subs s 0 limit) "…")))

(defn- bounded-pr-str
  "`pr-str` a body for error surfacing without first allocating an unbounded string.
  Walks the body and slices every string leaf to `limit` before printing — so a parsed
  JSON map like `{:detail \"<1MB>\"}` doesn't allocate the full 1MB leaf inside `pr-str`
  only for the caller to truncate it back down. Collections also render under
  `*print-length*`/`*print-level*` to bound element count and nesting depth."
  [body limit]
  (binding [*print-length* 100
            *print-level*  10]
    (pr-str (match/replace-all body
              #'string? (truncate-to &match limit)))))

(defn- truncate-to-preview-limit
  "Cap `s` at [[max-body-preview-chars]] with a trailing ellipsis when it overflows."
  [s]
  (truncate-to s max-body-preview-chars))

(defn body-for-log
  "Bounded `pr-str` of a coerced body for warn/error log lines, capped at [[max-body-log-chars]].
  Public so the agent loop's error logging bounds the body the same way.
  Assumes a bounded input (a decoded ≤[[max-body-slurp-chars]] body) — the walk bounds rendered
  output, not traversal, so a large unbounded collection would still be fully walked."
  [body]
  (truncate-to (bounded-pr-str body max-body-log-chars) max-body-log-chars))

(defn- body-preview
  "Short snippet of an upstream response body for the user-facing exception message.
  Non-empty maps/arrays without a recognised human-readable field fall back to `pr-str` and emit a warn.
  Nil/empty bodies return nil."
  [body]
  (let [extracted (cond
                    (nil? body)        nil
                    (string? body)     body
                    (map? body)        (extract-error-message body)
                    (sequential? body) (let [head (first body)]
                                         (cond
                                           (map? head)    (extract-error-message head)
                                           (string? head) head
                                           :else          nil))
                    :else              nil)
        ;; Surface *some* context in the message even for unrecognised shapes — a raw pr-str
        ;; beats a bare "HTTP 500" with no clue what the upstream said. rethrow-api-error! logs
        ;; the (bounded) body once already, so we don't warn again here.
        s         (or extracted
                      (when (and (or (map? body) (sequential? body)) (seq body))
                        (truncate-to-preview-limit (bounded-pr-str body max-body-preview-chars))))]
    (some-> s str/trim not-empty truncate-to-preview-limit)))

(def ^:private auth-error-statuses
  "Statuses whose upstream body may carry provider-side auth/account detail
  (raw API keys, org/account names, tenant IDs). For these we don't splice a
  body preview into the message the caller sees."
  #{401 403})

(defn decode-error-body
  "The response map on a provider HTTP exception's ex-data, with its body decoded for
  inspection. Consumes and closes a streamed body, so a caller that swallows the
  exception (e.g. to retry) does not leak the connection."
  [e]
  (decode-bounded-body (ex-data e)))

(defn rethrow-api-error!
  "Rethrow a provider HTTP exception with a translated, user-facing message.
  `res->message` receives the decoded response map and returns the provider-specific message.
  A body preview is appended to the message except on 401/403 (see [[auth-error-statuses]]),
  where the body may carry sensitive auth/account detail. The warn log carries provider and
  status only — response bodies are never logged; the full body travels on the thrown ex-data.
  ex-data is an explicit allow-list of `:status`, `:reason-phrase`, `:headers`, `:body`, plus provider tags.
  Exceptions already tagged `:api-error true` are rethrown unchanged."
  [provider res->message ^Throwable e]
  (let [data (ex-data e)]
    (cond
      (:api-error data)
      (throw e)

      (:body data)
      (let [res     (decode-bounded-body data)
            base    (res->message res)
            preview (when-not (contains? auth-error-statuses (:status res))
                      (body-preview (:body res)))
            msg     (cond-> base
                      preview (str " — " preview))]
        (log/warnf "Provider API request failed: provider=%s status=%s"
                   provider (:status res))
        ;; Allow-list explicitly — clj-http responses carry :http-client (a Closeable),
        ;; :trace-redirects, :orig-content-encoding, etc., none of which should propagate downstream.
        ;; :headers is included so the retry path in metabase.metabot.self/parse-retry-after-header
        ;; can still honor Retry-After on 429/529 responses.
        (throw (ex-info msg
                        (merge (select-keys res [:status :reason-phrase :headers :body])
                               {:api-error  true
                                :provider   provider
                                :error-code :provider-api-error})
                        e)))

      :else
      (let [exception-class (some-> e .getClass .getName)
            msg             (ex-message e)]
        (log/warnf "Provider API request failed (no response): provider=%s class=%s message=%s"
                   provider exception-class msg)
        ;; ex-message can be nil/blank for exceptions thrown without one (e.g. (RuntimeException.))
        ;; — skip the colon when the cause has nothing to say.
        (throw (ex-info (if (str/blank? msg)
                          (tru "{0} API request failed" provider)
                          (tru "{0} API request failed: {1}" provider msg))
                        {:api-error       true
                         :provider        provider
                         :error-code      :provider-request-failed
                         :exception-class exception-class}
                        e))))))

(defn reducible-with-api-errors
  "Wrap a reducible stream so exceptions thrown during its (lazy) consumption are
  routed through [[rethrow-api-error!]], the same translation applied to
  request-time failures. Provider adapters consume their SSE body outside the
  request `try` (the reduction happens later, in the agent loop), so a
  mid-stream failure — e.g. a `SocketTimeoutException` between chunks — would
  otherwise surface raw instead of in the provider-friendly error shape.

  Takes the reducible first so adapters can thread it straight off
  [[sse-reducible]]/`capture-stream` with `->`.

  An exception that `rf` throws comes from Metabot's own code downstream (the adapter's chunk translation, the agent
  loop), so it is rethrown as it is, without the provider tag. The chunk translation counts as Metabot's code also
  when it throws because the provider sent a stream that is wrong, such as an event with no type: nothing here can
  tell that case from a fault in the translation."
  [reducible provider res->message]
  (reify clojure.lang.IReduceInit
    (reduce [_ rf init]
      (let [downstream (volatile! nil)
            guarded-rf (fn [acc x]
                         (try
                           (rf acc x)
                           (catch Exception e
                             (vreset! downstream e)
                             (throw e))))]
        (try
          (reduce guarded-rf init reducible)
          (catch Exception e
            ;; A wrapper between here and the provider stream may have translated the exception, so check the record.
            (throw (or @downstream (rethrow-api-error! provider res->message e)))))))))

(defn missing-api-key-ex
  "Create a standardized missing-API-key exception for provider adapters."
  [llm-type]
  (ex-info (tru "No {0} API key is set" llm-type)
           {:api-error  true
            :error-code :api-key-missing}))

(def NetworkPolicyFloor
  "The `:network-policy-floor` [[resolve-auth]] may put on an auth map, as the set of policies
  [[metabase.llm.settings/network-policy]] ranks. Derived from that list rather than spelled out again, so
  a policy added there cannot leave this behind."
  (into [:enum] u.http/configurable-network-policies))

(defn resolve-auth
  "Pick the right auth map for an LLM request.

  - When `ai-proxy?` is true, uses the Metabase Cloud proxy (errors if unconfigured). When the environment supplies
    the proxy URL it carries a `:network-policy-floor` of `:allow-private`, so private cluster addresses remain
    reachable under the default policy; see [[metabase.llm.settings/network-policy]].
  - Otherwise uses the provider's BYOK `auth`."
  [provider-slug llm-type auth ai-proxy?]
  (let [proxy-auth (when-let [base (llm/llm-proxy-base-url)]
                     (cond-> {:url     (str (str/replace base #"/+$" "") "/" provider-slug)
                              :headers {"x-metabase-instance-token"
                                        (premium-features/premium-embedding-token)}}
                       ;; only an environment-supplied URL is deployment-controlled: a superuser can write the
                       ;; stored setting through the generic settings API, which must not widen the policy
                       (setting/env-var-value :llm-proxy-base-url)
                       (assoc :network-policy-floor :allow-private)))]
    (if ai-proxy?
      (or proxy-auth
          (throw (ex-info (tru "AI proxy is not configured")
                          {:api-error  true
                           :error-code :proxy-not-configured})))
      (or auth
          (throw (missing-api-key-ex llm-type))))))

(defn deadline-remaining-ms
  "The milliseconds left before `deadline-nanos`, a `System/nanoTime` value, at least 0, or nil when it is nil."
  [deadline-nanos]
  (when deadline-nanos
    (max 0 (quot (- (long deadline-nanos) (System/nanoTime)) 1000000))))

(defn clamp-to-deadline
  "`request-options`, the [[request]] opts of one request, with its connection and socket timeouts no longer than the
  time left before `deadline-nanos`. Unchanged when `deadline-nanos` is nil. Throws once the deadline has passed, so
  no request is sent after it."
  [request-options deadline-nanos]
  (if-let [left (deadline-remaining-ms deadline-nanos)]
    (do
      (when-not (pos? (long left))
        (throw (ex-info "The deadline of this LLM call has passed" {:error-code :deadline-passed})))
      (assoc request-options
             :connection-timeout (min (long (or (:connection-timeout request-options) (llm/llm-connection-timeout-ms))) left)
             :socket-timeout     (min (long (or (:socket-timeout request-options) (llm/llm-request-timeout-ms))) left)))
    request-options))

(defn request
  "Perform an LLM HTTP request with the given auth (a map of `:url` and `:headers`).
  Forces a connection + socket timeout on every request so a hung upstream can
  never block the caller forever. The timeouts default to the operator-tunable
  [[metabase.llm.settings/llm-connection-timeout-ms]] and
  [[metabase.llm.settings/llm-request-timeout-ms]] settings (read
  at call time). Callers can
  override either timeout per request by passing `:connection-timeout` /
  `:socket-timeout` in `req`. With `:deadline-nanos` in `req`, both are clamped to
  the time left, and once the deadline has passed nothing is sent (see [[clamp-to-deadline]]).

  The connection resolves DNS through a resolver that enforces
  [[metabase.llm.settings/llm-allowed-networks]] on the addresses it actually
  opens; see [[metabase.llm.settings/llm-request-opts]]. Auth returned by
  [[resolve-auth]] may supply `:network-policy-floor` for a
  deployment-controlled service."
  [{:keys [url headers network-policy-floor]} {:keys [deadline-nanos] :as req}]
  (llm/assert-llm-host-allowed! url)
  (let [policy-opts (llm/llm-request-opts network-policy-floor url)
        ;; here and not earlier, since resolving the auth can take a network round trip of its own
        req         (cond-> (dissoc req :deadline-nanos)
                      deadline-nanos (clamp-to-deadline deadline-nanos))]
    (try
      (http/request (-> {:connection-timeout (llm/llm-connection-timeout-ms)
                         :socket-timeout     (llm/llm-request-timeout-ms)}
                        (merge req)
                        (update :url #(str url %))
                        (update :headers merge headers)
                        (merge policy-opts)))
      (catch Exception e
        (llm/rethrow-if-llm-network-policy-error! e url)
        (throw e)))))
