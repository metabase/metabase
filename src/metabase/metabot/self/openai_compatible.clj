(ns metabase.metabot.self.openai-compatible
  "Adapter for any server that implements OpenAI's Chat Completions API with tool calling.

  It is vLLM's adapter under its own name and messages: the same request body less its `temperature`, stream
  translation, timeouts and connect-time checks (see [[vllm/server]]). The connection names its model, so connecting
  checks that model whether or not the server lists it, and reads the server's `/models` only for a context window."
  (:require
   [clojure.string :as str]
   [metabase.metabot.self.adapter :as adapter]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.self.core :as core]
   [metabase.metabot.self.openai.chat-completions :as chat-completions]
   [metabase.metabot.self.vllm :as vllm]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- without-gateway-prefix
  "The lower-case `model` ID, less a gateway's prefix when a Claude model's ID follows it.
  `bedrock/global.anthropic.claude-opus-5-5` gives `claude-opus-5-5`."
  [model]
  ;; Only `/` and `.` end a prefix: `qwen3-14b-claude-opus-5.5-distill` is not a Claude model.
  ;; Databricks names its own endpoints `databricks-claude-opus-5-5`.
  ;; The match is greedy because a gateway's own name can start with `claude-` too.
  (str/replace (u/lower-case-en model) #"^(?:.*[/.])?(?:databricks-)?(?=claude-)" ""))

(defn- rejects-forced-calls?
  "Whether `model` is a Claude model that rejects a forced tool call."
  [model]
  (not (claude/model-supports-forced-tool-choice? (without-gateway-prefix model))))

(def ^:private smallest-context-window
  "The context window, in tokens, assumed for a Claude model that [[claude/context-window-tokens]] doesn't know."
  200000)

(defn- context-window-tokens
  "The context window of the Claude model with this `[family major minor]` version."
  [[family major minor]]
  ;; Looked up by version, because gateways also write `claude-haiku-4.5` and `claude-haiku-4-5-20251001-v1`.
  (or (claude/context-window-tokens (cond-> (str "claude-" family "-" major)
                                      (pos? minor) (str "-" minor)))
      smallest-context-window))

(defn- default-max-tokens
  "The `max_tokens` for a call with `opts` whose caller gives none, or nil to send none.

  Anthropic's API requires one, and some gateways, such as Portkey, pass the request on without adding it.
  Others, such as OpenRouter, reject one that does not fit the context window with the prompt, so a long chat gets
  none."
  [{:keys [model] :as opts}]
  (let [[_family major :as version] (some-> model without-gateway-prefix claude/claude-model-version)]
    ;; some models before Claude 4 reject a cap this high
    (when (and major
               (>= major 4)
               (<= (+ (chat-completions/estimated-prompt-tokens (chat-completions/request-body opts))
                      core/chat-max-output-tokens)
                   (context-window-tokens version)))
      core/chat-max-output-tokens)))

(def ^:private server
  (vllm/server
   {:slug           "openai-compatible"
    :display-name   "OpenAI-compatible"
    :errors         {401 #(tru "The server did not accept the API key")
                     404 #(tru "The server has no Chat Completions endpoint at this base URL, or no model with this ID")}}
   {:base-url-missing        #(tru "No base URL is set for this OpenAI-compatible connection")
    :model-missing           #(tru "No model ID is set for this OpenAI-compatible connection")
    :unreachable             #(tru "Could not reach the server at {0}. Check that it is running and that the base URL is correct." %)
    :context-too-small       #(tru "{0} has a {1} token context window, which is too small for Metabot. It needs at least {2}." %1 %2 %3)
    :reasoning-as-text       #(tru "{0} writes its reasoning into its answers, where it would show up in Metabot''s replies. Use a model or server setting that returns reasoning separately." %)
    :invalid-tool-arguments  #(tru "{0} returned a tool call whose arguments are not valid JSON. Check that the server supports tool calling for this model." %)
    :answered-with-text      #(tru "{0} answered with text instead of calling a tool. Check that the server supports tool calling for this model." %)
    :forced-call-ignored     #(tru "This model runs on Ollama, which ignores a forced tool call. Add an Ollama provider instead.")
    :connection-test-timeout #(tru "The server did not answer the connection test within {0}ms. A server this slow to answer a short prompt can''t run Metabot." %)
    :request-timeout         #(tru "The server did not respond within {0}ms. Check that it is not overloaded." %)
    :stopped-responding      #(tru "The server stopped responding after {0}ms. Try again, or use a faster model." %)
    :interrupted             #(tru "The connection to the server was interrupted before the response finished.")}
   ;; a server that fixes the temperature per model rejects any other value: Moonshot takes only 1, and Claude 4.7
   ;; and later reject anything below 1 through Anthropic's compatibility layer
   {:temperature?          false
    :allow-unforced?       true
    :rejects-forced-calls? rejects-forced-calls?}))

(def ^:private provider (:provider server))

(defn- catalog-entry
  "The server's `/models` entry for `model`, reduced to what [[vllm/preflight!]] reads.

  The context window goes under vLLM's `max_model_len`, whether the server publishes it under that name or as
  `context_length`, as OpenRouter does. A server with no model list, or one that omits the model, publishes no
  window, and the window goes unchecked."
  [req model]
  (let [entry (try
                (->> (adapter/request! provider (assoc req :method :get :path "/models" :as :json))
                     :body
                     :data
                     (u/seek #(= model (:id %))))
                (catch Exception _
                  nil))]
    {:id            model
     :max_model_len (or (:max_model_len entry) (:context_length entry))}))

(mu/defn list-models :- adapter/ModelListing
  "List the one model the connection names.

  `:probe?` also runs [[vllm/preflight!]] against it and reports whether it reasons and takes forced tool calls as
  `:connection-info`, for the connect path to store on the connection."
  ([] (list-models {}))
  ([{:keys [credentials ai-proxy? model probe?]} :- adapter/ListOpts]
   (adapter/reject-ai-proxy! provider ai-proxy?)
   (let [req    {:credentials credentials :ai-proxy? ai-proxy?}
         probed (when probe?
                  (vllm/preflight! server req (catalog-entry req model)))]
     (cond-> {:models (if model [{:id model :display_name model}] [])}
       ;; both always, so that an edit that changes the model replaces what the last one recorded
       probed (assoc :connection-info
                     {vllm/reasoning-config-key (str (:reasoning? probed))
                      :forced-tool-calls        (str (:forced-tool-calls? probed))})))))

(mu/defn streams-reasoning? :- :boolean
  "Registry capability: whether the connection's model streams its reasoning.

  A connection saved through the providers API recorded the answer when it connected (see
  [[vllm/reasoning-config-key]]). One configured by environment variables never ran that check, so it counts as
  reasoning, and the chat shows whatever reasoning arrives."
  [{:keys [credentials]} :- adapter/ResolvedRef]
  (or (vllm/reasoning-connection? credentials)
      (not (contains? credentials vllm/reasoning-config-key))))

(defn openai-compatible->aisdk-chunks-xf
  "Translate an OpenAI-compatible server's Chat Completions chunks into AI SDK v5 protocol chunks.

  The same translation as vLLM's, with reasoning tokens that a server reports next to `completion_tokens` counted
  as output."
  []
  (comp (map chat-completions/count-reasoning-as-output)
        (vllm/vllm->aisdk-chunks-xf)))

(defn- invalid-request?
  "Whether `e` is the server's refusal of the request itself, as opposed to a rate limit or an outage."
  [e]
  (contains? #{400 422} (:status (ex-data e))))

(defn- request-with-default-cap
  "Send `opts` with the default `max-tokens`, and once more without it when the server refuses the request.

  The default is a guess: a server can allow less output, serve a smaller context window than Anthropic does, or
  count more tokens in the prompt than we estimate."
  [opts max-tokens]
  (try
    (vllm/server-raw server (assoc opts :max-tokens max-tokens))
    (catch ExceptionInfo e
      (when-not (invalid-request? e)
        (throw e))
      (log/debugf "Sending the request to %s again without max_tokens" (:model opts))
      (try
        (vllm/server-raw server opts)
        (catch ExceptionInfo e2
          ;; the first refusal has the real reason when the server also needs a `max_tokens`
          (throw (if (invalid-request? e2) e e2)))))))

(defn openai-compatible
  "Call an OpenAI-compatible server's Chat Completions API, return AISDK stream."
  [{:keys [max-tokens] :as opts}]
  (let [default-cap (when-not max-tokens (default-max-tokens opts))]
    (eduction (openai-compatible->aisdk-chunks-xf)
              (chat-completions/usage-once
               (if default-cap
                 (request-with-default-cap opts default-cap)
                 (vllm/server-raw server opts))))))
