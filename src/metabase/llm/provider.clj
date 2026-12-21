(ns metabase.llm.provider
  "LLM provider types and provider connections.

  A *provider type* describes a kind of LLM connection: its label, the credential fields it needs, and its default
  model. The registry below is pure data, so adding a provider type does not mean editing a `case` in every
  namespace that touches credentials, and the admin UI can render a connection form without knowing the type.

  A *connection* is one configured instance of a provider type. Connections live in the [[llm-providers]] setting as
  a list of maps, so an instance can hold several connections of the same type with different credentials:

    {:key \"anthropic-eval\" :type \"anthropic\" :name \"Anthropic (evals)\" :config {:api-key \"sk-ant-...\"}}

  `:key` is a URL-safe slug that identifies the connection. It is what the first segment of a
  `llm-metabot-provider` string refers to, and it defaults to the provider type, so a single-connection instance
  reads exactly as it did when there was one connection per type.

  A *model reference* is the `connection-key/model` string stored in `llm-metabot-provider` and friends;
  [[resolve-model-ref]] turns one into the provider type, model, and credentials an adapter needs."
  (:require
   [clojure.string :as str]
   [metabase.llm.provider.settings :as llm.provider.settings]
   [metabase.premium-features.core :as premium-features]
   [metabase.request.current :as request.current]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Provider types ------------------------------------------------

(defn- strip-trailing-slashes
  "Trim whitespace and trailing slashes from an admin-entered base URL, so joining it with a `/path` cannot produce
  a double slash. The URL is otherwise passed through as entered."
  [value]
  (str/replace (str/trim value) #"/+$" ""))

(def ^:private aws-region-options
  (mapv (fn [region] {:value region :label region})
        (sort llm.provider.settings/known-aws-regions)))

(def ^:private provider-type-registry
  "Every provider type Metabase can connect to, in the order the admin UI offers them.

  `:fields` describes the credential inputs for a connection's `:config` map. A `:password` field is treated as
  secret everywhere: it is masked on the way out of the API and preserved when a client echoes the mask back."
  [{:type          "anthropic"
    :label         (deferred-tru "Anthropic")
    :default-model "claude-sonnet-4-6"
    :mini-model    "claude-haiku-4-5-20251001"
    :fields        [{:key         :api-key
                     :label       (deferred-tru "API key")
                     :type        :password
                     :required?   true
                     :placeholder "sk-ant-api03-..."
                     :prefix      "sk-ant-"
                     :docs-url    "https://platform.claude.com/settings/keys"}
                    {:key       :base-url
                     :normalize strip-trailing-slashes
                     :validate  llm.provider.settings/llm-url-problem
                     :label     (deferred-tru "API base URL")
                     :type      :text
                     :advanced? true
                     :default   "https://api.anthropic.com"}]}
   {:type          "openai"
    :label         (deferred-tru "OpenAI")
    :default-model "gpt-5.4"
    :mini-model    "gpt-5.4-mini"
    :fields        [{:key         :api-key
                     :label       (deferred-tru "API key")
                     :type        :password
                     :required?   true
                     :placeholder "sk-proj-..."
                     :prefix      "sk-"
                     :prefix-help (deferred-tru "For another server that implements OpenAI''s API, add an OpenAI-compatible API provider instead.")
                     :docs-url    "https://platform.openai.com/api-keys"}
                    {:key       :base-url
                     :normalize strip-trailing-slashes
                     :validate  llm.provider.settings/llm-url-problem
                     :label     (deferred-tru "API base URL")
                     :type      :text
                     :advanced? true
                     :default   "https://api.openai.com"}]}
   {:type          "openrouter"
    :label         (deferred-tru "OpenRouter")
    :default-model "anthropic/claude-sonnet-4.6"
    :mini-model    "anthropic/claude-haiku-4.5"
    ;; Ids of retired models, each mapped to the model that now serves it. OpenRouter lists only the dated
    ;; `qwen/qwen3.8-max-0902` (https://openrouter.ai/api/v1/models). Saved selections may still name a retired id,
    ;; and they read as the successor. Treat an entry as permanent: nothing rewrites a value pinned by an environment
    ;; variable, and a stored value converges only when the setting is next written.
    :retired-models {"qwen/qwen3.8-max" "qwen/qwen3.8-max-0902"}
    :fields        [{:key         :api-key
                     :label       (deferred-tru "API key")
                     :type        :password
                     :required?   true
                     :placeholder "sk-or-v1-..."
                     :prefix      "sk-or-v1-"
                     :docs-url    "https://openrouter.ai/keys"}
                    {:key       :base-url
                     :normalize strip-trailing-slashes
                     :validate  llm.provider.settings/llm-url-problem
                     :label     (deferred-tru "API base URL")
                     :type      :text
                     :advanced? true
                     :default   "https://openrouter.ai/api"}]}
   {:type          "mistral"
    :label         (deferred-tru "Mistral")
    :default-model "mistral-medium-3-5"
    :mini-model    "mistral-medium-3-5"
    :fields        [{:key         :api-key
                     :label       (deferred-tru "API key")
                     :type        :password
                     :required?   true
                     ;; Mistral keys have no recognizable prefix.
                     :placeholder (deferred-tru "Enter your Mistral API key")
                     :docs-url    "https://console.mistral.ai/api-keys"}
                    {:key       :base-url
                     :normalize strip-trailing-slashes
                     :validate  llm.provider.settings/llm-url-problem
                     :label     (deferred-tru "API base URL")
                     :type      :text
                     :advanced? true
                     :default   "https://api.mistral.ai/v1"}]}
   {:type          "zai"
    :label         (deferred-tru "Z.AI")
    :default-model "glm-5.2"
    :mini-model    "glm-5.2"
    :fields        [{:key         :api-key
                     :label       (deferred-tru "API key")
                     :type        :password
                     :required?   true
                     ;; Z.AI keys are `{id}.{secret}` pairs with no documented prefix.
                     :placeholder (deferred-tru "Enter your Z.AI API key")
                     :docs-url    "https://z.ai/manage-apikey/apikey-list"}
                    {:key       :base-url
                     :normalize strip-trailing-slashes
                     :validate  llm.provider.settings/llm-url-problem
                     :label     (deferred-tru "API base URL")
                     :type      :text
                     :advanced? true
                     :default   "https://api.z.ai/api/paas/v4"}]}
   {:type          "moonshot"
    :label         (deferred-tru "Moonshot AI")
    :default-model "kimi-k3"
    :mini-model    "kimi-k3"
    :fields        [{:key         :api-key
                     :label       (deferred-tru "API key")
                     :type        :password
                     :required?   true
                     :placeholder "sk-..."
                     :docs-url    "https://platform.kimi.ai/console/api-keys"}
                    {:key       :base-url
                     :normalize strip-trailing-slashes
                     :validate  llm.provider.settings/llm-url-problem
                     :label     (deferred-tru "API base URL")
                     :type      :text
                     :advanced? true
                     :default   "https://api.moonshot.ai/v1"
                     :help      (deferred-tru "Point this at the .cn platform to use it instead; keys are not interchangeable between the two.")}]}
   {:type          "deepseek"
    :label         (deferred-tru "DeepSeek")
    :default-model "deepseek-v4-pro"
    :mini-model    "deepseek-flash"
    ;; Ids of retired models, each mapped to the model that now serves it
    ;; (https://api-docs.deepseek.com/quick_start/pricing). Saved selections may still name them, and they read as
    ;; the successor. Treat an entry as permanent: nothing rewrites a value pinned by an environment variable, and a
    ;; stored value converges only when the setting is next written.
    :retired-models {"deepseek-v4-flash" "deepseek-flash"}
    :fields        [{:key         :api-key
                     :label       (deferred-tru "API key")
                     :type        :password
                     ;; No `:prefix`: DeepSeek keys carry the same `sk-` an OpenAI key does, so matching on it
                     ;; would claim OpenAI keys while rejecting nothing.
                     :required?   true
                     :placeholder "sk-..."
                     :docs-url    "https://platform.deepseek.com/api_keys"}
                    {:key       :base-url
                     :normalize strip-trailing-slashes
                     :validate  llm.provider.settings/llm-url-problem
                     :label     (deferred-tru "API base URL")
                     :type      :text
                     :advanced? true
                     :default   "https://api.deepseek.com"
                     :help      (deferred-tru "The root both surfaces hang off; leave off any /anthropic or /v1 path.")}]}
   {:type          "xai"
    :label         (deferred-tru "xAI")
    :default-model "grok-4.7"
    :mini-model    "grok-4.3"
    :fields        [{:key         :api-key
                     :label       (deferred-tru "API key")
                     :type        :password
                     :required?   true
                     :placeholder "xai-..."
                     :prefix      "xai-"
                     :docs-url    "https://console.x.ai/team/default/api-keys"}
                    {:key       :base-url
                     :normalize strip-trailing-slashes
                     :validate  llm.provider.settings/llm-url-problem
                     :label     (deferred-tru "API base URL")
                     :type      :text
                     :advanced? true
                     :default   "https://api.x.ai/v1"}]}
   {:type          "google"
    ;; "Google Gemini Enterprise" (nearly the official "Gemini Enterprise Agent Platform" name), not "Google
    ;; Gemini": the Gemini API is a separate surface with its own credentials, and may become a provider type of
    ;; its own one day.
    :label         (deferred-tru "Google Gemini Enterprise")
    :default-model "google/gemini-3.5-flash"
    ;; The Gemini Enterprise Agent Platform has no listing endpoint we can trust — the one it exposes reports models
    ;; that are not really available and omits ones that are — so the models Metabot is known to work with are fixed
    ;; here, and connecting validates the credentials against the model chosen in the connection form with a probe.
    ;; Which of them a project can actually reach depends on its location.
    :models        [{:id "google/gemini-3.5-flash"             :display_name "Gemini 3.5 Flash"}
                    {:id "google/gemini-3.6-flash"             :display_name "Gemini 3.6 Flash"}
                    {:id "google/gemini-3.7-flash"             :display_name "Gemini 3.7 Flash"}
                    {:id "google/gemini-3.8-flash"             :display_name "Gemini 3.8 Flash"}
                    {:id "anthropic/claude-fable-5-1"          :display_name "Claude Fable 5.1"}
                    {:id "anthropic/claude-fable-5"            :display_name "Claude Fable 5"}
                    {:id "anthropic/claude-opus-5-6"           :display_name "Claude Opus 5.6"}
                    {:id "anthropic/claude-opus-5-5"           :display_name "Claude Opus 5.5"}
                    {:id "anthropic/claude-opus-5"             :display_name "Claude Opus 5"}
                    {:id "anthropic/claude-opus-4-6"           :display_name "Claude Opus 4.6"}
                    {:id "anthropic/claude-sonnet-5-6"         :display_name "Claude Sonnet 5.6"}
                    {:id "anthropic/claude-sonnet-5-5"         :display_name "Claude Sonnet 5.5"}
                    {:id "anthropic/claude-sonnet-5"           :display_name "Claude Sonnet 5"}
                    {:id "anthropic/claude-sonnet-4-6"         :display_name "Claude Sonnet 4.6"}
                    {:id "anthropic/claude-haiku-5-5"          :display_name "Claude Haiku 5.5"}
                    {:id "anthropic/claude-haiku-4-5"          :display_name "Claude Haiku 4.5"}]
    ;; Google lists Claude Haiku 4.5 without the `@20251001` date it once carried:
    ;; https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/partner-models/claude/haiku-4-5
    ;; Treat an entry as permanent: nothing rewrites a value pinned by an environment variable, and a stored value
    ;; converges only when the setting is next written.
    ;; A connection's stored `:probed-model` converges only when a probe next verifies the connection.
    :retired-models {"anthropic/claude-haiku-4-5@20251001" "anthropic/claude-haiku-4-5"}
    ;; A connection with an endpoint ID serves that Model Garden endpoint instead of the catalog.
    :model-fields  ["endpoints" :endpoint-id]
    ;; A service account key authenticates on its own (it can carry the project); an OAuth token needs the project
    ;; named beside it.
    :required-any  [[:service-account-key] [:oauth-access-token :project-id]]
    ;; the project goes into the request path and the endpoint names a dedicated host; the location only picks
    ;; among Google's own hosts
    :routing-fields [:project-id :endpoint-id]
    :fields        [{:key         :project-id
                     :label       (deferred-tru "Project ID")
                     :type        :text
                     :placeholder (deferred-tru "my-project")
                     :validate    (fn [value]
                                    (when-not (llm.provider.settings/valid-google-project-id? value)
                                      (tru "\"{0}\" is not a valid Google Cloud project ID. Use the project ID — 6 to 30 lowercase letters, digits and hyphens — rather than the project name or number." value)))
                     :help        (deferred-tru "The Google Cloud project to use. Optional if the service account key provides it.")
                     :docs-url    "https://docs.cloud.google.com/resource-manager/docs/creating-managing-projects"}
                    {:key       :location
                     :label     (deferred-tru "Location")
                     :type      :text
                     :placeholder "global"
                     :validate  (fn [value]
                                  (when-not (llm.provider.settings/valid-google-location? value)
                                    (tru "\"{0}\" is not a valid Google Cloud location." value)))
                     :help      (deferred-tru "Optional. Defaults to global.")}
                    {:key       :auth-method
                     :label     (deferred-tru "Authentication method")
                     :type      :segmented
                     :required? true
                     :options   [{:value "service-account-key" :label (deferred-tru "Service account key")}
                                 {:value "oauth-token" :label (deferred-tru "OAuth token")}]
                     :default   "service-account-key"
                     :help      (deferred-tru "Authenticate with a service account key or an OAuth access token.")}
                    {:key         :service-account-key
                     :label       (deferred-tru "Service account key file")
                     :type        :file
                     ;; the file is the whole credential — private key included — so it is redacted like a password
                     :sensitive?  true
                     :show-when   {:field :auth-method :value "service-account-key"}
                     :placeholder (deferred-tru "Click to select a file")
                     :help        (deferred-tru "Upload a service account key file to authenticate with.")
                     :docs-url    "https://docs.cloud.google.com/iam/docs/keys-create-delete"}
                    {:key         :oauth-access-token
                     ;; not "OAuth token", which is what the method above is called: one label per control
                     :label       (deferred-tru "OAuth access token")
                     :type        :password
                     :show-when   {:field :auth-method :value "oauth-token"}
                     :placeholder "ya29..."
                     :help        (deferred-tru "A short-lived token, e.g. the output of gcloud auth print-access-token. Useful for testing.")}
                    {:key         :endpoint-id
                     :label       (deferred-tru "Model Garden endpoint ID")
                     :type        :text
                     :placeholder "1234567890123456789"
                     :help        (deferred-tru "Optional. Use an open model you deployed from Model Garden instead of one Google hosts. Set the location to the region you deployed it to.")}
                    {:key       :base-url
                     :normalize strip-trailing-slashes
                     :validate  llm.provider.settings/llm-url-problem
                     :label     (deferred-tru "API base URL")
                     :type      :text
                     :advanced? true
                     :default   llm.provider.settings/google-global-api-base-url
                     :help      (deferred-tru "Derived from the location when left at the global host.")}]}
   {:type          "azure"
    :label         (deferred-tru "Microsoft Azure")
    :default-model nil
    ;; Azure serves deployments the customer names, and its listing endpoint returns the regional catalog rather
    ;; than those deployments, so there is nothing to fetch. The admin names the one this connection serves, and
    ;; picks the wire family separately rather than typing it as a prefix.
    :model-fields  [:model-family :deployment-name]
    :fields        [{:key         :api-key
                     :label       (deferred-tru "API key")
                     :type        :password
                     :required?   true
                     :placeholder (deferred-tru "Enter your Azure API key")
                     :docs-url    "https://ai.azure.com"}
                    {:key         :base-url
                     :normalize   strip-trailing-slashes
                     :validate    llm.provider.settings/llm-url-problem
                     :label       (deferred-tru "API base URL")
                     :type        :text
                     :required?   true
                     :placeholder "https://<resource>.services.ai.azure.com/openai"}
                    {:key       :model-family
                     :label     (deferred-tru "Model provider")
                     :type      :select
                     :required? true
                     :options   [{:value "openai" :label "OpenAI"}
                                 {:value "anthropic" :label "Anthropic"}]
                     :default   "openai"
                     :help      (deferred-tru "Whether your deployment serves an Anthropic or an OpenAI model.")}
                    {:key         :deployment-name
                     :label       (deferred-tru "Deployment name")
                     :type        :text
                     :required?   true
                     :placeholder (deferred-tru "Enter your Azure deployment name")
                     :help        (deferred-tru "The name of the model deployment on your Azure resource. We recommend naming deployments after the model they serve.")}]}
   {:type          "bedrock"
    :label         (deferred-tru "Amazon Bedrock")
    :default-model "anthropic.claude-opus-4-8"
    :mini-model    "anthropic.claude-haiku-4-5"
    ;; A connection with a model ID serves that model instead of the catalog.
    :model-fields  [:model-id]
    ;; Both keys together select explicit credentials, neither selects the AWS default credentials chain, and one
    ;; without the other authenticates nothing. A session token only extends the pair.
    :requires      {:access-key-id     [:secret-access-key]
                    :secret-access-key [:access-key-id]
                    :session-token     [:access-key-id :secret-access-key]}
    :fields        [{:key              :access-key-id
                     :label            (deferred-tru "Access key ID")
                     :type             :password
                     :placeholder      "AKIA..."
                     :help             (deferred-tru "Leave the keys blank to authenticate with the AWS default credentials chain (IRSA, EKS Pod Identity, or instance profile).")
                     ;; The default chain resolves the instance's own AWS identity, which on Metabase Cloud belongs
                     ;; to the operator rather than the tenant, so hosted deployments must bring explicit keys.
                     :hosted-required? true
                     :hosted-help      (deferred-tru "On Metabase Cloud, Bedrock always authenticates with your own AWS keys.")
                     :docs-url         "https://docs.aws.amazon.com/IAM/latest/UserGuide/id_credentials_access-keys.html"}
                    {:key              :secret-access-key
                     :label            (deferred-tru "Secret access key")
                     :type             :password
                     :hosted-required? true}
                    {:key     :region
                     :label   (deferred-tru "Region")
                     :type    :select
                     :options aws-region-options
                     :default "us-east-1"}
                    {:key         :model-id
                     :label       (deferred-tru "Model ID")
                     :type        :text
                     :placeholder "global.anthropic.claude-sonnet-4-6"
                     :help        (deferred-tru "Optional. Use an inference profile, or a model that isn''t listed for this region, by its ID or ARN.")}
                    {:key       :session-token
                     :label     (deferred-tru "Session token")
                     :type      :password
                     :advanced? true
                     :help      (deferred-tru "Only needed for temporary credentials.")}]}
   {:type          "vllm"
    :label         (deferred-tru "vLLM")
    ;; The probe adds :model-reasoning to the stored config. It is learned rather than entered in the form, but
    ;; stored-config validation must allow it.
    :stored-config-fields [:model-reasoning]
    ;; A vLLM server serves whatever the operator loaded it with, so there is no model to default to: the one a
    ;; new connection starts on comes from the catalog that connecting fetches (see
    ;; [[metabase.metabot.self.vllm/list-models]]).
    :default-model nil
    :fields        [{:key         :base-url
                     :normalize   strip-trailing-slashes
                     :validate    llm.provider.settings/llm-url-problem
                     :label       (deferred-tru "API base URL")
                     :type        :text
                     :required?   true
                     :placeholder "https://vllm.example.com/v1"
                     :help        (deferred-tru (str "Your server''s OpenAI-compatible API. It should end in /v1. "
                                                     "Metabase must be able to reach it: self-hosted, a server on your "
                                                     "private network or on this machine needs MB_LLM_ALLOWED_NETWORKS."))}
                    {:key      :api-key
                     :label    (deferred-tru "API key")
                     :type     :password
                     ;; not required: a server started without --api-key takes no key, and a base URL on its own
                     ;; is a complete configuration
                     :help     (deferred-tru "Only needed if you started your server with --api-key.")}]}
   {:type          "ollama"
    :label         (deferred-tru "Ollama")
    ;; serves whatever the operator pulled, so a new connection takes its model from the catalog
    ;; that connecting fetches (see [[metabase.metabot.self.ollama/list-models]])
    :default-model nil
    :fields        [{:key         :base-url
                     :normalize   strip-trailing-slashes
                     :validate    llm.provider.settings/llm-url-problem
                     :label       (deferred-tru "API base URL")
                     :type        :text
                     :required?   true
                     :placeholder "http://ollama.your.company:11434/v1"
                     :help        (deferred-tru (str "Your Ollama server''s address, ending in /v1, or https://ollama.com/v1 "
                                                     "for Ollama Cloud. To reach a server on your private network, set "
                                                     "MB_LLM_ALLOWED_NETWORKS=allow-private; for one on this machine, "
                                                     "allow-all."))}
                    {:key   :api-key
                     :label (deferred-tru "API key")
                     :type  :password
                     ;; not required: a self-hosted server takes none, and a base URL on its own is a complete
                     ;; configuration. Ollama Cloud refuses a generation without one, which connecting finds out.
                     :help  (deferred-tru "Required for Ollama Cloud. Leave blank if your server doesn''t require one.")}]}
   {:type                 "openai-compatible"
    :label                (deferred-tru "OpenAI-compatible API")
    ;; served by vLLM's adapter, whose connect check adds :model-reasoning to the stored config
    :stored-config-fields [:model-reasoning]
    :default-model        nil
    :model-fields         [:model-id]
    :fields               [{:key         :base-url
                            :normalize   strip-trailing-slashes
                            :validate    llm.provider.settings/llm-url-problem
                            :label       (deferred-tru "API base URL")
                            :type        :text
                            :required?   true
                            :placeholder "https://api.example.com/v1"
                            :help        (deferred-tru "Any server that implements OpenAI''s Chat Completions API with tool calling. Enter the URL that comes before /chat/completions.")}
                           {:key   :api-key
                            :label (deferred-tru "API key")
                            :type  :password
                            :help  (deferred-tru "Only needed if your server asks for one.")}
                           {:key         :model-id
                            :label       (deferred-tru "Model ID")
                            :type        :text
                            :required?   true
                            :placeholder "gpt-oss-120b"
                            :help        (deferred-tru "The model to run, exactly as your server names it.")}]}
   {:type          "metabase"
    :label         (deferred-tru "Metabase AI service")
    :managed?      true
    :singleton?    true
    :default-model "anthropic/claude-sonnet-4-6"
    ;; The proxy serves one benchmarked model rather than a listable catalog, so the models are fixed here instead
    ;; of fetched. This is also the allow-list `llm-metabot-provider` is validated against.
    :models        [{:id "anthropic/claude-sonnet-4-6" :display_name "Claude Sonnet 4.6"}]
    :fields        []}])

(def ^:private provider-type-by-name
  (into {} (map (juxt :type identity)) provider-type-registry))

(defn- hosted-provider-type
  "`entry` adjusted for a hosted deployment: a field's `:hosted-required?` makes it required and its `:hosted-help`
  replaces its `:help`. Everything downstream (validation, completeness, the connection form) reads the entry
  through [[provider-type]], so this is the one place hosted policy is applied."
  [entry]
  (update entry :fields
          (partial mapv (fn [{:keys [hosted-help hosted-required?] :as field}]
                          (cond-> field
                            hosted-help      (assoc :help hosted-help)
                            hosted-required? (assoc :required? true))))))

(defn hosted?
  "Whether hosted credential policy applies. [[premium-features/is-hosted?]] reads the `:hosting` license feature,
  which reads as absent while the token service is unreachable, so an indeterminate token status counts as hosted
  too: on Cloud a keyless Bedrock connection would otherwise sign as the operator."
  []
  (or (premium-features/is-hosted?)
      (nil? (premium-features/canonically-has-feature? :hosting))))

(defn config-field-keys
  "Every key a connection's `:config` may carry: the `:fields` of every registered provider type, taken together. Which
  of them a given connection may use depends on its type; [[validate-config!]] checks that."
  []
  (into (sorted-set) (comp (mapcat :fields) (map :key)) provider-type-registry))

(defn provider-type
  "The registry entry for `type-name`, or nil when it is not a known provider type."
  [type-name]
  (when-let [entry (get provider-type-by-name type-name)]
    (cond-> entry (hosted?) hosted-provider-type)))

(defn provider-types
  "Every registered provider type."
  []
  (mapv (comp provider-type :type) provider-type-registry))

(defn managed-type?
  "Whether `type-name` is the Metabase-managed provider, which authenticates with the instance token through the LLM
  proxy instead of with credentials of its own."
  [type-name]
  (boolean (:managed? (provider-type type-name))))

(defn type-available?
  "Whether a connection of this type can currently be created. The managed provider needs the LLM proxy configured;
  everything else is always available."
  [type-name]
  (if (managed-type? type-name)
    (some? (llm.provider.settings/llm-proxy-base-url))
    (some? (provider-type type-name))))

(defn secret-field-keys
  "The `:config` keys of `type-name` that hold secrets: every `:password` field, plus any field marked
  `:sensitive?` — named for the defsetting option it mirrors — regardless of its input type. Google's service
  account key is a file upload, but it is the whole credential."
  [type-name]
  (into #{}
        (comp (filter (fn [{:keys [type sensitive?]}] (or (= :password type) sensitive?)))
              (map :key))
        (:fields (provider-type type-name))))

(defn- routing-field-keys
  "The `:config` keys of `type-name` that decide where its credentials are sent: the base URL, which every type has,
  then the type's own `:routing-fields`."
  [type-name]
  (into [:base-url] (:routing-fields (provider-type type-name))))

(defn singleton-type?
  "Whether at most one connection of `type-name` can exist. True for the Metabase-managed provider, which is a
  property of the instance's subscription rather than a credential an admin can hold several of."
  [type-name]
  (boolean (:singleton? (provider-type type-name))))

(defn fixed-models
  "The models `type-name` serves, for types whose catalog is fixed rather than fetched from the provider. Returns nil
  for types whose models are listed over the wire."
  [type-name]
  (:models (provider-type type-name)))

(defn model-fields
  "The parts that compose the model a connection names in its own `:config`, for models the provider cannot list.
  Each part is a `:config` key, or a string that stands for itself like the `endpoints` in Google's `endpoints/{id}`.
  Returns nil for types whose connections only serve a fetched or fixed catalog."
  [type-name]
  (:model-fields (provider-type type-name)))

(defn default-model
  "The model a new connection of `type-name` starts on, or nil when the type has no sensible default (Azure, whose
  models are deployment names the admin chooses)."
  [type-name]
  (:default-model (provider-type type-name)))

(defn mini-model
  "The fastest and cheapest model `type-name` serves — what short utility calls such as conversation titles run on
  when no model has been picked for them and the connection's listing includes it. Returns nil for the types that
  have no cheaper tier to fall back to: the ones whose connection names the single model it serves rather than
  picking from a catalog, and the managed provider, which serves one benchmarked model."
  [type-name]
  (:mini-model (provider-type type-name)))

(defn served-mini-model
  "The `:config` entry recording `type-name`'s [[mini-model]] when `listed-models` includes it, and nil when it does
  not."
  [type-name listed-models]
  (let [model (mini-model type-name)]
    {:mini-model (when (some #(= model (:id %)) listed-models) model)}))

(defn connection-mini-model
  "The [[mini-model]] `conn`'s listing included when it was last saved, or nil."
  [conn]
  (get-in conn [:config :mini-model]))

;;; -------------------------------------------------- Validation --------------------------------------------------

(defn connection-model
  "The model `config` names, composed from its type's [[model-fields]], or nil when it names none.
  Azure's `{family}/{deployment}` comes from two inputs so the admin picks the family rather than typing it as a
  prefix. A connection that leaves a part blank names no model, which for Google means it serves the catalog."
  [type-name config]
  (when-let [field-keys (seq (model-fields type-name))]
    (let [parts (map #(if (string? %) % (u/trimmed-string (get config %))) field-keys)]
      (when (every? some? parts)
        (str/join "/" parts)))))

(defn assert-model-matches-config!
  "Throw a 400 when `model` has the shape of a model a `type-name` connection names in its own `config`, like Google's
  `endpoints/{id}`, and `config` names another model or none. Such a model decides where the connection's credentials
  go, so only an edit of the connection, which asks for them again, can change it."
  [type-name config model]
  (let [[prefix] (model-fields type-name)]
    (when (and (string? prefix)
               (str/starts-with? (str model) (str prefix "/"))
               (not= model (connection-model type-name config)))
      (throw (ex-info (tru "This connection does not serve {0}. Change it in the provider connection settings."
                           (pr-str model))
                      {:status-code 400
                       :api-error   true
                       :error-code  :llm-model-not-in-connection-config})))))

(defn- validate-field-value!
  "Run one field's `:validate` hook against the value `config` supplies for it, if it has both."
  [{:keys [key validate]} config]
  (when-let [problem (and validate (some-> (u/trimmed-string (get config key)) validate))]
    (throw (ex-info (str problem) {:status-code 400 :field key :response/keys #{:field}}))))

(defn- field-descriptor
  "`type-name`'s registry entry for `field-key`."
  [type-name field-key]
  (u/find-first-map (:fields (provider-type type-name)) [:key] field-key))

(defn with-field-defaults
  "Fill in each field's registry `:default` wherever `config` left it blank, and run each field's `:normalize` over
  the value that results, so a resolved connection carries everything the adapter needs in the shape it needs it.
  Normalizing here rather than on write covers every source of a value — the stored config, an environment
  variable, and the default itself — so a base URL entered with a trailing slash cannot double up the `/` when a
  path is joined onto it."
  [type-name config]
  (reduce (fn [config {:keys [key default normalize]}]
            (let [config (cond-> config
                           (and default (not (u/trimmed-string (get config key))))
                           (assoc key default))]
              (cond-> config
                (and normalize (u/trimmed-string (get config key)))
                (update key normalize))))
          (or config {})
          (:fields (provider-type type-name))))

(defn- validate-field!
  [type-name {:keys [key label required? prefix prefix-help default options] :as field} config]
  (let [value (u/trimmed-string (get config key))]
    (when (and required? (not value) (not default))
      (throw (ex-info (tru "{0} is required for {1}." (str label) type-name)
                      {:status-code 400 :field key :response/keys #{:field}})))
    (when (and value prefix (not (str/starts-with? value prefix)))
      (throw (ex-info (cond-> (tru "Invalid {0} for {1}. It must start with ''{2}''." (str label) type-name prefix)
                        prefix-help (str " " prefix-help))
                      {:status-code 400 :field key :response/keys #{:field}})))
    (when (and value (seq options) (not-any? #(= value (:value %)) options))
      (throw (ex-info (tru "Invalid {0} for {1}." (str label) type-name)
                      {:status-code 400 :field key :response/keys #{:field}})))
    (validate-field-value! field config)))

(defn- validate-config-field!
  "Run [[validate-field!]]'s checks for the single field `field-key` of `type-name` against `config`."
  [type-name field-key config]
  (when-let [field (field-descriptor type-name field-key)]
    (validate-field! type-name field config)))

(defn- typed-value
  "The value `submitted` carries for `field-key` when the caller really typed one, or nil.

  A blank is the form clearing a field it hid, and a mask is the client echoing back what is already stored.
  Both forms are checked for the mask: that of a newline-terminated secret (a JSON key file) matches only
  untrimmed, while one that picked up padding in transit matches only trimmed."
  [submitted field-key]
  (let [raw   (get submitted field-key)
        value (u/trimmed-string raw)]
    (when (and value
               (not (setting/obfuscated-value? raw))
               (not (setting/obfuscated-value? value)))
      value)))

(defn- validate-required-any!
  "Throw a 400 unless `config` satisfies one of `type-name`'s `:required-any` credential groups — for Google, a
  service account key on its own or an OAuth token together with a project ID."
  [type-name config]
  (let [{:keys [required-any fields]} (provider-type type-name)
        label-for                     (into {} (map (juxt :key :label)) fields)
        group-carried?                (fn [group] (every? #(u/trimmed-string (get config %)) group))]
    (when (and (seq required-any) (not-any? group-carried? required-any))
      (throw (ex-info (tru "{0} needs one of: {1}."
                           type-name
                           (str/join (str " " (tru "or") " ")
                                     (map (fn [group] (str/join " + " (map (comp str label-for) group)))
                                          required-any)))
                      {:status-code 400 :required-any required-any})))))

(defn- validate-requires!
  "Throw a 400 when `config` carries a field without the fields its `:requires` entry names: for Bedrock, half an
  access key pair, or a session token without the pair."
  [type-name config]
  (let [{:keys [requires fields]} (provider-type type-name)
        label-for                 (into {} (map (juxt :key :label)) fields)
        carried?                  #(u/trimmed-string (get config %))]
    (doseq [[field-key deps] requires]
      (when (and (carried? field-key) (not-every? carried? deps))
        (throw (ex-info (tru "{0} takes {1} only together with {2}."
                             type-name
                             (str (label-for field-key))
                             (str/join " + " (map (comp str label-for) deps)))
                        {:status-code 400 :requires {field-key deps}}))))))

(defn validate-config!
  "Check a connection's `:config` against its provider type's field descriptors: required fields are present, fields
  that declare a `:prefix` start with it, `:options` values are among the options, per-field `:validate` hooks pass,
  one of the type's `:required-any` credential groups is carried, and no field is carried without the fields its
  `:requires` entry names. Throws a 400 on the first problem."
  [type-name config]
  (when-not (provider-type type-name)
    (throw (ex-info (tru "Unknown provider type {0}." (pr-str type-name))
                    {:status-code 400 :type type-name})))
  (doseq [field (:fields (provider-type type-name))]
    (validate-field! type-name field config))
  (validate-required-any! type-name config)
  (validate-requires! type-name config))

(defn credentials-complete?
  "Whether `config` carries the credentials a request needs.

  A required field the registry gives a `:default` counts as carried: [[with-field-defaults]] supplies it when the
  connection is resolved, so leaving it untouched is the admin accepting the value its form showed. A type with
  `:required-any` groups additionally needs one of them carried in full — Google's fields are individually optional
  because either credential will do, which without the groups would make an empty config count as complete. A field
  with a `:requires` entry needs the fields it names: Bedrock's key pair is optional because a keyless connection
  signs with the AWS default credentials chain, but half a pair authenticates nothing.

  [[model-fields]] are exempt: they name what to call, not what authenticates the call, and a connection can
  legitimately take its model from the `connection-key/model` reference instead — which is where an Azure
  deployment configured before the connection list existed still lives. [[validate-config!]] still requires them
  of anything saved through the API, so only the environment and a hand-written `llm-providers` can omit them."
  [type-name config]
  (let [{:keys [fields required-any requires]} (provider-type type-name)
        model-keys                              (set (model-fields type-name))
        carried?                                #(u/trimmed-string (get config %))]
    (and (every? (fn [{:keys [key required? default]}]
                   (or (not required?)
                       default
                       (contains? model-keys key)
                       (carried? key)))
                 fields)
         (or (empty? required-any)
             (boolean (some (fn [group] (every? carried? group))
                            required-any)))
         (every? (fn [[field-key deps]]
                   (or (not (carried? field-key))
                       (every? carried? deps)))
                 requires))))

(defn config-complete?
  "Whether a connection of `type-name` can make requests: [[credentials-complete?]], or for the Metabase-managed
  provider — which authenticates with the instance token rather than with credentials of its own — whether the LLM
  proxy is configured."
  [type-name config]
  (if (managed-type? type-name)
    (some? (llm.provider.settings/llm-proxy-base-url))
    (credentials-complete? type-name config)))

;;; ---------------------------------------- Connections configured by env var ------------------------------------

(def managed-connection-key
  "The connection key reserved for the Metabase-managed provider. Requests for it are routed through the LLM proxy
  and authenticated with the instance token."
  "metabase")

(def ^:private single-provider-settings
  "The per-type credential settings, keyed by the connection they configure.

  Pointing one of these at an environment variable is a supported way to configure a provider: it sets up a single
  connection without writing JSON into [[llm-providers]]. `:settings` maps a `:config` key to the setting that
  supplies it; a connection is configured only when at least one of the settings marked `:credential?` is set by an
  env var."
  {"anthropic"  {:type     "anthropic"
                 :settings {:api-key  {:setting :llm-anthropic-api-key :credential? true}
                            :base-url {:setting :llm-anthropic-api-base-url}}}
   "openai"     {:type     "openai"
                 :settings {:api-key  {:setting :llm-openai-api-key :credential? true}
                            :base-url {:setting :llm-openai-api-base-url}}}
   "openrouter" {:type     "openrouter"
                 :settings {:api-key  {:setting :llm-openrouter-api-key :credential? true}
                            :base-url {:setting :llm-openrouter-api-base-url}}}
   "mistral"    {:type     "mistral"
                 :settings {:api-key  {:setting :llm-mistral-api-key :credential? true}
                            :base-url {:setting :llm-mistral-api-base-url}}}
   "zai"        {:type     "zai"
                 :settings {:api-key  {:setting :llm-zai-api-key :credential? true}
                            :base-url {:setting :llm-zai-api-base-url}}}
   "moonshot"   {:type     "moonshot"
                 :settings {:api-key  {:setting :llm-moonshot-api-key :credential? true}
                            :base-url {:setting :llm-moonshot-api-base-url}}}
   "deepseek"   {:type     "deepseek"
                 :settings {:api-key  {:setting :llm-deepseek-api-key :credential? true}
                            :base-url {:setting :llm-deepseek-api-base-url}}}
   "xai"        {:type     "xai"
                 :settings {:api-key  {:setting :llm-xai-api-key :credential? true}
                            :base-url {:setting :llm-xai-api-base-url}}}
   "google"     {:type     "google"
                 :settings {:service-account-key {:setting :llm-google-service-account-key :credential? true}
                            :oauth-access-token  {:setting :llm-google-oauth-access-token :credential? true}
                            :project-id          {:setting :llm-google-project-id}
                            :location            {:setting :llm-google-location}
                            :base-url            {:setting :llm-google-api-base-url}}}
   "azure"      {:type     "azure"
                 ;; the base URL is not a credential: on its own it can shadow a stored connection's field, but it
                 ;; must not bring a standalone — and unusable — connection into existence
                 :settings {:api-key         {:setting :llm-azure-api-key :credential? true}
                            :base-url        {:setting :llm-azure-api-base-url}
                            :model-family    {:setting :llm-azure-model-family}
                            :deployment-name {:setting :llm-azure-deployment-name}}}
   "bedrock"    {:type     "bedrock"
                 ;; the region counts as a credential here: with no key pair the AWS default credentials chain
                 ;; signs the requests, so the region alone brings a usable connection into existence
                 :settings {:access-key-id     {:setting :llm-bedrock-access-key-id :credential? true}
                            :secret-access-key {:setting :llm-bedrock-secret-access-key :credential? true}
                            :session-token     {:setting :llm-bedrock-session-token}
                            :region            {:setting :llm-bedrock-region :credential? true}}}
   "vllm"       {:type     "vllm"
                 ;; the base URL is the credential here, unlike Azure's: a server started without --api-key takes
                 ;; no key, so the URL alone brings a usable connection into existence
                 :settings {:base-url {:setting :llm-vllm-api-base-url :credential? true}
                            :api-key  {:setting :llm-vllm-api-key}}}
   "ollama"     {:type     "ollama"
                 ;; as for vLLM, the base URL is the credential: a self-hosted server takes no key, so the URL alone
                 ;; brings a usable connection into existence. A key alone, with no address to send it to, does not.
                 :settings {:base-url {:setting :llm-ollama-api-base-url :credential? true}
                            :api-key  {:setting :llm-ollama-api-key}}}
   "openai-compatible" {:type     "openai-compatible"
                        ;; the base URL is the credential, as for vLLM; the model comes from MB_LLM_METABOT_PROVIDER
                        :settings {:base-url {:setting :llm-openai-compatible-api-base-url :credential? true}
                                   :api-key  {:setting :llm-openai-compatible-api-key}}}})

(defn connection-env-vars
  "The environment variables that configure a connection of `type-name`, as `{config-field \"MB_LLM_...\"}`.

  Returns nil for a type no per-provider variable configures — the managed provider, which holds no credentials of
  its own, is the only one today. Setting these is the supported way to configure a single connection without writing
  JSON into [[metabase.llm.provider.settings/llm-providers]]."
  [type-name]
  (when-let [{:keys [settings]} (get single-provider-settings type-name)]
    (not-empty
     (into {}
           (keep (fn [{field-key :key}]
                   (when-let [setting-kw (get-in settings [field-key :setting])]
                     [field-key (setting/env-var-name setting-kw)])))
           (:fields (provider-type type-name))))))

(defn- env-supplied-fields
  "The `:config` fields the environment supplies for one [[single-provider-settings]] group:
  `{:config {field value} :vars {field \"MB_...\"} :credential-set? bool}`."
  [{:keys [settings]}]
  (reduce-kv
   (fn [acc config-key {:keys [setting credential?]}]
     (if-some [value (u/trimmed-string (setting/env-var-value setting))]
       (cond-> (-> acc
                   (assoc-in [:config config-key] value)
                   (assoc-in [:vars config-key] (setting/env-var-name setting)))
         credential? (assoc :credential-set? true))
       acc))
   {:config {} :vars {}}
   settings))

(defn- applicable-overlay
  "`overlay` when it describes a connection of `type-name`, and nil otherwise: the variables describe one
  provider type's fields, so they mean nothing to a connection of another that happens to share the key."
  [overlay type-name]
  (when (= type-name (:type overlay))
    overlay))

(defn- env-overlays
  "The environment's contribution to each connection key, resolved on every read so editing a variable takes effect
  on the next restart without anything having to be migrated or re-saved."
  []
  (into {}
        (keep (fn [[conn-key spec]]
                (let [{:keys [config] :as supplied} (env-supplied-fields spec)]
                  (when (seq config)
                    [conn-key (assoc supplied :type (:type spec))]))))
        single-provider-settings))

(defn- env-managed-connection
  "The managed connection `MB_LLM_METABOT_PROVIDER` demands: a `metabase/...` reference pinned by the environment
  has to resolve even though the managed connection holds no credentials a variable could supply."
  []
  (when (some-> (setting/env-var-value :llm-metabot-provider)
                (str/starts-with? (str managed-connection-key "/")))
    {:key        managed-connection-key
     :type       managed-connection-key
     :name       (str (:label (provider-type managed-connection-key)))
     :source     :env
     :env-vars   (sorted-set (setting/env-var-name :llm-metabot-provider))
     :env-fields #{}
     :config     {}}))

;;; --------------------------------------------------- Connections -------------------------------------------------

(defn stored-connections
  "The connection list exactly as persisted in [[llm-providers]], without the environment layered over it.

  Writes edit *this* list rather than [[connections]]. A stored connection whose key an env var shadows is absent
  from [[connections]], so rebuilding the list from there would drop it from the setting the next time an admin
  saved anything — the credentials would be gone for good once the env var came back off."
  []
  (vec (llm.provider.settings/llm-providers)))

(defn- annotated-stored-connections
  []
  (let [env-managed? (some? (setting/env-var-value :llm-providers))
        annotate     (fn [conn]
                       (cond-> (assoc conn :source (if env-managed? :env :db))
                         env-managed? (assoc :env-vars #{(setting/env-var-name :llm-providers)})))]
    (into [] (map annotate) (stored-connections))))

(def ^:private env-base-url-shadowing-types
  "Types whose base-URL variable shadows the address alone, letting a key typed in the UI go along with it.

  The exception to [[drop-captured-secrets]], held for compatibility: on these types that combination is how
  an operator routes a connection through a gateway, and an upgrade must not drop the key it relies on.
  Holding them to the rule needs an upgrade note of its own. A type added from now on starts with its
  credentials and address tied together."
  #{"anthropic" "azure" "deepseek" "google" "mistral" "moonshot" "openai" "openrouter" "vllm" "xai" "zai"})

(defonce ^:private warned-captured-base-urls
  (atom #{}))

(defn- drop-captured-base-url
  "Drop `conn`'s stored base URL when layering `env-config` over it would send an environment-supplied secret to a
  URL that came from the app DB, leaving the type's default to stand in.

  [[assert-routing-change-authorized!]] refuses to point a connection somewhere new while carrying a secret the API
  caller did not freshly supply, and a secret the environment supplies can never be re-supplied through the API at
  all. That check runs when the base URL is written, so it cannot account for a variable set afterwards.
  Deciding it again here makes the rule hold whichever order the two arrived in.

  A connection the `MB_LLM_PROVIDERS` JSON supplies is exempt: it is `:source :env`, written by the operator
  rather than through the API, so its base URL is as trusted as the variable holding the secret. A type whose base
  URL has no default — Azure, vLLM, Ollama — is left incomplete, and so unusable, rather than pointed anywhere.

  Warned about once per value rather than on every read: it is the only trace an operator gets of a base URL their
  instance is configured with but is not using."
  [{conn-key :key :keys [type source config] :as conn} env-config]
  (if-not (and (= :db source)
               (u/trimmed-string (:base-url config))
               (not (contains? env-config :base-url))
               (some #(contains? env-config %) (secret-field-keys type)))
    conn
    (do
      (when-not (contains? @warned-captured-base-urls [conn-key (:base-url config)])
        (swap! warned-captured-base-urls conj [conn-key (:base-url config)])
        (log/warnf (str "Ignoring the stored base URL of the %s LLM connection: its credentials come from the "
                        "environment, so its base URL has to as well. Set %s to keep using it.")
                   conn-key (get (connection-env-vars type) :base-url "the matching base URL variable")))
      (update conn :config dissoc :base-url))))

(defn- base-url-choice
  "Where `config` points a connection of `type-name`: its base URL, or the type's default when it stores none, as
  [[with-field-defaults]] resolves it for the adapter.

  A blank address still goes somewhere — the vendor's own — so an overlay replacing it moves the
  connection just as replacing a typed one does. Normalized, so a trailing slash is not a move."
  [type-name config]
  (u/trimmed-string (:base-url (with-field-defaults type-name config))))

(defn- env-moves-base-url?
  "Whether an environment overlay's base URL sends a connection somewhere other than where it was pointing.

  Never on a type in [[env-base-url-shadowing-types]], whose base-URL variable shadows the address alone."
  [type-name config env-config]
  (boolean
   (and (not (contains? env-base-url-shadowing-types type-name))
        (u/trimmed-string (:base-url env-config))
        (not= (base-url-choice type-name config) (base-url-choice type-name env-config)))))

(defn- captured-secret-fields
  "The secret fields of `type-name` that `env-config` has moved away from, among those `present?` says the
  connection carries — none unless `env-config` moves the connection at all. Sorted, so the fields are warned about
  in a stable order and a type with several secrets always names the same one first."
  [type-name config env-config present?]
  (when (env-moves-base-url? type-name config env-config)
    (filterv #(and (present? %) (not (contains? env-config %)))
             (sort (secret-field-keys type-name)))))

(defonce ^:private warned-captured-secrets
  ;; hashed, not held: a credential this decided not to use has no business outliving the read
  (atom #{}))

(defn- drop-captured-secrets
  "Keep a credential from following a connection the environment has moved, leaving it unusable rather
  than sent somewhere it was never meant for.

  A secret and the address it reaches have to come from the same place. [[drop-captured-base-url]] holds that
  line when the environment brings the secret; this holds it when the environment brings the address — a
  `MB_LLM_OLLAMA_API_BASE_URL` pointing somewhere other than the server an admin typed a key for. A key is
  entered for the address it will be sent to, so an overlay pointing elsewhere moves the connection whether the
  address was typed or left at the vendor's default. Only an overlay naming where the connection already points
  moves nothing, and the base-URL variables of [[env-base-url-shadowing-types]] are exempt.

  A connection the `MB_LLM_PROVIDERS` JSON supplies is the operator's own, so nothing is taken from it. Warned
  about once per value, like [[drop-captured-base-url]]."
  [{conn-key :key :keys [type source config] :as conn} env-config]
  (let [captured (when (= :db source)
                   (captured-secret-fields type config env-config #(u/trimmed-string (get config %))))]
    (doseq [field captured
            :let  [seen [conn-key field (hash (get config field))]]
            :when (not (contains? @warned-captured-secrets seen))]
      (swap! warned-captured-secrets conj seen)
      (log/warnf (str "Ignoring the stored %s of the %s LLM connection: %s points it at another server, so "
                      "its credentials have to come from the environment as well. Set %s to keep using it.")
                 (name field) conn-key
                 (get (connection-env-vars type) :base-url "the environment")
                 (get (connection-env-vars type) field "the matching environment variable")))
    (update conn :config #(apply dissoc % captured))))

(defn assert-credentials-not-captured!
  "Reject a credential the caller has just typed for a connection the environment points at another server.

  The refusal side of [[drop-captured-secrets]]: that rule keeps the credential out of what the connection runs
  on, which on its own leaves the admin reading a completeness error about the key they entered a moment ago.
  Both variables are named, since between them they are what the operator has to act on — the one that moved the
  connection, and the one the credential has to come from instead.

  `submitted` is the caller's own input: a blank clears a field and a mask is the client echoing back what is
  already stored, so neither is anyone asking for a credential to be sent anywhere. `conn` carries the config the
  credential would land in, which is what decides whether the connection moved."
  [{type-name :type :keys [config]} submitted env-config]
  (when-let [field (first (captured-secret-fields type-name config env-config #(typed-value submitted %)))]
    (throw (ex-info (tru "{0} points this connection at another server, so its credentials have to come from the environment as well. Set {1} to keep using it."
                         (get (connection-env-vars type-name) :base-url "The environment")
                         (get (connection-env-vars type-name) field "the matching environment variable"))
                    {:status-code   400
                     :api-error     true
                     :error-code    :llm-credentials-must-come-from-env
                     :field         field
                     :response/keys #{:field}}))))

(defn env-overlay-config
  "What the environment supplies for a connection of `type-name` stored under `conn-key`, or nil where it
  supplies nothing for it.

  For a writer deciding about a connection that does not exist yet, which cannot read the overlay off a
  stored one — see [[applicable-overlay]] for which overlay reaches it."
  [conn-key type-name]
  (:config (applicable-overlay (get (env-overlays) conn-key) type-name)))

(defn effective-config
  "What the stored connection `conn` will run on once `env-config` is layered over it.

  Not simply the two merged: a secret the environment has moved away from is no more this connection's
  to send than it was to keep — see [[drop-captured-secrets]]. An edit has to be judged, probed and
  answered for on this rather than on what it merged, or a write sends a credential where a read of the
  same connection would not.

  Only that half of what [[connections]] does. Dropping the stored base URL as well would take a base
  URL the caller has just supplied out of the comparison that decides whether they moved the connection,
  which is the one thing that must see it."
  [conn env-config]
  (merge (:config (drop-captured-secrets (assoc conn :source :db) env-config))
         env-config))

(defn connections
  "Every connection this instance can use, in admin-facing order.

  Connections stored in [[llm-providers]] come first, then any synthesized from the single-provider environment
  variables. On a key collision the environment shadows the stored connection *field by field*, the way an env var
  shadows any other setting: a lone `MB_LLM_ANTHROPIC_API_BASE_URL` reaches the stored connection's base URL
  instead of doing nothing, and everything the environment does not supply stays editable. `:env-fields` names the
  config keys the environment owns, and `:env-vars` the variables supplying them, so the form can disable exactly
  those inputs.

  The exception is a secret and the address it reaches arriving from different places — see
  [[drop-captured-base-url]] and [[drop-captured-secrets]].

  A standalone `:env` connection is synthesized only when a variable marked `:credential?` is set — credentials are
  what bring a connection into existence; a base URL alone shadows but does not create. The managed connection is
  synthesized whenever `MB_LLM_METABOT_PROVIDER` pins a `metabase/...` reference, so that reference resolves."
  []
  (let [overlays   (env-overlays)
        overlaid   (mapv (fn [{conn-key :key :keys [type] :as conn}]
                           (if-let [{env-config :config vars :vars}
                                    (applicable-overlay (get overlays conn-key) type)]
                             (-> conn
                                 ;; first: it reads the stored base URL, which the next one removes
                                 (drop-captured-secrets env-config)
                                 (drop-captured-base-url env-config)
                                 (update :config merge env-config)
                                 (update :env-vars (fnil into (sorted-set)) (vals vars))
                                 (assoc :env-fields (set (keys env-config))))
                             conn))
                         (annotated-stored-connections))
        taken      (into #{} (map :key) overlaid)
        standalone (into []
                         (keep (fn [[conn-key {:keys [type config vars credential-set?]}]]
                                 (when (and credential-set? (not (contains? taken conn-key)))
                                   {:key        conn-key
                                    :type       type
                                    :name       (str (:label (provider-type type)))
                                    :source     :env
                                    :env-vars   (into (sorted-set) (vals vars))
                                    :env-fields (set (keys config))
                                    :config     config})))
                         overlays)
        managed    (env-managed-connection)
        all        (into overlaid standalone)]
    (cond-> all
      (and managed (not-any? #(= (:key managed) (:key %)) all))
      (conj managed))))

(defn connection
  "The connection identified by `conn-key`, or nil."
  [conn-key]
  (u/find-first-map (connections) [:key] conn-key))

(defn credentials
  "The `:config` map to authenticate `conn-key`'s requests with, or nil when there is no such connection."
  [conn-key]
  (:config (connection conn-key)))

(defn connection-usable?
  "Whether `conn-key` names a connection with everything it needs to make requests."
  [conn-key]
  (boolean
   (when-let [{:keys [type config]} (connection conn-key)]
     (config-complete? type config))))

(defn validate-changed-connections!
  "Run the per-field `:validate` hooks over the fields `conns` changes. This is the
  [[metabase.llm.provider.settings/llm-providers]] setter, so trusted provisioning such as `config.yml` also validates base URLs.
  Direct generic settings API writes are forbidden by that setter.

  Only the `:validate` hooks: required fields, prefixes and options are the connection API's business, and demanding
  them of every write here would break `config.yml` provisioning and the single-provider settings, which
  legitimately fill a connection in one field at a time.

  Only the fields that changed, too, so that a base URL saved before this check existed -- or before the policy was
  tightened around it -- does not make the connection holding it unwritable. Rotating its API key has to keep
  working.

  A connection of an unknown type has no fields to check, the same as everywhere else a hand-written list is read."
  [conns]
  (let [stored (into {} (map (juxt (juxt :key :type) :config)) (stored-connections))]
    (doseq [conn (filter map? conns)
            :let [config   (:config conn)
                  previous (get stored ((juxt :key :type) conn))]
            {field-key :key :as field} (:fields (provider-type (:type conn)))
            :when (not= (get config field-key) (get previous field-key))]
      (validate-field-value! field config))))

(defn set-connections!
  "Persist `conns` as the stored connection list, dropping the derived annotation keys."
  [conns]
  (llm.provider.settings/set-llm-providers! (mapv #(dissoc % :source :env-vars :env-fields) conns)))

;;; --------------------------------------------------- Slugs ------------------------------------------------------

(defn- ->slug
  "Lowercase `s` and collapse anything that is not a letter or digit into single hyphens, so the result satisfies
  [[metabase.util/valid-slug?]]. Returns nil when nothing usable is left."
  [s]
  (-> (u/lower-case-en (str s))
      (str/replace #"[^a-z0-9]+" "-")
      (str/replace #"^-+|-+$" "")
      not-empty))

(defn unique-key
  "A URL-safe connection key derived from `desired`, suffixed until it does not collide with an existing connection.

  New connections default to their provider type, so the first Anthropic connection is `anthropic` and reads the
  same way the old single-provider setting did."
  [desired]
  (let [base (or (->slug desired) "provider")
        used (into #{} (map :key) (connections))]
    (if-not (contains? used base)
      base
      (first (remove #(contains? used %)
                     (map #(str base "-" %) (iterate inc 2)))))))

;;; ----------------------------------------------- Model references ------------------------------------------------

(defn managed-model-ref?
  "Whether `model-ref` names the Metabase-managed connection."
  [model-ref]
  (boolean (some-> model-ref (str/starts-with? (str managed-connection-key "/")))))

(defn model-ref->connection-key
  "The connection key of a `connection-key/model` string."
  [model-ref]
  (when model-ref
    (first (str/split model-ref #"/" 2))))

(defn model-ref->model
  "The model part of a `connection-key/model` string — everything after the first segment."
  [model-ref]
  (when model-ref
    (second (str/split model-ref #"/" 2))))

(def ^:private retired-model-ids
  "Every model id some provider type has retired, so a reference naming none of them needs no connection lookup."
  (into #{} (mapcat (comp keys :retired-models)) provider-type-registry))

(defn current-model
  "The model now serving `model` on provider type `type-name`.

  Its successor when the type retired it, otherwise `model` itself. Read from the raw registry, like
  [[retired-model-ids]]: retirement is not hosted policy, so it needs no [[provider-type]] lookup.

    \"openrouter\" \"qwen/qwen3.8-max\" => \"qwen/qwen3.8-max-0902\""
  [type-name model]
  (get-in provider-type-by-name [type-name :retired-models model] model))

(defn canonical-model-ref
  "`model-ref` with any retired model id replaced by its successor.

  A selection saved before a rename reads as the current model. Returns any other `model-ref` unchanged.

    \"openrouter/qwen/qwen3.8-max\" => \"openrouter/qwen/qwen3.8-max-0902\""
  [model-ref]
  (let [model (model-ref->model model-ref)]
    (if-let [{:keys [key type]} (when (contains? retired-model-ids model)
                                  (connection (model-ref->connection-key model-ref)))]
      (str key "/" (current-model type model))
      model-ref)))

(defn strip-managed-prefix
  "Drop the `metabase/` routing prefix from a model reference, leaving the `provider/model` pair the proxy forwards.
  Returns `model-ref` unchanged when it has no such prefix."
  [model-ref]
  (if (managed-model-ref? model-ref)
    (str/replace-first model-ref (str managed-connection-key "/") "")
    model-ref))

(defn resolve-model-ref
  "Resolve a `connection-key/model` string against the configured connections.

  Returns `{:connection-key :type :model :credentials :ai-proxy?}`, or nil when no such connection exists. `:type`
  is the provider type whose adapter should serve the request: for the managed connection that is the wire family
  named by the model's own first segment (`metabase/anthropic/claude-...` is served by the Anthropic adapter over
  the proxy), and `:model` is what remains. A retired model id resolves to the model that now serves it, as
  in [[canonical-model-ref]]."
  [model-ref]
  (let [conn-key (model-ref->connection-key model-ref)
        model    (model-ref->model model-ref)]
    (when-let [{:keys [type config]} (connection conn-key)]
      (if (managed-type? type)
        {:connection-key conn-key
         :type           (model-ref->connection-key model)
         :model          (model-ref->model model)
         :credentials    nil
         :ai-proxy?      true}
        {:connection-key conn-key
         :type           type
         :model          (current-model type model)
         :credentials    (with-field-defaults type config)
         :ai-proxy?      false}))))

;;; ------------------------------------------- Per-provider settings ----------------------------------------------

(def ^:private setting->connection-field
  "Which connection field each per-provider credential setting configures: setting keyword -> [conn-key field]."
  (into {}
        (mapcat (fn [[conn-key {:keys [settings]}]]
                  (map (fn [[field {:keys [setting]}]] [setting [conn-key field]]) settings)))
        single-provider-settings))

(defn single-provider-setting-value
  "What the per-provider credential setting `setting-kw` resolves to: the field on the connection its settings group
  configures — environment overlay and registry defaults included — or the environment value and registry default
  alone when no such connection exists.

  Backs those settings' getters, so code that has always read e.g. `llm-anthropic-api-key` keeps working now that
  the value lives on the connection list."
  [setting-kw]
  (let [[conn-key field] (get setting->connection-field setting-kw)
        group-type       (:type (get single-provider-settings conn-key))
        {:keys [type config]} (connection conn-key)]
    (if (= type group-type)
      (get (with-field-defaults type config) field)
      (or (u/trimmed-string (setting/env-var-value setting-kw))
          (get (with-field-defaults group-type {}) field)))))

(defn- base-url-change-refusal
  "The message and error code refusing a base URL change that carries secrets the caller did not supply."
  [type-name {:keys [env-secret? legacy-setting?]}]
  [(cond
     env-secret?
     ;; the message names the variable because the operator can change only that. A create has no base URL of its
     ;; own to change.
     (tru "This connection''s credentials come from environment variables, so its base URL has to as well. Set {0}."
          (get (connection-env-vars type-name) :base-url "the matching base URL variable"))

     legacy-setting?
     (tru "Use the provider connection settings to change the base URL and enter the credentials again.")

     :else
     (tru "Enter this connection''s credentials again to point it at a different base URL."))
   :llm-base-url-change-requires-credentials])

(defn- routing-change-refusal
  "The message and error code refusing a change to the routing field `field` that carries secrets the caller did not
  supply."
  [type-name field {:keys [env-secret? legacy-setting?]}]
  (let [label (str (:label (field-descriptor type-name field)))]
    [(cond
       env-secret?
       (if-let [env-var (get (connection-env-vars type-name) field)]
         (tru "This connection''s credentials come from environment variables, so its {0} has to as well. Set {1}."
              label env-var)
         (tru "This connection''s credentials come from environment variables, so its {0} cannot be changed here."
              label))

       legacy-setting?
       (tru "Use the provider connection settings to change the {0} and enter the credentials again." label)

       :else
       (tru "Enter this connection''s credentials again to change where its requests go."))
     :llm-routing-change-requires-credentials]))

(defn assert-routing-change-authorized!
  "Reject a change to where a connection's requests go while it carries a secret that the API caller did not freshly
  supply. The fields that decide where they go are the base URL and the type's `:routing-fields`.

  `old-config` and `new-config` are the effective configs before and after the edit, including environment overlays;
  registry defaults and normalization are applied here before comparing them. `submitted-config` is the unmerged
  client input, so an omitted secret or one echoed back masked does not count as fresh. `env-fields` names values the
  client cannot re-supply and gets a more actionable error. `legacy-setting?` says the caller is a
  one-setting-at-a-time API that cannot submit the field and credentials together."
  ([type-name old-config new-config submitted-config env-fields]
   (assert-routing-change-authorized! type-name old-config new-config submitted-config env-fields nil))
  ([type-name old-config new-config submitted-config env-fields {:keys [legacy-setting?]}]
   (let [old-config      (with-field-defaults type-name old-config)
         new-config      (with-field-defaults type-name new-config)
         secret-keys     (secret-field-keys type-name)
         carried-secrets (filter #(u/trimmed-string (get new-config %)) secret-keys)
         env-fields      (set env-fields)
         fresh-secret?   (fn [field]
                           (and (not (contains? env-fields field))
                                (typed-value submitted-config field)))
         missing-secrets (remove fresh-secret? carried-secrets)
         changed-field   (some #(when (not= (get old-config %) (get new-config %)) %)
                               (routing-field-keys type-name))]
     (when (and changed-field (seq missing-secrets))
       (let [context              {:env-secret?     (some env-fields missing-secrets)
                                   :legacy-setting? legacy-setting?}
             [message error-code] (if (= :base-url changed-field)
                                    (base-url-change-refusal type-name context)
                                    (routing-change-refusal type-name changed-field context))]
         (throw (ex-info message
                         {:status-code   400
                          :api-error     true
                          :error-code    error-code
                          :field         changed-field
                          :secrets       (mapv name missing-secrets)
                          :response/keys #{:field}})))))))

(defn- assert-credential-write-authorized!
  "Reject adding a secret to a connection sitting on a base URL this API cannot show the caller.

  [[assert-routing-change-authorized!]] binds the two together from the base URL's side. This is the other side:
  the per-provider settings write one field at a time, so a credential entered here arrives with no sight of where
  it will be sent. The connection settings submit the whole connection, base URL included, so they are where a
  connection on a custom URL takes its credentials.

  A base URL the environment supplies is not this check's to judge: [[assert-credentials-not-captured!]]
  refuses a credential typed for a connection the environment points elsewhere, and lets it through on a
  type in [[env-base-url-shadowing-types]]."
  [type-name field {:keys [config env-fields]}]
  (when (contains? (secret-field-keys type-name) field)
    (let [base-url (:base-url (with-field-defaults type-name config))]
      (when (and base-url
                 (not= base-url (:base-url (with-field-defaults type-name {})))
                 (not (contains? (set env-fields) :base-url)))
        (throw (ex-info (tru "This connection has its own base URL. Use the provider connection settings to enter its credentials.")
                        {:status-code   400
                         :api-error     true
                         :error-code    :llm-credential-change-requires-connection-settings
                         :field         field
                         :response/keys #{:field}}))))))

(defn set-single-provider-setting!
  "Write `new-value` for the per-provider credential setting `setting-kw` into the connection its settings group
  configures, creating the connection when a non-blank value arrives for one that does not exist yet; blank clears
  the field. Values are checked against the field's own registry validation, the way the settings' old setters did.

  Backs those settings' setters, so `config.yml` provisioning and code that has always written the setting keep
  working now that the value lives on the connection list."
  [setting-kw new-value]
  (let [[conn-key field] (get setting->connection-field setting-kw)
        group-type       (:type (get single-provider-settings conn-key))
        value            (u/trimmed-string new-value)
        stored           (stored-connections)
        idx              (first (keep-indexed (fn [i conn] (when (= conn-key (:key conn)) i)) stored))
        live             (connection conn-key)]
    (when (and idx (not= group-type (:type (nth stored idx))))
      (throw (ex-info
              (tru "This connection is for a different provider. Use the provider connection settings to change it.")
              {:status-code 400
               :api-error   true
               :error-code  :llm-setting-connection-type-mismatch})))
    ;; a client echoing back the mask [[metabase.settings.core/obfuscate-value]] handed it is not entering a new
    ;; value, the same way [[metabase.settings.core/set!]] treats sensitive settings. Both forms are checked: the
    ;; mask of a newline-terminated secret (a JSON key file) matches only untrimmed, while a mask that picked up
    ;; padding in transit matches only trimmed
    (if (or (setting/obfuscated-value? new-value)
            (setting/obfuscated-value? value))
      (log/infof "Attempted to set %s to an obfuscated value. Ignoring change." (name setting-kw))
      (do
        (when (request.current/current-request)
          (if (some #{field} (routing-field-keys group-type))
            (do
              (when (and (= field :base-url) (contains? (:env-fields live) field))
                ;; Persisting an inert value underneath the environment overlay would make it live if the operator
                ;; later removed that variable, carrying any stored credentials to a URL the API caller planted
                ;; earlier.
                (throw (ex-info (tru "This connection''s base URL comes from an environment variable. Change it there.")
                                {:status-code   400
                                 :api-error     true
                                 :error-code    :llm-base-url-is-env-managed
                                 :field         :base-url
                                 :response/keys #{:field}})))
              (let [current-config (or (:config live) {})
                    new-config     (if value
                                     (assoc current-config field value)
                                     (dissoc current-config field))]
                (assert-routing-change-authorized! group-type current-config new-config {field value}
                                                   (:env-fields live) {:legacy-setting? true})))
            (when value
              (assert-credential-write-authorized! group-type field live)
              ;; with nothing stored yet, the connection this write creates, which runs on the default base URL
              ;; until something moves it
              (assert-credentials-not-captured! (if idx
                                                  (nth stored idx)
                                                  {:key conn-key :type group-type :config {}})
                                                {field value}
                                                (env-overlay-config conn-key group-type)))))
        (when value
          (validate-config-field! group-type field {field value}))
        (cond
          idx   (set-connections! (update-in stored [idx :config]
                                             (fn [config]
                                               (if value (assoc config field value) (dissoc config field)))))
          value (set-connections! (conj stored {:key    conn-key
                                                :type   group-type
                                                :name   (str (:label (provider-type group-type)))
                                                :config {field value}})))))))

;;; -------------------------------------------------- Redaction ----------------------------------------------------

(defn- secret-or-unknown-field-keys
  "The config keys to treat as secret for `type-name`, given `config`: the registry's secret fields, or — for a
  type the registry does not know, which a hand-written `llm-providers` can hold — every key, because nothing says
  which of them are credentials."
  [type-name config]
  (if (provider-type type-name)
    (secret-field-keys type-name)
    (set (keys config))))

(defn redact
  "Mask a connection's secret fields so it can be returned over the API."
  [{:keys [type config] :as conn}]
  (update conn :config
          (fn [config']
            (reduce (fn [config' field-key]
                      (cond-> config'
                        (u/trimmed-string (get config' field-key))
                        (update field-key setting/obfuscate-value)))
                    (or config' {})
                    (secret-or-unknown-field-keys type config)))))

(defn connection-secret-values
  "The value of each secret field of each of `connections`, a decoded value of the `llm-providers` setting: the fields
  that [[redact]] masks."
  [connections]
  (into []
        (mapcat (fn [{:keys [type config]}]
                  (filter string? (map #(get config %) (secret-or-unknown-field-keys type config)))))
        connections))

(defn merge-config
  "Layer a client-supplied `config` over the `existing` one, keeping the stored secret whenever the client echoed
  back the mask [[redact]] handed it. Sending an explicitly blank value still clears the field."
  [type-name existing config]
  (reduce (fn [merged field-key]
            (cond-> merged
              (setting/obfuscated-value? (get config field-key))
              (assoc field-key (get existing field-key))))
          (merge existing config)
          (secret-or-unknown-field-keys type-name existing)))
