(ns metabase.metabot.self
  "LLM client infrastructure using reducible streams.

  Key design decisions:
  - LLM APIs return IReduceInit (reducible) instead of core.async channels
  - Standard Clojure transducers work directly: (into [] xf (claude-raw {...}))
  - Tools can return plain values or IReduceInit (for streaming results)
  - No core.async required anywhere

  TODO:
  - figure out what's lacking compared to ai-service"
  (:require
   [clojure.string :as str]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.api.common :as api]
   [metabase.llm.provider :as llm.provider]
   [metabase.metabot.call-records :as call-records]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.core :as core]
   [metabase.metabot.self.registry :as registry]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.usage :as usage]
   [metabase.metabot.util :as metabot.u]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli.registry :as mr]
   [metabase.util.o11y :refer [with-span]])
  (:import
   (java.time OffsetDateTime)))

(set! *warn-on-reflection* true)

(defn- normalize-known-model
  "Check one adapter's `supported-models` value carries a `:display-name` (and optionally a
  `:context-window`). Anything else throws, so an adapter that invents a different shape fails loudly
  instead of quietly documenting a model with no name — [[metabase.cmd.ai-provider-dox]] falls back to the
  model id in the Model column, which reads as a name rather than as a gap."
  [provider model-id value]
  (if (:display-name value)
    value
    (throw (ex-info (str "Unrecognized supported-models entry for " provider)
                    {:provider provider :model model-id :value value}))))

(defn known-models
  "The models `provider`'s adapter is willing to offer, as `{model-id {:display-name ... :context-window ...}}`.

  This is the allow-list [[list-models]] intersects with the provider's live catalog, so a model listed here is
  available only if the connection's credentials can actually reach it. Returns nil for the provider types that have
  no allow-list: `azure` and `openai-compatible`, whose model is the one the admin names, `vllm` and `ollama`, which
  serve whatever the operator loaded, and `google` and `metabase`, whose catalogs are fixed in [[metabase.llm.provider]]
  instead."
  [provider]
  (when-let [models (registry/optional provider :supported-models)]
    (into {}
          (map (fn [[model-id value]] [model-id (normalize-known-model provider model-id value)]))
          models)))

(defn- parse-provider-model
  "Resolve a `connection-key/model` string into the adapter, model, and credentials needed to serve it.
  Throws a 400 when the string names a connection that is not configured, so a stale
  `llm-metabot-provider` surfaces as a clear error rather than an unauthenticated request."
  [s]
  (let [{:keys [type model credentials ai-proxy?]}
        (or (llm.provider/resolve-model-ref s)
            (throw (ex-info (tru "No LLM provider connection named {0} is configured."
                                 (pr-str (llm.provider/model-ref->connection-key s)))
                            {:status-code 400
                             :api-error   true
                             :error-code  :llm-not-configured
                             :model-ref   s})))]
    {:provider    type
     :stream-fn   (registry/required type :stream)
     :model       model
     :credentials credentials
     :ai-proxy?   ai-proxy?}))

(defn context-window-tokens
  "Input context window (tokens) for a `connection-key/model` string, or nil when the
  connection, provider, or model isn't one we know.

  This is the ceiling a conversation's context (`contextTokens`, the last call's
  prompt + completion) cannot grow past: the max *input* tokens for providers that
  publish split input/output limits (OpenAI's 1,050,000 window is 922,000 input +
  128,000 output), and the shared context window for providers whose output counts
  against the window itself (Anthropic et al.)."
  [model-ref]
  (registry/context-window-tokens model-ref))

(defn list-models
  "List available models for a provider using its configured credentials, or `:credentials` in `opts`.
  The shape of the credentials map varies by provider: API-key providers take `{:api-key ...}`, while Bedrock takes
  optional AWS key material and region (see [[metabase.metabot.self.bedrock/list-models]])."
  ([provider]
   ((registry/required provider :list-models)))
  ([provider opts]
   ((registry/required provider :list-models) opts)))

;;; General LLM calling
;; Matches the Python ai-service retry behavior:
;;   - tenacity @retry on _get_stream_response: 3 attempts on RateLimitError
;;   - litellm _should_retry: retries on 408, 409, 429, and >= 500
;;   - litellm _calculate_retry_after: exponential backoff 0.5 * 2^attempt,
;;     clamped to [0, 8s], plus random jitter up to 0.75s.
;;     Respects Retry-After header if present and ≤ 60s.

(def ^:private ^:const max-llm-retries
  "Maximum number of LLM call attempts (1 initial + 2 retries)."
  3)

(def ^:private ^:const initial-retry-delay-ms
  "Base delay for exponential backoff (milliseconds). Matches litellm INITIAL_RETRY_DELAY = 0.5s."
  500)

(def ^:private ^:const max-retry-delay-ms
  "Maximum delay between retries (milliseconds). Matches litellm MAX_RETRY_DELAY = 8.0s."
  8000)

(def ^:private ^:const max-jitter-ms
  "Maximum random jitter added to retry delay (milliseconds). Matches litellm JITTER = 0.75s."
  750)

(defn- retryable-status?
  "Whether an HTTP status code should trigger a retry.
  Matches litellm._should_retry: 408 (timeout), 409 (conflict), 429 (rate limit), >= 500."
  [status]
  (when status
    (or (= status 408)
        (= status 409)
        (= status 429)
        (>= status 500))))

(defn- connection-error?
  "True if `t` is a transient connection/timeout failure worth retrying."
  [t]
  (or (instance? java.net.ConnectException t)
      (instance? java.net.SocketTimeoutException t)
      (instance? java.io.IOException t)))

