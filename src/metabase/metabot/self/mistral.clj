(ns metabase.metabot.self.mistral
  "Mistral / Chat Completions adapter.

  Mistral exposes an OpenAI-compatible Chat Completions API.

  https://docs.mistral.ai/api/"
  (:require
   [metabase.metabot.self.adapter :as adapter]
   [metabase.metabot.self.core :as core]
   [metabase.metabot.self.openai.chat-completions :as chat-completions]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(def ^:private default-model "mistral-medium-3-5")

(def ^:private provider
  (adapter/provider
   {:slug              "mistral"
    :display-name      "Mistral"
    :error-fallback    #(tru "Mistral API error (HTTP {0})" %)
    :errors            {401 #(tru "Mistral API key expired or invalid")
                        404 #(tru "Mistral API endpoint was not found — check the base URL")
                        429 #(tru "Mistral has rate limited us")
                        500 #(tru "Mistral returned an internal server error")}}))

(def supported-models
  "Mistral models offered in the Metabot model picker, keyed by model id.
  `list-models` returns the intersection of this map with the `/models` catalog.

  `:thinking-only?` marks a model that rejects `reasoning_effort \"none\"` (see [[thinking-only-model?]]).
  `:temperature? false` marks a model that rejects a `temperature`; absent means it accepts one."
  {;; https://docs.mistral.ai/models/mistral-5-flash
   "mistral-5-flash"    {:display-name "Mistral 5 Flash"    :context-window 1048576 :thinking-only? true :temperature? false}
   ;; https://docs.mistral.ai/models/mistral-large-4-0
   "mistral-large-4-0"  {:display-name "Mistral Large 4"    :context-window 1048576 :thinking-only? true}
   "mistral-medium-3-5" {:display-name "Mistral Medium 3.5" :context-window 262144}})

(mu/defn context-window-tokens :- [:maybe :int]
  "The input context window for `model`, or nil when it isn't one we know.
  Catalog aliases (e.g. `mistral-medium-latest`) are not resolved."
  [model :- [:maybe :string]]
  (get-in supported-models [model :context-window]))

(defn reasoning-model?
  "Whether `model` streams thinking that our chain-of-thought UI renders.

  True exactly for the [[supported-models]] whitelist. Off-catalog models — including
  catalog aliases like `mistral-medium-latest`, which are not resolved, as with
  [[context-window-tokens]] — get no reasoning directive and the settings gate answers
  false for them; the server default sends no thinking either way."
  [model]
  (contains? supported-models (str model)))

(mu/defn streams-reasoning? :- :boolean
  "Registry capability. Mistral answers from the model name."
  [{:keys [model]} :- adapter/ResolvedRef]
  (reasoning-model? model))

(mu/defn- thinking-only-model? :- :boolean
  "Whether `model` always reasons, and so rejects `reasoning_effort \"none\"`.

  Mistral documents this for Large 4, whose lowest effort is `low`
  (https://docs.mistral.ai/inference/conversations/reasoning).
  For 5 Flash, OpenRouter's catalog lists reasoning as mandatory, with efforts `low`, `high` and `max`
  (https://openrouter.ai/api/v1/models)."
  [model :- [:maybe :string]]
  (boolean (get-in supported-models [(str model) :thinking-only?])))

(mu/defn- supports-temperature? :- :boolean
  "Whether `model` accepts a `temperature`: true unless its [[supported-models]] row says otherwise.

  Mistral 5 Flash answers any value but 1.0 with a 400 (error 3051): \"temperature is controlled by reasoning_effort
  for this model; omit it or use 1.0.\" (https://github.com/langchain-ai/langchain/issues/42541)."
  [model :- [:maybe :string]]
  (get-in supported-models [(str model) :temperature?] true))

(defn- whitelisted-id
  "The [[supported-models]] id that a `/models` catalog entry resolves to, or nil when unsupported.

  Each catalog entry has one `:id` and a list of `:aliases` (https://docs.mistral.ai/openapi.yaml, `BaseModelCard`).
  One model can have several names, and the catalog can list one entry for each name. Each of these entries gives
  the other names of the model in `:aliases` (`GET /v1/models`, probed 2026-10-13). Thus the whitelisted id can be
  the `:id` or an alias, and this function checks both. Several entries can resolve to the same id, and [[list-models]]
  removes the duplicates."
  [{:keys [id aliases]}]
  (some #(when (contains? supported-models %) %)
        (cons id aliases)))

(mu/defn list-models :- adapter/ModelListing
  "List the Mistral models supported by this adapter (see [[supported-models]]).

  Resolves catalog aliases rather than intersecting ids directly (see [[whitelisted-id]]), so this does not use
  the shared [[adapter/model-listing]].
  `:ai-proxy?` is not supported for Mistral and throws when true."
  ([] (list-models {}))
  ([opts :- adapter/ListOpts]
   {:models (->> (adapter/fetch-catalog provider opts)
                 (keep whitelisted-id)
                 distinct
                 sort
                 (mapv (fn [id]
                         {:id id :display_name (get-in supported-models [id :display-name])})))}))

(defn- think-message
  "The replayed assistant message for a coalesced in-turn :reasoning part.

  Mistral's reasoning docs instruct replaying think chunks with the assistant message —
  the \"Multi-turn conversations\" section of
  https://docs.mistral.ai/studio/conversations/reasoning: \"always replay the full assistant
  message (including ThinkChunk)\"; stripping them \"significantly degrades output quality\".
  The reconstructed chunk deliberately carries neither :closed — `closed false` is rejected
  on replay (error 3240; omission means closed) — nor the captured :signature: the model
  rejects any signature today (\"Signature is not supported for this model\", error 3051,
  probed 2026-09-01), so emission waits for Mistral to accept one; the capture side already
  delivers it in :provider-metadata when that day comes."
  [part]
  {:role    "assistant"
   :content [{:type "thinking" :thinking [{:type "text" :text (:text part)}]}]})

(def ^:private forced-tool-call-token-floor
  "Smallest `max_tokens` a forced tool call on a thinking-only model may be capped at.

  The reasoning of these models cannot be turned off, and it counts as output tokens.
  A small caller cap (the conversation-title path sends 512) could run out before the tool call is emitted.
  Same floor as the OpenRouter, Z.AI, Moonshot, vLLM and Google adapters."
  2048)

(mu/defn mistral-request-body
  "Build the Chat Completions request body for an LLM request.

  Mistral's Chat Completions dialect matches what [[chat-completions/request-body]] emits, except:

  - Mistral's strict request validation 422s (`Extra inputs are not permitted`) on `stream_options`; it is dropped
    here, and Mistral reports usage on the final streamed chunk without it.
  - Prompt caching is opt-in per request via `prompt_cache_key` (cache reads bill at 10% of the input price), so a
    `:prompt-cache-key` — the conversation id — is forwarded when present.
  - Whitelisted models get a `reasoning_effort` directive and replay their in-turn reasoning as think chunks
    (see [[think-message]]).
  - A [[thinking-only-model?]] gets \"low\" where the others get \"none\", and a `max_tokens` floor on forced tool
    calls (see [[forced-tool-call-token-floor]]).
  - `:temperature` is dropped for a model that rejects it (see [[supports-temperature?]]).

  A caller that names no `:max-tokens` gets [[core/chat-max-output-tokens]]."
  [{:keys [model prompt-cache-key reasoning? schema tool_choice max-tokens] :as opts
    :or   {model default-model reasoning? true}} :- core/LLMRequestOpts]
  ;; mistral-medium-3-5 accepts exactly "high" and "none" — the server 400s the other four
  ;; enum values, enumerating these two (probed 2026-09-01) — and its server default sends NO
  ;; thinking, so "high" is what makes reasoning exist at all: net-new completion tokens on
  ;; every chat turn (a trivial prompt went from 4 to 247). "none" on the structured path is
  ;; forward-protection should the server default ever change, not a change to today's
  ;; behavior. https://docs.mistral.ai/studio/conversations/reasoning
  (let [whitelisted?   (reasoning-model? model)
        thinking-only? (thinking-only-model? model)
        forced?        (or (some? schema) (= "required" (some-> tool_choice name)))
        ;; One binding gates both the "high" directive and the replay hook, so
        ;; they cannot desynchronize: with :reasoning? false or on the
        ;; structured path the hook is nil, which also strips :reasoning parts
        ;; from the replayed input, honoring the LLMRequestOpts contract.
        thinking?      (and whitelisted? reasoning? (not schema))]
    (-> (chat-completions/request-body
         (assoc opts :model model :max-tokens (or max-tokens core/chat-max-output-tokens))
         (when thinking? {:reasoning-part->message think-message}))
        (dissoc :stream_options)
        (cond-> (not (supports-temperature? model)) (dissoc :temperature)
                prompt-cache-key             (assoc :prompt_cache_key prompt-cache-key)
                whitelisted?                 (assoc :reasoning_effort (cond
                                                                        thinking?      "high"
                                                                        thinking-only? "low"
                                                                        :else          "none"))
                (and thinking-only? forced?) (update :max_tokens max forced-tool-call-token-floor)))))

(mu/defn mistral-raw
  "Perform a streaming request to the Mistral Chat Completions API.
  Opts map takes `:credentials` (`{:api-key ... :base-url ...}`) from the connection serving this request, and
  throws when they are missing.
  `:ai-proxy?` is not supported for Mistral and throws when true."
  [{:keys [model] :as opts
    :or   {model default-model}} :- core/LLMRequestOpts]
  (let [opts (assoc opts :model model)]
    (adapter/stream! provider opts
                     {:path "/chat/completions"
                      :body (mistral-request-body opts)})))

(def ^:private stop-reasons
  "Mistral adds `model_length` — the model's own context limit, a truncation just like `length` — and reports a
  mid-generation failure as a finish reason instead of an error event."
  (assoc chat-completions/stop-reasons
         "model_length" "length"
         "error"        "error"))

(defn- flatten-content-chunks
  "Splits a chunked-content SSE event into the flat events the shared translation understands.

  With reasoning on, Mistral streams `delta.content` as a vector of typed chunks — thinking
  deltas, then one transition event carrying both the closing think chunk and the first text
  chunk, then plain strings (probed 2026-09-01; `:closed` rides most mid-stream think deltas
  too, so chunk STRUCTURE, not flags, decides). The shared xf reads only flat
  `:reasoning`/`:content` strings and classifies content first, so the transition event must
  become two events, reasoning first. The synthetic reasoning event keeps the top-level
  :id/:model — :start is emitted from them — and carries nothing else; usage, finish_reason,
  and tool_calls stay on the content event.

  A think chunk's `signature` — defined for replay (ThinkChunk.signature in
  https://docs.mistral.ai/openapi.yaml) but never emitted by mistral-medium-3-5 today (probed
  2026-09-01) — is lifted out as ready-namespaced :reasoning_metadata for the shared xf to ride
  into provider metadata, ready for the day it appears; a signature-only think chunk still gets
  its synthetic event, since the closing chunk of a block is where a signature would ride.

  Chunk `:type` is optional in Mistral's OpenAPI spec, so dispatch is structural on the
  :thinking/:text keys; chunk kinds carrying neither (references, files, audio — at either
  nesting level) are dropped deliberately, like the parts the other adapters do not translate."
  [event]
  (let [content (get-in event [:choices 0 :delta :content])]
    (if-not (vector? content)
      [event]
      (let [thinking  (apply str (mapcat #(keep :text (:thinking %)) content))
            text      (apply str (keep :text content))
            signature (some :signature (filter :thinking content))]
        (cond-> []
          (or (seq thinking) signature)
          (conj (cond-> {:choices [{:delta (cond-> {}
                                             (seq thinking) (assoc :reasoning thinking)
                                             signature      (assoc :reasoning_metadata
                                                                   {:mistral {:signature signature}}))}]}
                  (:id event)    (assoc :id (:id event))
                  (:model event) (assoc :model (:model event))))

          true
          (conj (assoc-in event [:choices 0 :delta :content] text)))))))

(defn mistral->aisdk-chunks-xf
  "Translates Mistral Chat Completions streaming chunks into AI SDK v5 protocol chunks."
  []
  (comp (mapcat flatten-content-chunks)
        (chat-completions/chat-completions->aisdk-chunks-xf stop-reasons {:forward-reasoning? true})))

(defn mistral
  "Call the Mistral Chat Completions API, return AISDK stream."
  [& args]
  (let [raw (apply mistral-raw args)]
    (eduction (mistral->aisdk-chunks-xf) (chat-completions/usage-once raw))))
