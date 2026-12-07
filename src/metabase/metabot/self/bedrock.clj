(ns metabase.metabot.self.bedrock
  "Amazon Bedrock LLM provider adapter.

  Talks to the Bedrock \"mantle\" endpoint (`https://bedrock-mantle.{region}.api.aws`), which
  exposes vendor-compatible API surfaces for models hosted on Bedrock:

    - `GET  /v1/models`              — OpenAI-style catalog of every mantle model
    - `POST /anthropic/v1/messages`  — Anthropic Messages API, for `anthropic.*` models
    - `POST /openai/v1/responses`    — OpenAI Responses API, for `openai.*` models

  Because these are the same wire protocols the direct Anthropic/OpenAI adapters speak, this
  namespace reuses [[claude/claude-request-body]] + [[claude/claude->aisdk-chunks-xf]] and
  [[openai/openai-request-body]] + [[openai/openai->aisdk-chunks-xf]]; the vendor prefix on the
  model id (e.g. `anthropic.claude-haiku-4-5`, `openai.gpt-5.5`) selects the API family.

  Claude inference profiles, ARNs and versioned model IDs, none of which mantle serves, go to
  `bedrock-runtime`'s `InvokeModelWithResponseStream` with the same Anthropic Messages body instead (see
  [[runtime-model?]]).

  Requests are authenticated with AWS Signature Version 4 computed from the connection's access key pair, or, on a
  self-hosted Metabase with no pair configured, from the AWS SDK default credentials chain (IRSA, EKS Pod Identity,
  instance profile). Metabase Cloud always requires the pair:
  https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_sigv-create-signed-request.html"
  (:require
   [clojure.string :as str]
   [metabase.llm.provider :as llm.provider]
   [metabase.llm.settings :as llm]
   [metabase.metabot.self.adapter :as adapter]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.self.core :as core]
   [metabase.metabot.self.openai :as openai]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [ring.util.codec :as codec])
  (:import
   (java.io InputStream)
   (java.net URI)
   (java.util.function Consumer)
   (software.amazon.awssdk.auth.credentials DefaultCredentialsProvider)
   (software.amazon.awssdk.core.exception SdkClientException SdkException)
   (software.amazon.awssdk.http ContentStreamProvider SdkHttpMethod SdkHttpRequest SdkHttpRequest$Builder)
   (software.amazon.awssdk.http.auth.aws.signer AwsV4HttpSigner)
   (software.amazon.awssdk.http.auth.spi.signer SignRequest$Builder SignedRequest)
   (software.amazon.awssdk.identity.spi AwsCredentialsIdentity AwsSessionCredentialsIdentity)
   (software.amazon.eventstream HeaderValue Message MessageDecoder)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------ AWS Signature Version 4 ------------------------------------------

(defn- chain-empty-ex
  "The chain ran out of providers. `AwsCredentialsProviderChain` catches what each provider throws and reports them
  together once none is left, so an unconfigured process and a broken IRSA trust policy both arrive here. The AWS
  text names roles and endpoints, so it goes to the log and the admin gets pointed at it."
  [cause]
  (log/warnf "AWS Bedrock default credentials chain resolved nothing: %s" (ex-message cause))
  (ex-info (tru "AWS Bedrock got no credentials from the AWS default credentials chain. See the Metabase logs for what each provider reported.")
           {:api-error   true
            :error-code  :api-key-missing
            :status-code 403}
           cause))

(defn- chain-failed-ex
  "A provider that resolved before threw on its own rather than being folded into the chain's report: an STS
  rejection refreshing a web identity, a throttled container-credentials refresh."
  [cause]
  (log/warnf "AWS Bedrock default credentials chain failed: %s" (ex-message cause))
  (ex-info (tru "AWS Bedrock could not refresh its AWS credentials. See the Metabase logs for what AWS reported.")
           {:api-error   true
            :error-code  :credentials-unavailable
            :status-code 403}
           cause))

(defonce ^:private default-credentials-provider
  (delay (.build (DefaultCredentialsProvider/builder))))

(defn- chain-credentials
  "Credentials resolved from the AWS SDK default provider chain
  (https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/credentials-chain.html). The chain is built
  once and caches what it resolves, so short-lived role credentials rotate without a restart."
  ^AwsCredentialsIdentity []
  (.resolveCredentials ^DefaultCredentialsProvider @default-credentials-provider))

(defn- aws-identity
  "The AWS credentials identity to sign with: the connection's access key pair, carrying the session token when one
  is present, or, on a self-hosted Metabase with no pair configured, whatever the default credentials chain
  resolves."
  ^AwsCredentialsIdentity [{:keys [access-key-id secret-access-key session-token]}]
  (cond
    (not (and access-key-id secret-access-key))
    (try
      (chain-credentials)
      (catch SdkClientException e
        (throw (chain-empty-ex e)))
      (catch SdkException e
        (throw (chain-failed-ex e))))

    session-token
    (AwsSessionCredentialsIdentity/create access-key-id secret-access-key session-token)

    :else
    (AwsCredentialsIdentity/create access-key-id secret-access-key)))

(defn- unsigned-request
  "The bare `SdkHttpRequest` (method, URL, content-type) the signer signs over. Host is derived from `url`."
  ^SdkHttpRequest [{:keys [method url content-type]}]
  (let [^SdkHttpRequest$Builder b (-> (SdkHttpRequest/builder)
                                      (.method (SdkHttpMethod/fromValue (u/upper-case-en (name method))))
                                      (.uri (URI/create url)))]
    (when content-type
      (.putHeader b "Content-Type" ^String content-type))
    (.build b)))

(defn- signed-headers
  "AWS SigV4 request headers for a Bedrock request, computed by the AWS SDK's [[AwsV4HttpSigner]].

  Returns a `{header-name header-value}` map carrying `Host`, `X-Amz-Date`, `Authorization`,
  `x-amz-content-sha256`, plus `Content-Type` and `X-Amz-Security-Token` when applicable. Additional
  *unsigned* headers (e.g. `anthropic-version`) may be added to the outgoing request freely."
  [{:keys [region body] :as creds}]
  (let [request               (unsigned-request creds)
        payload               (some-> body ContentStreamProvider/fromUtf8String)
        ^SignedRequest signed (.sign (AwsV4HttpSigner/create)
                                     (reify Consumer
                                       (accept [_ b]
                                         (let [^SignRequest$Builder b b]
                                           (.identity b (aws-identity creds))
                                           (.request b request)
                                           (when payload
                                             (.payload b payload))
                                           (.putProperty b AwsV4HttpSigner/SERVICE_SIGNING_NAME "bedrock")
                                           (.putProperty b AwsV4HttpSigner/REGION_NAME region)))))
        ^SdkHttpRequest req   (.request signed)]
    (into {}
          (map (fn [[k vs]] [k (first vs)]))
          (.headers req))))

;;; ------------------------------------------------ HTTP plumbing ----------------------------------------------

(defn- invalid-region-ex [region]
  (ex-info (tru "Invalid AWS Bedrock region {0}" (pr-str region))
           {:api-error   true
            :error-code  :invalid-region
            :status-code 400}))

(defn- validate-region
  "Throw if region is not a known AWS region.

  The region becomes a host label in the mantle URL, so anything outside the AWS SDK's known region set is rejected
  before it can be spliced in. The [[llm/llm-bedrock-region]] setter rejects bad values at write time, but we also
  want to validate caller-provided args."
  [region]
  (when-not (contains? llm/known-aws-regions region)
    (throw (invalid-region-ex region)))
  region)

(defn- token-without-pair-ex []
  (ex-info (tru "AWS Bedrock cannot use a session token without its access key pair")
           {:api-error   true
            :error-code  :api-key-missing
            :status-code 403}))

(defn- hosted-keyless-ex []
  (ex-info (tru "AWS Bedrock on Metabase Cloud requires an access key pair")
           {:api-error   true
            :error-code  :api-key-missing
            :status-code 403}))

(defn- incomplete-credentials-ex []
  (ex-info (tru "AWS Bedrock needs both an access key ID and a secret access key, or neither to use the default credentials chain")
           {:api-error   true
            :error-code  :api-key-missing
            :status-code 403}))

(defn- ensure-credentials
  "Validate the credentials of the connection serving this request.
  Self-hosted, no access key pair at all is fine, signing falls back to the AWS default credentials chain; on a
  hosted deployment, or one whose license cannot be checked, the chain would resolve the operator's own identity,
  so the pair is required. Half a pair throws, as does a session token without the pair and an unknown region; the
  region defaults to us-east-1."
  [credentials]
  (let [key-id (u/trimmed-string (:access-key-id credentials))
        secret (u/trimmed-string (:secret-access-key credentials))
        token  (u/trimmed-string (:session-token credentials))]
    (when (not= (some? key-id) (some? secret))
      (throw (incomplete-credentials-ex)))
    (when (and token (not key-id))
      (throw (token-without-pair-ex)))
    (when (and (not key-id) (llm.provider/hosted?))
      (throw (hosted-keyless-ex)))
    (-> credentials
        (u/assoc-dissoc :access-key-id key-id)
        (u/assoc-dissoc :secret-access-key secret)
        (u/assoc-dissoc :session-token token)
        (update :region #(validate-region (or (not-empty %) "us-east-1"))))))

(defn- bedrock-auth
  "Bedrock's `:auth`. Alone among the providers it authenticates per request rather than per connection:
  SigV4 signs over the method, the full URL and the body, so those arrive with the request rather than
  being fixed by the descriptor. The signed headers travel as the request's auth headers; extra unsigned
  headers (e.g. `anthropic-version`) can still be added freely alongside them.

  `base-url-format` puts the region into the endpoint's base URL. `ai-proxy?` is accepted for parity with the
  other adapters but is not supported."
  [base-url-format {:keys [slug display-name]} {:keys [credentials ai-proxy? method path body]}]
  (let [{:keys [region] :as creds} (ensure-credentials credentials)
        base-url     (format base-url-format region)
        content-type (when body "application/json")
        sig-headers  (signed-headers (merge creds {:method       method
                                                   :url          (str base-url path)
                                                   :body         body
                                                   :content-type content-type}))]
    (core/resolve-auth slug display-name
                       {:url base-url :headers sig-headers}
                       ai-proxy?)))

(def ^:private provider
  (adapter/provider
   {:slug              "bedrock"
    :auth              (partial bedrock-auth "https://bedrock-mantle.%s.api.aws")
    :display-name      "AWS Bedrock"
    :error-fallback    #(tru "AWS Bedrock API error (HTTP {0})" %)
    :errors            {401 #(tru "AWS Bedrock rejected our credentials or request signature")
                        403 #(tru "AWS Bedrock credentials lack permission for this model or action")
                        404 #(tru "AWS Bedrock model or endpoint is unavailable in the configured region")
                        429 #(tru "AWS Bedrock has rate limited us")
                        500 #(tru "AWS Bedrock is not working but not saying why")}}))

(def ^:private runtime-provider
  (assoc provider :auth (partial bedrock-auth "https://bedrock-runtime.%s.amazonaws.com")))

;;; ------------------------------------------------ bedrock-runtime ---------------------------------------------

(defn- runtime-model?
  "Whether `model` names a Claude model the way only `bedrock-runtime` serves it: an inference profile ID like
  `eu.anthropic.claude-sonnet-4-6`, an ARN, or a versioned model ID like `anthropic.claude-haiku-4-5-20251001-v1:0`.
  A bare `anthropic.*` or `openai.*` ID is a mantle catalog ID."
  [model]
  (boolean (re-find #"^arn:|^[a-z-]+\.anthropic\.|^anthropic\..*-v\d+(:\d+)?$" (str model))))

(defn- runtime-base-model
  "The `anthropic.claude-*` ID of the model a runtime `model` invokes, which is what the Claude adapter reads a model's
  capabilities from: `anthropic.claude-haiku-4-5-20251001` for `global.anthropic.claude-haiku-4-5-20251001-v1:0`.
  An ARN that doesn't name its model, like an application inference profile's, gives its own resource ID."
  [model]
  (-> model
      (str/replace #"^arn:.*/" "")
      (str/replace #"^[a-z-]+\.(?=anthropic\.)" "")
      (str/replace #"-v\d+(:\d+)?$" "")))

(def ^:private runtime-anthropic-version "bedrock-2023-05-31")

(defn- runtime-path
  [model]
  (str "/model/" (codec/url-encode model) "/invoke-with-response-stream"))

(defn- ->runtime-anthropic-body
  "Adapt a canonical Anthropic Messages request body for `InvokeModelWithResponseStream`: the model goes in the URL
  and the API version in the body, and there is no `stream` flag.

  The top-level `cache_control` moves to the last message, as in [[->mantle-anthropic-body]]."
  [body]
  (-> body
      claude/move-cache-control-to-last-block
      (dissoc :model :stream)
      (assoc :anthropic_version runtime-anthropic-version)))

(defn- header-string
  [^Message message header]
  (when-let [^HeaderValue value (.get (.getHeaders message) header)]
    (.getString value)))

(defn- runtime-event
  "The Anthropic streaming event one `InvokeModelWithResponseStream` message carries. A chunk carries it as base64
  JSON; an exception becomes Anthropic's `error` event, which the Claude translation reports like any other."
  [^Message message]
  (let [payload (json/decode+kw (u/bytes-to-string (.getPayload message)))]
    (if (= "chunk" (header-string message ":event-type"))
      (json/decode+kw (u/decode-base64 (:bytes payload)))
      {:type  "error"
       :error {:type    (header-string message ":exception-type")
               :message (:message payload)}})))

(defn- runtime-events
  "A reducible over the Anthropic streaming events in an `InvokeModelWithResponseStream` response `body`, which
  comes framed as an AWS event stream rather than SSE."
  [^InputStream body]
  (reify clojure.lang.IReduceInit
    (reduce [_ rf init]
      (with-open [in body]
        (let [decoder (MessageDecoder.)
              buf     (byte-array 8192)]
          (loop [acc init, messages ()]
            (cond
              (reduced? acc) @acc
              (seq messages) (recur (rf acc (runtime-event (first messages))) (rest messages))
              :else          (let [n (.read in buf)]
                               (if (neg? n)
                                 acc
                                 (do (.feed decoder buf 0 n)
                                     (recur acc (.getDecodedMessages decoder))))))))))))

(defn- check-runtime-model!
  "Generate one token with `model` on `bedrock-runtime`, which has no catalog to check a model against.
  Throws unless the model finishes its response."
  [{:keys [model] :as opts}]
  (let [chunks (into [] (claude/claude->aisdk-chunks-xf)
                     (adapter/stream! runtime-provider (select-keys opts [:model :credentials :ai-proxy?])
                                      {:path        (runtime-path model)
                                       :body        {:anthropic_version runtime-anthropic-version
                                                     :max_tokens        1
                                                     :messages          [{:role "user" :content "Hi"}]}
                                       :read-stream runtime-events}))]
    (when-let [error (or (some :errorText chunks)
                         (when-not (some :finish-reason chunks)
                           (tru "AWS Bedrock returned an incomplete response from {0}" (pr-str model))))]
      (throw (ex-info error {:api-error true :status-code 400})))))

;;; ------------------------------------------------ Model listing ----------------------------------------------

(def supported-models
  "Bedrock models offered in the Metabot model picker, keyed by model id.
  `list-models` returns the intersection of this map with the mantle `/v1/models` catalog.
  Excludes `openai.gpt-oss*`, which are not invokable through the mantle `/openai/v1` routes.
  Context windows are from the per-model cards at https://docs.aws.amazon.com/bedrock/latest/userguide/model-cards.html"
  {"anthropic.claude-fable-5-1"  {:display-name "Claude Fable 5.1"      :context-window 1000000}
   "anthropic.claude-fable-5"    {:display-name "Claude Fable 5"        :context-window 1000000}
   "anthropic.claude-opus-5-5"   {:display-name "Claude Opus 5.5"       :context-window 1000000}
   "anthropic.claude-opus-5"     {:display-name "Claude Opus 5"         :context-window 1000000}
   "anthropic.claude-opus-4-8"   {:display-name "Claude Opus 4.8"       :context-window 1000000}
   "anthropic.claude-opus-4-7"   {:display-name "Claude Opus 4.7"       :context-window 1000000}
   "anthropic.claude-sonnet-5-5" {:display-name "Claude Sonnet 5.5"     :context-window 1000000}
   "anthropic.claude-sonnet-5"   {:display-name "Claude Sonnet 5"       :context-window 1000000}
   "anthropic.claude-haiku-5-5"  {:display-name "Claude Haiku 5.5"      :context-window 1000000}
   "anthropic.claude-haiku-4-5"  {:display-name "Claude Haiku 4.5"      :context-window 200000}
   ;; The GPT-6 family's input window is its 1,050,000 token context minus up to 128,000 output tokens, per the AWS
   ;; model cards, e.g. https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-openai-gpt-6-2-sol.html
   "openai.gpt-6-astra"          {:display-name "GPT-6 Astra"           :context-window 922000}
   "openai.gpt-6.2-astra"        {:display-name "GPT-6.2 Astra"         :context-window 922000}
   "openai.gpt-6.2-sol"          {:display-name "GPT-6.2 Sol"           :context-window 922000}
   "openai.gpt-5.4"              {:display-name "GPT-5.4"               :context-window 272000}
   "openai.gpt-5.4-2026-03-05"   {:display-name "GPT-5.4 (2026-03-05)"  :context-window 272000}
   "openai.gpt-5.5"              {:display-name "GPT-5.5"               :context-window 272000}
   "openai.gpt-5.5-2026-04-23"   {:display-name "GPT-5.5 (2026-04-23)"  :context-window 272000}})

(mu/defn context-window-tokens :- [:maybe :int]
  "The input context window for `model`, or nil when it isn't one we know."
  [model :- [:maybe :string]]
  (if (runtime-model? model)
    (claude/context-window-tokens (runtime-base-model model))
    (get-in supported-models [model :context-window])))

(defn- available-model?
  "Whether a `/v1/models` catalog entry is available.
  The AWS catalog lists models the account cannot invoke with `:status \"unavailable\"`, e.g. claude-fable-5 when the
  account's data retention mode doesn't satisfy the model's `:data_retention` requirement."
  [{:keys [status]}]
  (= status "available"))

(mu/defn list-models :- adapter/ModelListing
  "List the Bedrock models supported by this adapter (see [[supported-models]]).
  The opts map supports `:credentials`, a map of `:access-key-id`, `:secret-access-key`, `:region`, and (for
  temporary credentials) `:session-token`, plus `:ai-proxy?`, which is not supported for Bedrock and throws when
  true. On a self-hosted Metabase with no access key pair, requests are signed with whatever the AWS default
  credentials chain resolves; Metabase Cloud requires the pair.

  A `:model` only `bedrock-runtime` serves is not in that catalog, so nothing is listed for it, and with `:probe?`
  it is checked by generating a token with it."
  ([] (list-models {}))
  ([{:keys [model probe? ai-proxy?] :as opts} :- adapter/ListOpts]
   (if (runtime-model? model)
     (do (adapter/reject-ai-proxy! provider ai-proxy?)
         (when probe?
           (check-runtime-model! opts))
         {:models []})
     (adapter/model-listing supported-models
                            (filter available-model? (adapter/fetch-catalog provider opts "/v1/models"))))))

;;; --------------------------------------------- API family dispatch -------------------------------------------

(def ^:private default-model "anthropic.claude-opus-4-8")

(def ^:private anthropic-version "2023-06-01")

(defn- model-family
  "Which API serves `model`: mantle's `:anthropic` or `:openai` family by vendor prefix, `:runtime` for a Claude
  model only `bedrock-runtime` serves, or nil."
  [model]
  (cond
    (runtime-model? model)                      :runtime
    (str/starts-with? (str model) "anthropic.") :anthropic
    (str/starts-with? (str model) "openai.")    :openai))

(defn- model->family
  "Like [[model-family]], but throws for models outside the supported families."
  [model]
  (or (model-family model)
      (throw (ex-info (tru "Unsupported Bedrock model {0}. Only anthropic.* and openai.* models are supported." model)
                      {:api-error  true
                       :error-code :unsupported-model
                       :model      model}))))

(defn reasoning-model?
  "Whether `model` streams renderable reasoning back to us.

  False (rather than [[model->family]]'s throw) outside the supported families:
  the settings capability gate asks about whatever model is selected."
  [model]
  (case (model-family model)
    :anthropic (claude/reasoning-model? model)
    :runtime   (claude/reasoning-model? (runtime-base-model model))
    :openai    (openai/reasoning-model? model)
    nil        false))

(mu/defn streams-reasoning? :- :boolean
  "Registry capability. Bedrock answers from the model id, delegating to the family's adapter."
  [{:keys [model]} :- adapter/ResolvedRef]
  (reasoning-model? model))

(defn ->mantle-anthropic-body
  "Adapt a canonical Anthropic Messages request body for the mantle endpoint.

  The top-level `cache_control`, which caches the message history, moves to the last message (see
  [[claude/move-cache-control-to-last-block]]). Content-block-level markers are left alone."
  [body]
  ;; Not every Claude model on Bedrock accepts the top-level key. Anthropic says that `bedrock-runtime` returns a 400
  ;; for it (https://platform.claude.com/docs/en/build-with-claude/prompt-caching). AWS lists the Claude models that
  ;; accept it, and says the others return a `ValidationException`
  ;; (https://docs.aws.amazon.com/bedrock/latest/userguide/prompt-caching.html). Both pages document a block-level
  ;; marker for every Claude model.
  (claude/move-cache-control-to-last-block body))

(defn ->mantle-openai-body
  "Adapt a canonical OpenAI Responses request body for the mantle endpoint.

  A body without `max_output_tokens` gets [[core/chat-max-output-tokens]]."
  [body]
  ;; Unlike OpenAI direct, an unset cap costs quota here: mantle's quota check counts "the value of `max_tokens` (or
  ;; the model-specific maximum if `max_tokens` is not set)"
  ;; (https://docs.aws.amazon.com/bedrock/latest/userguide/quotas-mantle.html).
  (update body :max_output_tokens #(or % core/chat-max-output-tokens)))

(mu/defn bedrock-raw
  "Perform a streaming request to Bedrock: the mantle endpoint for a mantle catalog ID, `bedrock-runtime` for a
  Claude model only it serves (see [[runtime-model?]]).
  Opts map takes `:credentials` from the connection serving this request: `:access-key-id`, `:secret-access-key`,
  `:region`, and (for temporary credentials) `:session-token`. On a self-hosted Metabase with no access key pair,
  requests are signed with whatever the AWS default credentials chain resolves; Metabase Cloud requires the pair.
  `:ai-proxy?` is not supported for Bedrock and throws when true."
  [{:keys [model] :as opts
    :or   {model default-model}} :- core/LLMRequestOpts]
  (let [opts   (assoc opts :model model :fast? false)
        family (model->family model)
        {:keys [path headers req read-stream]}
        (case family
          :anthropic {:path    "/anthropic/v1/messages"
                      :headers {"anthropic-version" anthropic-version}
                      :req     (->mantle-anthropic-body (claude/claude-request-body opts))}
          :runtime   {:path        (runtime-path model)
                      :req         (->runtime-anthropic-body
                                    (claude/claude-request-body (assoc opts :model (runtime-base-model model))))
                      :read-stream runtime-events}
          :openai    {:path    "/openai/v1/responses"
                      :req     (->mantle-openai-body (openai/openai-request-body opts))})]
    (adapter/stream! (if (= :runtime family) runtime-provider provider) opts
                     {:path        path
                      :body        req
                      :headers     headers
                      :read-stream read-stream
                      :span-attrs  {:family (name family)}})))

(defn- model->aisdk-chunks-xf
  "The SSE->AISDK translating transducer for a Bedrock model id.
  Claude's for Claude models, OpenAI's for `openai.*` models."
  [model]
  (case (model->family model)
    (:anthropic :runtime) (claude/claude->aisdk-chunks-xf)
    :openai               (openai/openai->aisdk-chunks-xf)))

(defn bedrock
  "Call AWS Bedrock, return AISDK stream."
  [& [{:keys [model] :or {model default-model}} :as args]]
  (let [raw (apply bedrock-raw args)]
    (eduction (model->aisdk-chunks-xf model) raw)))