(defn- retryable-error?
  "Whether an exception represents a transient LLM error worth retrying.
  Checks for retryable HTTP status codes in ex-data (set by claude-raw/openai-raw)
  and connection-level failures.

  Walks the cause chain because provider adapters wrap the underlying socket
  error: `rethrow-api-error!` rethrows e.g. a `Read timed out` as an
  `ExceptionInfo` (with `:error-code :provider-request-failed` and no `:status`)
  whose *cause* is the original `SocketTimeoutException`. Inspecting only the
  top-level exception would miss it and we'd never retry a transient timeout.

  An adapter opts a specific failure out of that default by tagging its ex-data
  `:retryable? false` (top-level only), which wins over both checks. Note that
  omitting `:status` does not — the cause walk still matches."
  [^Exception e]
  (let [data (ex-data e)]
    (if (false? (:retryable? data))
      false
      (boolean
       (or (retryable-status? (:status data))
           ;; Connection errors (e.g. under load, connection refused/reset), possibly
           ;; wrapped one or more levels deep by a provider adapter. Bounded to 10
           ;; levels to guard against a cyclic getCause chain.
           (some connection-error? (take 10 (take-while some? (iterate #(some-> ^Throwable % .getCause) e)))))))))

(defn- parse-retry-after-header
  "Extract retry-after seconds from response headers in ex-data, if present and ≤ 60s.
  Returns nil if not present or not a reasonable value. Handle repeated headers defensively so a
  malformed header never turns a retryable error into an uncaught cast/parse error."
  [^Exception e]
  (when-let [headers (:headers (ex-data e))]
    (when-let [raw (or (get headers "retry-after")
                       (get headers "Retry-After"))]
      (let [retry-after (if (sequential? raw) (first raw) raw)]
        (when (string? retry-after)
          (try
            (let [seconds (Long/parseLong retry-after)]
              (when (<= 0 seconds 60)
                (* seconds 1000)))
            (catch NumberFormatException _ nil)))))))

(defn- retry-delay-ms
  "Calculate retry delay in milliseconds using exponential backoff with jitter.
  Respects Retry-After header when present. Matches litellm._calculate_retry_after."
  [attempt ^Exception e]
  (let [header-ms  (parse-retry-after-header e)
        jitter     (long (* max-jitter-ms (Math/random)))
        backoff-ms (-> (* initial-retry-delay-ms (Math/pow 2.0 (dec attempt)))
                       (long)
                       (max 0)
                       (min max-retry-delay-ms))]
    (+ (if (and header-ms (pos? header-ms))
         header-ms
         backoff-ms)
       jitter)))

(defn- provider-label
  "The `:provider` label on an LLM call's metrics: the type of the connection serving it, so `metabase` when proxied."
  [{:keys [provider ai-proxy?]}]
  (if ai-proxy? "metabase" provider))

(def ^:private streamed-error-class
  "The `error-type` label and the recorded error class of a failure that the provider streamed instead of throwing."
  "llm-sse-error")

(defn- report-aisdk-errors-xf
  "Transducer that logs and increments the llm-errors counter for :error parts in the aisdk stream."
  [tracking-opts]
  (map (fn [part]
         (when (= (:type part) :error)
           ;; A streamed `:error` part means the provider failed mid-response (e.g. an OpenAI
           ;; `response.failed`) without throwing, so nothing else logs it. Surface it here so it
           ;; shows up in the server logs alongside the metric and the persisted turn error.
           ;; Only these fields: the others of a provider's error object can name an account or a project.
           (log/error "Metabot LLM stream returned an error"
                      {:model  (:model tracking-opts "unknown")
                       :source (:tag tracking-opts "none")
                       :error  (select-keys (:error part) [:message :code :type :status :error-code])})
           (analytics/inc! :metabase-metabot/llm-errors
                           {:model      (:model tracking-opts "unknown")
                            :source     (:tag tracking-opts "none")
                            :provider   (provider-label tracking-opts)
                            :error-type streamed-error-class}))
         part)))

(defn- report-token-usage-xf
  "Transducer that reports token_usage metrics for :usage parts in the aisdk stream.

  Every field goes to [[metabase.metabot.usage/log-ai-usage!]], where `:tag` stands in for a missing `:source`. The id
  of the AiUsageLog it records goes into `observed`, the volatile of the LLM call attempt, as `:usage-log-id`.

  Prometheus + Snowplow:
    - `:model`      - the model reference (e.g. `openrouter/anthropic/claude-haiku-4.5`)
    - `:tag`        - the specific purpose for which the tokens were used (e.g. 'agent', 'sql-fixing')
    - `:provider`   - the provider type serving it (e.g. `openrouter`)
    - `:ai-proxy?`  - whether the call went through the managed AI proxy, reported as the `metabase` provider

  Snowplow only:
    - `:model-name` - the model as the provider names it (e.g. `anthropic/claude-haiku-4.5`)
    - `:profile-id` - the profile id (e.g. `:internal`)
    - `:request-id` - UUID string for this request
    - `:session-id` - conversation UUID string
    - `:source`     - the source of the request (e.g., 'metabot_agent', 'document_generate_content').
                      Indicates which API endpoint or workflow initiated the LLM call."
  [{:keys [model model-name provider profile-id request-id session-id source tag ai-proxy?] :as tracking-opts}
   observed]
  (let [start-ms      (u/start-timer)]
    (map (fn [part]
           (when (= (:type part) :usage)
             (let [usage           (:usage part)
                   model           (or model (:model part) "unknown")
                   prompt          (:promptTokens usage 0)
                   completion      (:completionTokens usage 0)
                   cache-creation  (:cacheCreationTokens usage 0)
                   cache-read      (:cacheReadTokens usage 0)]
               (analytics.core/track-token-usage!
                ;; The caller can omit request-id (and other snowplow opts) to skip snowplow tracking.
                {:prometheus            true
                 :snowplow              (some? request-id)
                 :profile               (some-> profile-id name)
                 :model-id              model
                 :provider              (provider-label tracking-opts)
                 :model-name            model-name
                 :prompt-tokens         prompt
                 :completion-tokens     completion
                 :cache-creation-tokens cache-creation
                 :cache-read-tokens     cache-read
                 :total-tokens          (+ prompt completion)
                 :estimated-costs-usd   0.0
                 :duration-ms           (long (u/since-ms start-ms))
                 :user-id               api/*current-user-id*
                 :request-id            (some-> request-id analytics.core/uuid->ai-service-hex-uuid)
                 :session-id            session-id
                 :source                source
                 :tag                   tag})
               (let [usage-log-id (usage/log-ai-usage!
                                   {:source                (or source tag "unknown")
                                    :model                 model
                                    :provider              provider
                                    :model-name            model-name
                                    :prompt-tokens         prompt
                                    :completion-tokens     completion
                                    :cache-creation-tokens cache-creation
                                    :cache-read-tokens     cache-read
                                    :conversation-id       session-id
                                    ;; ai_usage_log names only the profiles its analytics views label, so a profile
                                    ;; outside that list is logged without one rather than failing the turn.
                                    :profile-id            (usage/valid-usage-profile-id profile-id)
                                    :request-id            request-id
                                    :ai-proxied            (boolean ai-proxy?)})]
                 ;; The record of the attempt names the row that holds its tokens.
                 (when (pos-int? usage-log-id)
                   (vswap! observed assoc :usage-log-id usage-log-id)))))
           part))))

(defn track-ai-service-event!
  "Fires one :snowplow/ai_service_event named `event` for the turn in `tracking-opts`, with the envelope every
  Metabot event shares: the hashed license token, the request id in its hex form, source, user, session, profile.
  Fires only when :source and :request-id are present. `event-fields` carries what is the event's own:
  :result, :duration-ms, :event-details. One envelope keeps the events of a turn joinable on request_id.

  Never throws: a report must not change the outcome of the turn it reports. The envelope reads settings
  before `track-event!` and its own guard run, so a failure there is caught here, logged, and returns false,
  the same contract as `track-event!`."
  [{:keys [request-id session-id source profile-id]} event event-fields]
  (boolean
   (when (and (some? source)
              (some? request-id))
     (try
       (analytics.core/track-event! :snowplow/ai_service_event
                                    (merge {:hashed-metabase-license-token (analytics.core/hashed-metabase-token-or-uuid)
                                            :request-id                    (analytics.core/uuid->ai-service-hex-uuid request-id)
                                            :source                        source
                                            :event                         event
                                            :user-id                       api/*current-user-id*
                                            :session-id                    session-id
                                            :profile                       (some-> profile-id name)}
                                           event-fields))
       (catch Throwable e
         (log/warnf e "Error sending %s ai_service_event" event)
         false)))))

(defn- report-tool-usage-xf
  "Transducer that fires an agent_used_tool :snowplow/ai_service_event per tool call.
  Only fires when :source and :request-id are present in tracking-opts. A tool name outside `tools` is
  model output that may carry user data, so it is reported as \"unknown\".

  A failed call also reports its error's class and code from `tools.runtime/invoke`.
  The codes are namespaced keywords, so moving or renaming one changes the reported value.
  They describe the whole call, not the failed items inside a batched call.
  The message and the recovery text never leave the instance.

  A call that ran the query repair reports `repairs`, the names of the repair passes that changed its query
  (`metabase.agent-lib.representations.repair/repairs`): `[]` when none did. The key is absent for a tool that
  runs no repair and for a failed call. The names are code constants, so a rename of a pass changes the
  reported value."
  [{:keys [iteration] :as tracking-opts} tools]
  (map (fn [part]
         (when (= (:type part) :tool-output)
           (let [{:keys [class code] :as error} (get-in part [:result :error])
                 repairs                        (get-in part [:result :structured-output :repairs])]
             (track-ai-service-event! tracking-opts "agent_used_tool"
                                      {:duration-ms   (some-> (:duration-ms part) long)
                                       ;; A failed call carries `:error` on its result — success
                                       ;; is the absence of it, as it is everywhere else.
                                       :result        (if error "error" "success")
                                       :event-details (cond-> {"tool_name" (if (contains? tools (:function part))
                                                                             (:function part)
                                                                             "unknown")}
                                                        (some? iteration) (assoc "step" iteration)
                                                        (some? repairs)   (assoc "repairs" repairs)
                                                        error             (assoc "error_class" (name class)
                                                                                 "error_code"  (u/qualified-name code)))})))
         part)))

(declare streamed-status)

(defn- observe-llm-call-xf
  "Transducer that keeps, in the volatile `observed` of one LLM call attempt, what the attempt's parts say about its
  end: the provider's finish reason of its `:usage` part, and the `:error` of an `:error` part.
  [[llm-call-outcome]] reads it. Goes before [[streamed-error-xf]], which reduces the error to what Metabot shows.
  [[report-token-usage-xf]] adds the `:usage-log-id` of the tokens it logs."
  [observed]
  (map (fn [{:keys [raw-finish-reason finish-reason error] :as part}]
         (case (:type part)
           :usage (when-let [reason (or raw-finish-reason finish-reason)]
                    (vswap! observed assoc :finish-reason reason))
           :error (vswap! observed assoc :error error)
           nil)
         part)))

(defn- observe-provider-end-xf
  "Transducer that keeps, in the volatile `observed` of one LLM call attempt, when the provider's stream ended, as
  `:finished-at`. Goes first, so its completion runs before [[core/tool-executor-xf]] waits for the tools of the
  step: the end of the attempt's record then holds no tool time."
  [observed]
  (fn [rf]
    (fn
      ([] (rf))
      ([acc] (vswap! observed assoc :finished-at (OffsetDateTime/now)) (rf acc))
      ([acc x] (rf acc x)))))

(defn- llm-call-outcome
  "What [[call-records/record-llm-call-end!]] takes for an LLM call attempt that returned, from what it `observed`.

  An attempt whose stream held an error ended with `error`, and one whose consumer stopped reading it with `aborted`."
  [{:keys [usage-log-id finish-reason finished-at error consumer-stopped?]}]
  (cond-> {:status        (cond
                            error             "error"
                            consumer-stopped? "aborted"
                            :else             "ok")
           :usage-log-id  usage-log-id
           :finish-reason finish-reason
           :finished-at   finished-at}
    error (assoc :error-class  streamed-error-class
                 :error-status (streamed-status error))))

(defn- thrown-llm-call-outcome
  "What [[call-records/record-llm-call-end!]] takes for an LLM call attempt that threw `e`, after which Metabot
  waits `delay` ms for the next attempt, or makes none when `delay` is nil."
  [^Exception e {:keys [error] :as observed} delay]
  (let [status (:status (ex-data e))]
    ;; An attempt can fail after its usage part, so a failed attempt keeps the row of its tokens.
    (assoc (select-keys observed [:usage-log-id :finish-reason :finished-at])
           :status         "error"
           ;; The structured path throws for an error that the provider streamed; the record names that error.
           :error-class    (if error streamed-error-class (.getSimpleName (class e)))
           :error-status   (cond
                             (int? status) status
                             error         (streamed-status error))
           :retry-delay-ms delay)))

(defn- with-retries
  "Execute `(thunk call)` with retry logic for transient LLM errors.
  Retries up to `max-llm-retries` attempts with exponential backoff.
  Records prometheus metrics with `:model` and `:tag` from `tracking-opts`, and its [[provider-label]], as labels.

  Each attempt is recorded as one MetabotLlmCall (see [[call-records]]): its start before the thunk runs, and its end
  when the thunk returns or throws. `call` is that attempt: `:id`, the id of its record or nil, and `:observed`, a
  volatile that the thunk fills through [[observe-llm-call-xf]] and [[observe-provider-end-xf]] with what the end of
  the record needs.

  `retry?` is an optional predicate on the caught exception, ANDed with
  [[retryable-error?]]; returning false surfaces the error without retrying. The
  streaming path passes one to avoid replaying a partially-consumed response.

  `:max-attempts` in `tracking-opts` replaces `max-llm-retries` as the attempt count.

  With `:deadline-nanos` in `tracking-opts`, a retry whose wait (backoff or Retry-After) would end at or past the
  deadline fails at once with the error that caused it."
  ([tracking-opts thunk]
   (with-retries tracking-opts thunk (constantly true)))
  ([tracking-opts thunk retry?]
   (let [labels       {:model    (:model tracking-opts)
                       :source   (:tag tracking-opts)
                       :provider (provider-label tracking-opts)}
         max-attempts (long (or (:max-attempts tracking-opts) max-llm-retries))]
     (loop [attempt 1]
       (analytics/inc! :metabase-metabot/llm-requests labels)
       (let [timer  (u/start-timer)
             call   {:id       (call-records/record-llm-call-start! tracking-opts attempt)
                     :observed (volatile! nil)}
             result (try
                      (let [value (thunk call)]
                        (call-records/record-llm-call-end! (:id call) (llm-call-outcome @(:observed call)))
                        {:ok value})
                      (catch Exception e
                        (if-let [delay (when (and (< attempt max-attempts)
                                                  (retry? e)
                                                  (retryable-error? e))
                                         (let [delay (retry-delay-ms attempt e)
                                               left  (core/deadline-remaining-ms (:deadline-nanos tracking-opts))]
                                           (when (or (nil? left) (< delay (long left)))
                                             delay)))]
                          (do
                            (log/warn "LLM call failed with retryable error, retrying"
                                      {:attempt attempt
                                       :max     max-attempts
                                       :delay   delay
                                       :status  (:status (ex-data e))
                                       :error   (ex-message e)})
                            (analytics/inc! :metabase-metabot/llm-retries labels)
                            (call-records/record-llm-call-end!
                             (:id call) (thrown-llm-call-outcome e @(:observed call) delay))
                            {:retry delay})
                          (do (analytics/inc! :metabase-metabot/llm-errors
                                              (assoc labels :error-type (.getSimpleName (class e))))
                              (call-records/record-llm-call-end!
                               (:id call) (thrown-llm-call-outcome e @(:observed call) nil))
                              (throw e))))
                      (finally
                        (analytics/observe! :metabase-metabot/llm-duration-ms labels (u/since-ms timer))))]
         (if-let [delay (:retry result)]
           (do (Thread/sleep ^long delay)
               (recur (inc attempt)))
           (:ok result)))))))

(def ^:private provider-billing-error-codes
  "Codes Anthropic and OpenAI put in an error body when the account is out of credit or over a spend limit."
  #{"billing_error" "enforced_spend_limit_reached" "insufficient_quota" "credit_balance_exhausted"
    "organization_spend_limit_exceeded" "project_spend_limit_exceeded" "organization_usage_limit_exceeded"})

(def ^:private provider-unavailable-error-types
  "Error types Anthropic uses for a failure on its side, in a 5xx response or in an error event streamed after a 200."
  #{"api_error" "timeout_error" "overloaded_error"})

(defn- provider-failure
  "Classify a provider failure as `:billing`, `:rate-limit`, `:auth` or `:unavailable`, or nil for any other failure.
  Reads its HTTP `status`, nil for an error streamed after a 200, and the `error` object the provider sent."
  [status {error-type :type error-code :code :keys [message details]}]
  (cond
    (or (= status 402)
        (some provider-billing-error-codes [error-type error-code (:error_code details)])
        ;; Anthropic reports a used-up credit balance or spend limit as a plain invalid_request_error
        (and (= status 400) (re-find #"credit balance|API usage limits" (str message))))
    :billing

    (= status 429)
    :rate-limit

    (or (= status 401) (= "permission_error" error-type))
    :auth

    (or (some-> status (>= 500)) (provider-unavailable-error-types error-type))
    :unavailable))

(defn- error-object
  "The provider's `error` object in the body of an error response."
  [body]
  ;; Mistral puts its error at the top level, not under `error`.
  (or (:error body) body))

(def ^:private kind-only-failures
  "The kind of provider failure for each HTTP status, and each error type or code of a provider, that has no
  user-facing message in [[provider-error]]."
  ;; A 403 gets a kind and no message: its cause can be a blocked region, which the `:auth` message does not describe.
  {403                           :auth
   404                           :not-found
   408                           :unavailable
   "rate_limit_error"            :rate-limit
   "rate_limit_exceeded"         :rate-limit
   "authentication_error"        :auth
   "invalid_api_key"             :auth
   "not_found_error"             :not-found
   "model_not_found"             :not-found
   ;; Mistral's 400 for a model that does not exist. https://docs.mistral.ai/resources/error-glossary
   "invalid_model"               :not-found
   ;; Z.AI's 400 "Unknown Model". https://docs.z.ai/api-reference/api-code
   "1211"                        :not-found
   "server_error"                :unavailable
   ;; Z.AI's finish reason for a failure upstream of it. https://docs.z.ai/api-reference/llm/chat-completion
   "network_error"               :unavailable
   ;; The exception types that Bedrock's `InvokeModelWithResponseStream` streams after its 200.
   ;; https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_ResponseStream.html
   "throttlingException"         :rate-limit
   "serviceUnavailableException" :unavailable
   "internalServerException"     :unavailable
   "modelTimeoutException"       :unavailable
   "modelStreamErrorException"   :unavailable})

(defn- streamed-status
  "The HTTP status of a failure that the provider streamed after its 200, or nil.

  OpenRouter and Gemini stream the HTTP status as an integer `error.code`. Other providers send their own integer
  codes there, such as Z.AI's 1261 and 1113, so only a code in the HTTP status range is a status."
  [{error-code :code}]
  (when (and (int? error-code) (<= 100 error-code 599))
    error-code))

(defn- content-rejection?
  "True when the `error` is one of OpenRouter's 403s for the content of the exchange: input that its moderation
  flagged, a content filter that flagged the input or the output, or a model refusal that the provider sent as an
  error."
  ;; The content is at fault, not the credentials. The same refusal is model output on other providers.
  ;; https://openrouter.ai/docs/api_reference/errors-and-debugging ("Moderation errors", "Typed error codes")
  [{{:keys [reasons flagged_input error_type]} :metadata}]
  (boolean (or (seq reasons)
               flagged_input
               (#{"content_policy_violation" "refusal"} error_type))))

(defn- unknown-model?
  "True when the `error` is OpenRouter's 400 for a model ID that does not exist."
  ;; OpenRouter sends no code for it, only this text (probed 2026-11-24, stream and non-stream):
  ;; {"error": {"message": "does-not-exist-123 is not a valid model ID", "code": 400}}
  [status {:keys [message]}]
  (and (= 400 status)
       (boolean (re-find #"is not a valid model ID" (str message)))))

(defn- provider-failure-kind
  "Classify a provider failure as `:billing`, `:rate-limit`, `:auth`, `:not-found` or `:unavailable`, or nil when
  the provider rejected a request that Metabot made, such as a malformed, too long, flagged or refused one.

  Reads the same `status` and `error` as [[provider-failure]], and the [[streamed-status]] when `status` is nil.

  All rules read a status, a type or a code, with two exceptions that read the message text, because the provider
  sends a plain 400 with no code: Anthropic's used-up credit balance, which [[provider-failure]] matches for
  `:billing`, and OpenRouter's [[unknown-model?]] for `:not-found`. When a provider changes that text, the failure
  gets no kind."
  [status {error-type :type error-code :code :as error}]
  (let [status (or status (streamed-status error))]
    (when-not (and (= 403 status) (content-rejection? error))
      (or (provider-failure status error)
          (when (unknown-model? status error) :not-found)
          ;; A provider can send its own numeric code as a number or as a string, so read it as a string too.
          (some kind-only-failures [status error-type error-code (some-> error-code str)])))))

(def ^:private transport-error-codes
  "The `:error-code` of each exception for a request that Metabot sent and that got no response from the provider:
  the provider is unreachable, or the connection timed out or broke.

  [[core/rethrow-api-error!]] sets `:provider-request-failed`. The Ollama and vLLM adapters set their own codes, and
  the Google adapter sets one for its token request."
  #{:provider-request-failed
    :google-token-request-failed
    :ollama-unreachable :ollama-timeout :ollama-stream-interrupted
    :vllm-unreachable :vllm-timeout :vllm-stream-interrupted})

(defn call-failure
  "The kind of provider failure that made the LLM call throw `e`, or nil when the provider is not at fault.

  The `:error-code` of a provider API exception gives one of three cases:
  - `:provider-api-error`: the provider answered with an HTTP error. The kind is its [[provider-failure-kind]].
  - one of the [[transport-error-codes]]: `:request-failed`.
  - any other code: `:not-configured`. Metabot threw the exception before it sent a request, because a setting of
    the provider connection is absent or has a value that Metabot refuses (no API key, a stale
    `llm-metabot-provider`, an invalid region, a base URL on a network that the policy does not allow).

  Unlike [[provider-error]], this is the same on the managed provider: it says whose the failure is, not what to
  tell the user."
  [e]
  (let [{:keys [api-error status body error-code]} (ex-data e)]
    (when api-error
      (cond
        ;; Not the presence of `:status`: an exception of Metabot's own can have one, such as `:llm-host-not-allowed`.
        (= :provider-api-error error-code) (provider-failure-kind status (error-object body))
        (transport-error-codes error-code) :request-failed
        :else                              :not-configured))))

(def ^:private context-overflow-message
  "The overflow 400 text of providers that send no structured code for it.

  Probed 2026-10-09 (https://github.com/metabase/metabase/pull/83989): OpenRouter \"This endpoint's maximum context
  length is 200000 tokens\", DeepSeek \"This model's maximum context length is 1048576 tokens\", Mistral \"Prompt
  1000015 > 262144 maximum context length\", Moonshot \"exceeded model token limit: 262144\". Documented: Moonshot
  \"Input token length too long\" and \"prompt tokens + max_tokens exceeds the model specification\"
  (https://platform.kimi.ai/docs/api/errors), Anthropic \"prompt is too long\"
  (https://platform.claude.com/docs/en/build-with-claude/context-windows). Probed 2026-10-13: OpenRouter relays an
  upstream overflow as that upstream's own text, \"prompt is too long: 250027 tokens > 200000 maximum\". Gemini on
  Vertex: \"The input token count exceeds the maximum number of tokens allowed 1048576.\" with `INVALID_ARGUMENT`."
  (re-pattern (str/join "|" ["maximum context length"                    ; OpenRouter, DeepSeek, Mistral
                             "exceeded model token limit"                ; Moonshot
                             "token length too long"                     ; Moonshot
                             "exceeds the model specification"           ; Moonshot
                             "prompt is too long"                        ; Anthropic; OpenRouter relaying it
                             "input token count exceeds the maximum"]))) ; Gemini

(defn- context-overflow-object?
  "True when a provider's `error` object says the prompt does not fit the model's context window.

  Reads the object of a 400 body or of an error streamed after a 200."
  [{:keys [message code metadata]}]
  (or ;; https://openrouter.ai/docs/api_reference/errors-and-debugging ("Typed error codes")
   (= "context_length_exceeded" (:error_type metadata))
   ;; https://docs.z.ai/api-reference/api-code (1261 "Prompt too long")
   (= "1261" (str code))
   (boolean (re-find context-overflow-message (str message)))
   ;; OpenRouter sends an upstream's overflow as "Provider returned error", with no `error_type`. The upstream's own
   ;; body is a JSON string in `metadata.raw` (probed 2026-10-13, https://github.com/metabase/metabase/pull/83989).
   (boolean (re-find context-overflow-message (str (:raw metadata))))))

(defn- context-overflow?
  "True when a provider API error's ex-data is a 400 for a prompt that does not fit the model's context window."
  [{:keys [status body]}]
  (and (= status 400)
       (context-overflow-object? (error-object body))))

(defn- context-full-error
  "The user-facing `{:message :error-code}` for a conversation too long for the model's context window."
  []
  {:error-code core/context-full-error-code
   :message    (tru "This conversation has reached its maximum length and can''t continue. Please start a new chat.")})

(defn context-overflow-error
  "A user-facing `{:message :error-code}` for a request too long for the model's context window, or nil.

  Returns the map when the provider rejected the request because the conversation does not fit the window.
  Unlike [[provider-error]], this also applies on the managed provider: the conversation is full, not the account."
  [e]
  (let [data (ex-data e)]
    (when (and (:api-error data) (context-overflow? data))
      (context-full-error))))

(defn provider-error
  "A user-facing `{:message :error-code}` for a provider failure we can explain better than the generic error, or nil.
  Takes a provider API exception, or the failure's `provider`, `status` and `error` as [[provider-failure]] reads them.
  The optional `model-ref` is the model the failed call used, and defaults to [[metabot.settings/llm-metabot-provider]].

  On the managed provider only an outage gets one, since billing, rate limits and credentials there are Metabase's to
  fix. Only admins on their own key are told which provider failed and where to fix it."
  ([e]
   (provider-error e nil))
  ([e model-ref]
   (let [{:keys [api-error provider status body]} (ex-data e)]
     (when (and api-error provider)
       (provider-error provider status (error-object body) model-ref))))
  ([provider status error]
   (provider-error provider status error nil))
  ([provider status error model-ref]
   (when-let [failure (provider-failure status error)]
     (let [managed?      (llm.provider/managed-model-ref? (or model-ref (metabot.settings/llm-metabot-provider)))
           admin?        (and api/*is-superuser?* (not managed?))
           provider-name (or (some-> (llm.provider/provider-type provider) :label str) provider)]
       (when (or (= :unavailable failure) (not managed?))
         (case failure
           :billing     {:error-code "ai_provider_billing"
                         :message    (if admin?
                                       (tru "{0} rejected the request because of a billing issue, such as running out of credits. Check the billing settings for your account." provider-name)
                                       (tru "The AI provider rejected the request because of a billing issue. Please contact your administrator."))}
           :rate-limit  {:error-code "ai_provider_rate_limit"
                         :message    (if admin?
                                       (metabot.u/apply-application-name
                                        (tru "{0} is rate limiting requests from Metabase. Try again in a moment, and if it keeps happening, check the rate limits for your account." provider-name))
                                       (tru "The AI provider is rate limiting requests right now. Please try again in a moment."))}
           :auth        {:error-code "ai_provider_auth"
                         :message    (if admin?
                                       (metabot.u/apply-application-name
                                        (tru "{0} rejected the API key or credentials that Metabase sent. Check them in the AI settings." provider-name))
                                       (metabot.u/apply-application-name
                                        (tru "The AI provider rejected the credentials that Metabase sent. Please contact your administrator.")))}
           :unavailable {:error-code "ai_provider_unavailable"
                         :message    (if admin?
                                       (tru "{0} is having problems right now. Try again in a few minutes." provider-name)
                                       (tru "The AI provider is having problems right now. Please try again in a few minutes."))}))))))

(defn- streamed-error
  "The user-facing `{:message :error-code}` for an `error` object streamed after a 200, or nil.

  A context overflow gets [[context-full-error]], whatever the status. Other failures are classified with the
  [[streamed-status]], as [[provider-failure-kind]] does. OpenRouter sends every failure after its 200 inside the
  stream, with a typed `error.metadata.error_type` (https://openrouter.ai/docs/api_reference/errors-and-debugging)."
  [provider error]
  (if (context-overflow-object? error)
    (context-full-error)
    (provider-error provider (streamed-status error) error)))

(defn- classified-error-part
  "The streamed `:error` `part` with its `:error` reduced to what Metabot stores and shows: the [[streamed-error]], or
  else the provider's `:message` and any `:error-code` of Metabot's own. The other fields of the provider's error
  object can name an account or a project, so they do not go past this step.

  Has the [[provider-failure-kind]] as `:provider-failure`, except for a context overflow, which is the request's
  fault."
  [provider {:keys [error] :as part}]
  (let [kind (when-not (context-overflow-object? error)
               (provider-failure-kind nil error))]
    (cond-> (assoc part :error (or (streamed-error provider error)
                                   (select-keys error [:message :error-code])))
      kind (assoc :provider-failure kind))))

(defn- streamed-error-xf
  "Transducer that classifies each streamed `:error` part with [[classified-error-part]]."
  [provider]
  (map (fn [part]
         (if (= :error (:type part))
           (classified-error-part provider part)
           part))))

(defn missing-required-permission
  "Returns the metabot permission keyword that the current user is missing
  (the base `:permission/metabot` or `required-perm`), or nil when granted.
  The base `:permission/metabot` is always checked even when `required-perm`
  is nil — every LLM call must at minimum require metabot to be turned on.
  Shared by the throwing structured path and the error-part-emitting
  streaming path."
  [required-perm]
  (let [perms (or scope/*current-user-metabot-permissions*
                  (scope/resolve-user-permissions api/*current-user-id*))]
    (scope/missing-permission perms required-perm)))

(defn- check-permission!
  "Structured-path permission gate: throws `:metabot/permission-denied` ex-info
  on denial. Streaming path uses an error part instead — see [[call-llm]]."
  [required-perm]
  (when-let [missing (missing-required-permission required-perm)]
    (throw (ex-info "Permission denied"
                    {:type                :metabot/permission-denied
                     :required-permission missing}))))

(defn- error-reducible
  "Returns a reducible that emits a single `{:type :error ...}` part and stops.
  Used by [[call-llm]] for pre-flight failures (usage limit, permission denial)
  that the streaming consumer should surface inline rather than as throws."
  [message error-code]
  (reify clojure.lang.IReduceInit
    (reduce [_ rf init]
      (unreduced (rf init {:type :error :error {:message message :error-code error-code}})))))

(defn- warn-when-missing-required-permission
  "Every LLM call should declare which metabot permission gates it. Logs a warn
  pointing at the source/tag when the caller forgets, so we can find and fix
  them. Shared by [[call-llm]] and [[call-llm-structured-with-trace]]."
  [fn-name opts]
  (when-not (:required-permission opts)
    (log/warnf "%s invoked without :required-permission (source=%s tag=%s) — every LLM call should declare which metabot permission gates it."
               fn-name (pr-str (:source opts)) (pr-str (:tag opts)))))

(defn- warn-when-missing-request-id
  "Every LLM call should carry the `:request-id` of its agent loop: a message limit leaves that loop out of its count,
  so a call without one counts its own loop's earlier calls and can be blocked mid-turn. Logs a warn pointing at the
  source/tag when the caller forgets. Shared by [[call-llm]] and [[call-llm-structured-with-trace]]."
  [fn-name opts]
  (when-not (:request-id opts)
    (log/warnf "%s invoked without :request-id (source=%s tag=%s) — every LLM call should carry the id of its agent loop."
               fn-name (pr-str (:source opts)) (pr-str (:tag opts)))))

(defn llm-call-unavailable-reason
  "Single pre-flight gate for callers that want to *skip* an LLM call cleanly instead of
  attempting one and catching the failure it would throw. Bundles every check that decides
  whether a structured LLM call requiring `required-permission` can run right now. The first
  two are instance-level prerequisites the call paths assume are on; the usage/permission
  checks are the same ones (in the same order) that [[call-llm]] /
  [[call-llm-structured-with-trace]] enforce before opening the provider stream:

    :metabot-disabled  — Metabot (or AI features) is turned off
    :no-llm            — no provider API key is configured
    :usage-limit       — the instance / tenant / user is over its AI usage limit
                         (see [[metabase.metabot.usage/check-usage-limits!]])
    :permission-denied — the current user lacks the base `:permission/metabot` or
                         `required-permission`

  Returns nil when the call would be allowed. The instance-level switches need no user; the
  usage/permission checks resolve against the *current user*, so establish the intended
  binding (e.g. `request/with-current-user`) before calling."
  [required-permission]
  (cond
    (not (metabot.settings/metabot-enabled?))                 :metabot-disabled
    (not (metabot.settings/llm-metabot-configured?))          :no-llm
    (some? (usage/check-usage-limits!))                       :usage-limit
    (some? (missing-required-permission required-permission)) :permission-denied))

(defn llm-call-available?
  "Boolean convenience over [[llm-call-unavailable-reason]]: true when a structured LLM call
  requiring `required-permission` would be permitted for the current user right now (Metabot
  enabled, provider configured, under usage limits, and the user holds the needed permissions)."
  [required-permission]
  (nil? (llm-call-unavailable-reason required-permission)))

(defn call-llm
  "Call an LLM and stream processed parts.

  `provider-and-model` is a string like `anthropic/claude-haiku-4-5` or
  `openrouter/anthropic/claude-haiku-4.5`.  The first segment selects the
  provider adapter; the rest is the model name passed to the API.

  `parts` is a sequence of AISDK parts (`:text`, `:tool-input`, `:tool-output`)
  and user messages (`{:role :user, :content ...}`).  Each adapter converts
  these into its own wire format.

  `tracking-opts` is a map with analytics + gating context. Tracking fields:
  see [[report-token-usage-xf]]. Gating field:
    :required-permission - A `:permission/metabot-*` keyword the current user
                           must hold (as `:yes`) in addition to the base
                           `:permission/metabot`, which is always checked.
                           Omitting it still gets the base check, plus a
                           log/warn pointing at the caller's source/tag.

  `llm-opts` is an optional map of provider-facing call options — see
  [[parse-provider-model]]'s adapters for what each one honors. With `:tool-choice \"none\"` the tools are still
  declared, but no tool runs, even when a provider that ignores the field returns a call.

  Returns a reducible that, when consumed, traces the full LLM round-trip as an
  OTel span and retries transient errors with exponential backoff. Global usage
  limits and the permission gate are enforced before the stream opens; either
  one failing yields a reducible of a single `:error` part rather than throwing
  (`\"ai_usage_limit_reached\"` and `\"permission_denied\"` respectively)."
  ([provider-and-model system-msg parts tools tracking-opts]
   (call-llm provider-and-model system-msg parts tools tracking-opts nil))
  ([provider-and-model system-msg parts tools tracking-opts {:keys [tool-choice]}]
   (warn-when-missing-required-permission "call-llm" tracking-opts)
   (warn-when-missing-request-id "call-llm" tracking-opts)
   (or (when-let [limit-msg (usage/check-usage-limits! (:request-id tracking-opts))]
         (error-reducible limit-msg "ai_usage_limit_reached"))
       (when-let [missing (missing-required-permission (:required-permission tracking-opts))]
         (error-reducible (format "Permission denied: %s required" missing) "permission_denied"))
       (let [{:keys [provider stream-fn model credentials ai-proxy?]} (parse-provider-model provider-and-model)]
         (log/info "Calling LLM" {:provider    provider :model model :parts (count parts) :tools (count tools)
                                  :tool-choice tool-choice :ai-proxy? ai-proxy?})
         (let [tracking-opts  (assoc tracking-opts :model provider-and-model :provider provider
                                     :model-name model :ai-proxy? ai-proxy?)
               streaming-opts (cond-> {:model       model :input parts :tools (vals tools)
                                       :credentials credentials :ai-proxy? ai-proxy?
                                       :fast?       (metabot.settings/llm-fast-mode)}
                                system-msg                  (assoc :system system-msg)
                                (and (seq tools)
                                     tool-choice)           (assoc :tool_choice tool-choice)
                                (:session-id tracking-opts) (assoc :prompt-cache-key (:session-id tracking-opts)))
               make-source    (fn [call]
                                (eduction (comp (observe-provider-end-xf (:observed call))
                                                (core/tool-executor-xf (if (= "none" tool-choice) {} tools)
                                                                       {:llm-call-id (:id call)
                                                                        :message-id  (:message-id tracking-opts)})
                                                (core/lite-aisdk-xf)
                                                (core/stamp-tool-titles-xf tools)
                                                (report-aisdk-errors-xf tracking-opts)
                                                (observe-llm-call-xf (:observed call))
                                                (streamed-error-xf provider)
                                                (report-token-usage-xf tracking-opts (:observed call))
                                                (report-tool-usage-xf tracking-opts tools))
                                          (stream-fn streaming-opts)))]
           (reify clojure.lang.IReduceInit
             (reduce [_ rf init]
               (with-span :info {:name       :metabot.agent/call-llm
                                 :provider   provider
                                 :model      model
                                 :part-count (count parts)
                                 :tool-count (count tools)}
                 ;; `with-retries` re-runs its thunk on a retryable error, which re-opens the
                 ;; stream. That is safe only *before* any part has reached `rf`; once the consumer
                 ;; has seen output, replaying would duplicate it and re-execute tools. Gate retries
                 ;; on "nothing emitted yet" so a mid-stream failure surfaces instead of replaying.
                 (let [emitted? (volatile! false)
                       stopped? (volatile! false)
                       rf*      (fn
                                  ([acc]   (rf acc))
                                  ([acc x] (vreset! emitted? true)
                                           (u/prog1 (rf acc x)
                                             (when (reduced? <>)
                                               (vreset! stopped? true)))))]
                   (with-retries
                     tracking-opts
                     (fn [call]
                       (u/prog1 (reduce rf* init (make-source call))
                         ;; A consumer that stops reading, as the web chat does when its client goes away, ends
                         ;; the call before the provider did.
                         (when @stopped?
                           (vswap! (:observed call) assoc :consumer-stopped? true))))
                     (fn [_e] (not @emitted?))))))))))))

(defn- json-schema->malli
  "Malli equivalent of `json-schema`, for the JSON Schema subset [[core/LLMRequestOpts]] accepts as `:schema`."
  [{:keys [type properties required additionalProperties items minimum maximum]}]
  (let [schema (case type
                 "object"  (into [:map {:closed (false? additionalProperties)}]
                                 (for [[k v] properties]
                                   [(keyword k) {:optional (not-any? #{(name k)} required)} (json-schema->malli v)]))
                 "array"   [:sequential (if items (json-schema->malli items) :any)]
                 "string"  :string
                 "integer" :int
                 "number"  number?
                 "boolean" :boolean
                 :any)]
    (if (or minimum maximum)
      (cond-> [:and schema]
        minimum (conj [:>= minimum])
        maximum (conj [:<= maximum]))
      schema)))

(defn- structured-output-in-text
  "JSON matching `json-schema` in the text reply of a model that didn't call the structured-output tool.
  Tries the whole reply, then each fenced code block in it from the last one back. Nil when none of them matches.
  Keys below the top level are strings, as in a tool call's arguments ([[core/stringify-nested-keys]]).

  [[json-schema->malli]] reads only part of JSON Schema, so a caller that knows the full rule passes it as `valid?`,
  a predicate of the value in that form, which then replaces it."
  [parts json-schema valid?]
  (let [text   (str/join (keep #(when (= :text (:type %)) (:text %)) parts))
        schema (json-schema->malli json-schema)]
    (some (fn [candidate]
            (let [value (try (json/decode-document+kw candidate) (catch Exception _ nil))]
              (when (map? value)
                (let [stringified (core/stringify-nested-keys value)]
                  (when (if valid? (valid? stringified) (mr/validate schema value))
                    stringified)))))
          (cons text (reverse (map second (re-seq #"(?is)```(?:json)?\s*(.*?)```" text)))))))

(defn- incomplete-structured-output-error
  "The error for a structured call whose turn stopped early without a usable result.

  Two cases use it: the tool call was cut off, or the turn made no tool call and its text held no JSON that
  matches the schema.

  Reports `:error-code \"structured-output-incomplete\"` with `:finish-reason` and `:raw-finish-reason` in
  ex-data, so callers can tell it from a model that simply did not call the tool. It carries no `:status`
  and no cause, so [[retryable-error?]] is false — a replay would stop at the same ceiling."
  [parts reason]
  (ex-info "LLM stopped before completing its structured response"
           {:parts             parts
            :error-code        "structured-output-incomplete"
            :finish-reason     reason
            :raw-finish-reason (core/parts->raw-finish-reason parts)}))

(defn- no-structured-output-error
  "The error for a structured call with no tool call and no text JSON that matches the schema.

  When the turn stopped early, this is [[incomplete-structured-output-error]], so the caller sees why.
  Otherwise the model chose not to call the tool, and the error says so."
  [parts incomplete-reason]
  (if incomplete-reason
    (incomplete-structured-output-error parts incomplete-reason)
    (ex-info "LLM returned no tool call in structured response" {:parts parts})))

(defn call-llm-structured-unchecked
  "[[call-llm-structured-with-trace]] without its usage-limit and permission checks, for a caller that has run its own
  checks first, such as [[metabase.metabot.ai/call-llm!]].

  `opts` also takes `:max-attempts`, the attempt count for transient failures, `:fast?`, which asks for the
  provider's fast mode, `:deadline-nanos`, the `System/nanoTime` by which the call must finish: each request's
  timeouts are no longer than the time left, and no retry waits past it, and `:answer-valid?`, a predicate that JSON
  found in a text reply must pass in place of the JSON Schema check (see [[structured-output-in-text]])."
  [provider-and-model messages json-schema temperature max-tokens opts]
  (let [{:keys [provider stream-fn model credentials ai-proxy?]} (parse-provider-model provider-and-model)
        [system-msg input] (if (= "system" (some-> messages first :role name))
                             [(:content (first messages)) (vec (rest messages))]
                             [nil messages])
        _ (log/info "Calling LLM (structured-with-trace)" {:provider provider
                                                           :model     model
                                                           :msg-count (count input)
                                                           :ai-proxy? ai-proxy?})
        tracking-opts  (-> opts
                           (dissoc :required-permission :fast? :answer-valid?)
                           (assoc :model provider-and-model :provider provider :model-name model
                                  :ai-proxy? ai-proxy?))
        streaming-opts (cond-> {:model       model
                                :input       input
                                :schema      json-schema
                                :temperature temperature
                                :max-tokens  max-tokens
                                :credentials credentials
                                :ai-proxy?   ai-proxy?}
                         system-msg                  (assoc :system system-msg)
                         (:fast? opts)               (assoc :fast? true)
                         (contains? opts :cache?)    (assoc :cache? (:cache? opts))
                         (:session-id tracking-opts) (assoc :prompt-cache-key (:session-id tracking-opts))
                         (:deadline-nanos opts)      (assoc :deadline-nanos (:deadline-nanos opts)))]
    (with-span :info {:name      :metabot.agent/call-llm-structured
                      :model     model
                      :msg-count (count input)}
      (with-retries
        tracking-opts
        (fn [call]
          (let [parts    (into []
                               (comp (core/aisdk-xf)
                                     (report-aisdk-errors-xf tracking-opts)
                                     (observe-llm-call-xf (:observed call))
                                     (streamed-error-xf provider)
                                     (report-token-usage-xf tracking-opts (:observed call)))
                               (stream-fn streaming-opts))
                result   (some (fn [{:keys [type arguments]}]
                                 (when (= type :tool-input)
                                   arguments))
                               parts)
                error    (some (fn [{:keys [type error]}]
                                 (when (= type :error)
                                   error))
                               parts)
                unparsed (core/unparsed-arguments result)
                ;; Only `length` or `content-filter` can turn up here: `"tool-calls"` needs a `:finish`
                ;; part, which the agent loop emits and this single-shot path never runs.
                incomplete-reason (core/parts->incomplete-finish-reason parts)
                ;; Only malformed JSON can be a cut-off tool call. A non-object reply parsed in full.
                malformed?        (contains? unparsed :raw-arguments)]
            (cond
              ;; A tool call cut off mid-JSON is not a model emitting bad JSON — the turn ran out of
              ;; room — so report why it stopped. Only `length` reroutes this branch: a content filter
              ;; ends the turn without truncating the JSON it already sent.
              (and malformed? (= incomplete-reason "length"))
              (throw (incomplete-structured-output-error parts incomplete-reason))

              ;; The tool call's arguments were malformed JSON or valid JSON that isn't an object. Reject them
              ;; rather than handing the parse sentinel back to the caller as if it were a structured result.
              unparsed
              (throw (ex-info (if malformed?
                                "LLM returned malformed JSON in its structured tool call"
                                "LLM returned a JSON value that is not an object in its structured tool call")
                              (merge {:parts      parts
                                      :error-code "structured-output-invalid"}
                                     unparsed)))

              result
              {:result result :parts parts}

              ;; The provider failed mid-stream and emitted an `:error` part instead of throwing
              ;; (e.g. an OpenAI `response.failed`). Surface its message and code so callers/logs
              ;; see the real cause rather than a misleading "no tool call".
              error
              (throw (ex-info (or (:message error) "LLM stream returned an error")
                              {:parts parts :error error :error-code "llm-stream-error"}))

              ;; No tool call. Use JSON from the text when it matches the schema, also when the turn
              ;; stopped early: JSON that the model completed before the stop, in the whole reply or in
              ;; a fenced block, is usable.
              :else
              (if-let [output (structured-output-in-text parts json-schema (:answer-valid? opts))]
                (do (log/info "LLM answered in text instead of calling the structured-output tool"
                              {:provider          provider
                               :model             model
                               :tag               (:tag opts)
                               :finish-reason     incomplete-reason
                               :raw-finish-reason (core/parts->raw-finish-reason parts)})
                    {:result output :parts parts})
                (throw (no-structured-output-error parts incomplete-reason))))))))))

(defn call-llm-structured-with-trace
  "Like [[call-llm-structured]], but returns `{:result <map> :parts [<part>...]}`
  so callers can inspect everything the model emitted — any non-tool text, the
  structured tool call itself, and usage. Useful for debugging *why* the model
  produced what it did.

  Unlike [[call-llm]], the usage-limit and permission gates THROW here rather than
  yielding an `:error` part — `ex-info` with `:type :metabot/usage-limit-reached`
  or `:metabot/permission-denied`. Callers wanting to fall back silently must
  catch them.

  `opts` extends `tracking-opts` and may include:
    :required-permission  - A `:permission/metabot-*` keyword that the current
                            user must hold (as `:yes`) in addition to the base
                            `:permission/metabot`, which is always checked.

  A leading {:role \"system\" ...} message in `messages` is forwarded as the
  provider system prompt, keeping untrusted content in the user channel."
  [provider-and-model messages json-schema temperature max-tokens opts]
  (warn-when-missing-required-permission "call-llm-structured-with-trace" opts)
  (warn-when-missing-request-id "call-llm-structured-with-trace" opts)
  (when-let [limit-msg (usage/check-usage-limits! (:request-id opts))]
    (throw (ex-info limit-msg
                    {:type       :metabot/usage-limit-reached
                     :error-code "ai_usage_limit_reached"
                     :message    limit-msg})))
  (check-permission! (:required-permission opts))
  (call-llm-structured-unchecked provider-and-model messages json-schema temperature max-tokens opts))

(defn call-llm-structured
  "Make an LLM call that returns structured JSON output.

  Uses tool_choice to force the model to call a 'json' tool with the given schema,
  then collects the streamed response and extracts the parsed tool arguments.

  Retry and gating behavior is [[call-llm-structured-with-trace]]'s.

  Args:
    model         - Model identifier (e.g. \"openrouter/anthropic/claude-haiku-4.5\")
    messages      - Sequence of Chat Completions message maps
                    (e.g. [{:role \"user\" :content \"...\"}])
    json-schema   - JSON Schema map for the expected response shape
    temperature   - Sampling temperature
    max-tokens    - Maximum tokens in the response
    opts          - Tracking + gating options. See [[report-token-usage-xf]] for
                    tracking fields and [[call-llm-structured-with-trace]] for
                    `:required-permission`.

  Returns the parsed JSON map from the forced tool call. When the model answers
  in text instead, the JSON in that text is returned if it matches `json-schema`.
  This is also true after an early stop, but not when the stop truncated the JSON
  of a tool call. That case, and an early stop with no matching JSON, throw
  `structured-output-incomplete`.
  For access to the full streamed trace (non-tool text), see
  [[call-llm-structured-with-trace]]."
  [provider-and-model messages json-schema temperature max-tokens opts]
  (:result (call-llm-structured-with-trace
            provider-and-model messages json-schema temperature max-tokens opts)))
