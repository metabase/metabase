(ns metabase.metabot.self.azure
  "Microsoft Azure LLM provider adapter.

  Talks to the OpenAI- and Anthropic-compatible \"v1\" surfaces of a customer's Azure resource
  (`https://<resource>.services.ai.azure.com/{openai|anthropic}`, or the `*.openai.azure.com`
  equivalent), authenticating with `x-api-key: {llm-azure-api-key}` on the Anthropic route and
  `api-key: {llm-azure-api-key}` on the OpenAI routes:

    - `POST {base-url}/v1/messages`  — Anthropic Messages API, for `anthropic/*` models
    - `POST {base-url}/v1/responses` — OpenAI Responses API, for `openai/*` models

  Azure serves admin-named *deployments*, not a callable catalog, so the model string is
  `{family}/{deployment-name}`: the first segment selects the wire protocol and the rest is the
  deployment name sent as the body's `model`. These are the same protocols the direct
  Anthropic/OpenAI adapters speak, so this namespace reuses their request-body and chunks-xf fns,
  exactly like the Bedrock adapter. Only the v1 surfaces are supported (no classic
  deployment-scoped endpoints or Entra ID auth)."
  (:require
   [clojure.string :as str]
   [metabase.llm.provider :as llm.provider]
   [metabase.metabot.self.adapter :as adapter]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.self.core :as core]
   [metabase.metabot.self.openai :as openai]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(def ^:private anthropic-version "2023-06-01")

(def ^:private anthropic-messages-path
  "The Anthropic Messages API route, which takes the key in `x-api-key` instead of `api-key`."
  "/v1/messages")

;;; --------------------------------------------- API family dispatch -------------------------------------------

(defn- model-family
  "Which wire-protocol family serves `model`, by its explicit first segment: `:anthropic`, `:openai`, or nil."
  [model]
  (cond
    (str/starts-with? (str model) "anthropic/") :anthropic
    (str/starts-with? (str model) "openai/")    :openai))

(defn- model->family
  "Like [[model-family]], but throws for models outside the supported families."
  [model]
  (or (model-family model)
      (throw (ex-info (tru "Unsupported Azure model {0}. Only anthropic/* and openai/* models are supported." (pr-str model))
                      {:api-error   true
                       :error-code  :unsupported-model
                       ;; a deployment the admin typed, so this is a bad request rather than an outage
                       :status-code 400
                       :model       model}))))

(defn- model->deployment
  "The Azure deployment name carried by a `{family}/{deployment-name}` model string."
  [model]
  (second (str/split (str model) #"/" 2)))

(defn reasoning-model?
  "Whether the deployment behind a `{family}/{deployment}` model string streams reasoning.

  Deployment names are admin-chosen free text, so this is best-effort by name — and symmetric
  with the request body, which derives its thinking config from the same string. A deployment
  whose name resembles a reasoning model while serving a different one gets reasoning request
  fields the served model may reject; name deployments after the model they serve."
  [model]
  (case (model-family model)
    :anthropic (claude/reasoning-model? (model->deployment model))
    :openai    (openai/reasoning-model? (model->deployment model))
    nil        false))

(mu/defn streams-reasoning? :- :boolean
  "Registry capability. Azure answers from the deployment name, delegating to the family's adapter."
  [{:keys [model]} :- adapter/ResolvedRef]
  (reasoning-model? model))

(def ^:private model-context-windows
  "Input context windows for the models Azure sells, keyed by model id.
  GPT values are max input tokens (Microsoft's listed windows are input + output totals):
  https://learn.microsoft.com/en-us/azure/foundry/foundry-models/concepts/models-sold-directly-by-azure"
  {"claude-fable-5-1"  1000000
   "claude-fable-5"    1000000
   "claude-opus-5-6"   1000000
   "claude-opus-5-5"   1000000
   "claude-opus-5"     1000000
   "claude-opus-4-8"   1000000
   "claude-opus-4-7"   1000000
   "claude-opus-4-6"   1000000
   "claude-opus-4-5"    200000
   "claude-sonnet-5-6" 1000000
   "claude-sonnet-5-5" 1000000
   "claude-sonnet-5"   1000000
   "claude-sonnet-4-6" 1000000
   "claude-sonnet-4-5"  200000
   "claude-haiku-5-5"  1000000
   "claude-haiku-4-5"   200000
   "gpt-6.2-astra"      922000
   "gpt-6.2-sol"        922000
   "gpt-6-astra"        922000
   "gpt-5.6-sol"        922000
   "gpt-5.6-terra"      922000
   "gpt-5.6-luna"       922000
   "gpt-5.5"            922000
   "gpt-5.4-pro"        922000
   "gpt-5.4-mini"       272000
   "gpt-5.4-nano"       272000
   "gpt-5.4"            922000})

(mu/defn context-window-tokens :- [:maybe :int]
  "The input context window for a `{family}/{deployment}` model string. Deployment names
  default to the model id at deploy time, so the longest model id prefixing the deployment
  name decides (tolerating date/custom suffixes like `gpt-5.4-2026-03-05`); nil when the
  deployment name matches no known model."
  [model :- [:maybe :string]]
  (let [deployment (u/lower-case-en (str (model->deployment model)))]
    (some->> (keys model-context-windows)
             (filter #(str/starts-with? deployment %))
             seq
             (apply max-key count)
             model-context-windows)))

;;; ------------------------------------------------ HTTP plumbing ----------------------------------------------

(defn- missing-credentials-ex []
  (ex-info (tru "Azure credentials are not configured")
           {:api-error   true
            :error-code  :api-key-missing
            :status-code 403}))

(defn- ensure-credentials
  "Validate the credentials of the connection serving this request.
  Throws when the API key or base URL is missing."
  [credentials]
  (when-not (llm.provider/credentials-complete? "azure" credentials)
    (throw (missing-credentials-ex)))
  credentials)

(defn- azure-auth
  "Azure's `:auth`: validates the whole credential pair up front, then sends the key in the header the route
  documents, `x-api-key` for the Anthropic Messages API and `api-key` for the OpenAI-compatible routes."
  [{:keys [slug display-name]} {:keys [credentials ai-proxy? path]}]
  (let [{:keys [api-key base-url]} (ensure-credentials credentials)
        header                     (if (= anthropic-messages-path path) "x-api-key" "api-key")]
    (core/resolve-auth slug display-name {:url base-url :headers {header api-key}} ai-proxy?)))

(def ^:private provider
  (adapter/provider
   {:slug              "azure"
    :display-name      "Azure"
    :auth              azure-auth
    :error-fallback    #(tru "Azure API error (HTTP {0})" %)
    :errors            {401 #(tru "Azure rejected the API key for this resource")
                        403 #(tru "Azure API key lacks permission for this resource or deployment")
                        404 #(tru "Azure API endpoint or deployment was not found — check the base URL and deployment name")
                        429 #(tru "Azure has rate limited us")
                        500 #(tru "Azure is not working but not saying why")}}))

;;; ---------------------------------------------- Connect validation -------------------------------------------

(defn- validate-openai-surface!
  "Round-trip the `/openai` surface: `GET /v1/models` succeeds (with the regional catalog,
  which we discard) iff the key and base URL reach an authenticated OpenAI-compatible surface."
  [credentials ai-proxy?]
  (adapter/request! provider {:method      :get
                              :path        "/v1/models"
                              :as          :json
                              :credentials credentials
                              :ai-proxy?   ai-proxy?}))

(defn- validate-anthropic-surface!
  "Round-trip the `/anthropic` surface, which exposes no GET routes (they 404 with
  `api_not_supported` even when authenticated). `POST /v1/messages` with an empty body
  returns 400 `no_model_name` from the messages route itself — auth is checked before
  routing (bad keys 401, wrong paths 404) — so a 400 proves surface + auth without
  invoking a model."
  [credentials ai-proxy?]
  (try
    (adapter/request! provider {:method      :post
                                :path        anthropic-messages-path
                                :body        "{}"
                                :headers     {"anthropic-version" anthropic-version}
                                :credentials credentials
                                :ai-proxy?   ai-proxy?})
    (catch Exception e
      (when-not (= 400 (:status (ex-data e)))
        (throw e)))))

(mu/defn list-models :- adapter/ModelListing
  "Validate Azure credentials with a model-free round trip and return an empty model list.

  There is never a dropdown to populate (Azure's listing returns the regional catalog, not the
  customer's deployments — deployment names are free text), so the round trip only proves the
  credentials reach an authenticated surface of the right family (see [[validate-openai-surface!]]
  and [[validate-anthropic-surface!]]); deployment existence is not validated and first fails at
  chat time with `DeploymentNotFound`.

  Opts: `:credentials` (`{:api-key ... :base-url ...}`), `:model` (the `{family}/{deployment}`
  string selecting which surface family to validate) and `:ai-proxy?`, which is not supported for
  Azure and throws when true.

  With no model there is no family to pick a surface for, so the round trip is skipped. The caller
  supplies one: `metabase.llm.api.provider` resolves it from the connection's own `:model-fields`, and
  falls back to what `llm-metabot-provider` names for *that* connection."
  ([] (list-models {}))
  ([{:keys [credentials model ai-proxy?]} :- adapter/ListOpts]
   (adapter/reject-ai-proxy! provider ai-proxy?)
   (when-let [model (not-empty model)]
     (try
       (case (model->family model)
         :anthropic (validate-anthropic-surface! credentials ai-proxy?)
         :openai    (validate-openai-surface! credentials ai-proxy?))
       (catch Exception e
         (adapter/rethrow! provider e))))
   {:models []}))

;;; --------------------------------------------------- Streaming -----------------------------------------------

(mu/defn azure-raw
  "Perform a streaming request to an Azure-hosted model deployment.
  Opts map takes `:credentials` (`{:api-key ... :base-url ...}`) from the connection serving this request, and
  throws when they are missing. `:ai-proxy?` is not supported for Azure and throws when true."
  [{:keys [model] :as opts} :- core/LLMRequestOpts]
  (let [family (model->family model)
        ;; the body names the Azure deployment; the span keeps the `{family}/{deployment}` model it was called with
        deployed (assoc opts :model (model->deployment model) :fast? false)
        {:keys [path headers req]}
        (case family
          :anthropic {:path    anthropic-messages-path
                      :headers {"anthropic-version" anthropic-version}
                      :req     (claude/claude-request-body deployed)}
          :openai    {:path "/v1/responses"
                      :req  (openai/openai-request-body deployed)})]
    (adapter/stream! provider opts
                     {:path       path
                      :body       req
                      :headers    headers
                      :span-attrs {:family (name family)}})))

(defn- model->aisdk-chunks-xf
  "The SSE->AISDK translating transducer for an Azure model string.
  Claude's for `anthropic/*` models, OpenAI's for `openai/*` models."
  [model]
  (case (model->family model)
    :anthropic (claude/claude->aisdk-chunks-xf)
    :openai    (openai/openai->aisdk-chunks-xf)))

(defn azure
  "Call an Azure-hosted model deployment, return AISDK stream."
  [& [{:keys [model]} :as args]]
  (let [raw (apply azure-raw args)]
    (eduction (model->aisdk-chunks-xf model) raw)))
