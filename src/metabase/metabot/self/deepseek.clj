(ns metabase.metabot.self.deepseek
  "DeepSeek adapter, speaking DeepSeek's Anthropic-compatible Messages surface.

  Both surfaces DeepSeek serves hang off one host, so a single base URL covers them:

    - `POST {base-url}/anthropic/v1/messages` — Anthropic Messages API, the chat surface
    - `GET  {base-url}/models`                — OpenAI-style catalog, also the admin Connect round trip

  The Anthropic dialect is used rather than DeepSeek's Chat Completions surface because it is the
  only one that can carry reasoning back to us: [[metabase.metabot.self.claude]] already captures
  thinking blocks with their signatures and replays them, while the shared Chat Completions
  translation drops `reasoning_content` on the floor. Request bodies and stream translation are
  therefore delegated to `claude.clj`; this namespace owns auth, the catalog, errors, the thinking
  directive, and the SQL dialect preload, which it sends as user text (see [[preloads->user-text]]).

  https://api-docs.deepseek.com/guides/anthropic_api"
  (:require
   [clojure.string :as str]
   [metabase.metabot.self.adapter :as adapter]
   [metabase.metabot.self.claude :as claude]
   [metabase.metabot.self.core :as core]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(def ^:private default-model "deepseek-v4-pro")

(def ^:private anthropic-version "2023-06-01")

(def ^:private messages-path "/anthropic/v1/messages")

(def ^:private provider
  "`metabase.llm.api.provider`'s `provider-client-error?` surfaces any 4xx `:api-error` verbatim on the
  connection form, so the request-rejected statuses (400, 422) need messages that do not send admins hunting
  a key problem that does not exist. 402 is an exhausted account balance, which DeepSeek reports separately
  from rate limiting."
  (adapter/provider
   {:slug              "deepseek"
    :display-name      "DeepSeek"
    :error-fallback    #(tru "DeepSeek API error (HTTP {0})" %)
    :errors            {400 #(tru "DeepSeek rejected the request — check the model and request parameters")
                        401 #(tru "DeepSeek API key expired or invalid")
                        402 #(tru "DeepSeek account balance is exhausted")
                        403 #(tru "DeepSeek denied access — check the API key permissions")
                        404 #(tru "DeepSeek API endpoint or model was not found — check the base URL and model")
                        422 #(tru "DeepSeek rejected the request parameters")
                        429 #(tru "DeepSeek has rate limited us")
                        500 #(tru "DeepSeek returned an internal server error")
                        503 #(tru "DeepSeek is overloaded and is asking us to wait")}}))

(def supported-models
  "DeepSeek models offered in the Metabot model picker, keyed by model id.
  `list-models` returns the intersection of this map with the `/models` catalog."
  ;; Both models answer an overflow with "This model's maximum context length is 1048576 tokens" (probed
  ;; 2026-10-09, https://github.com/metabase/metabase/pull/83989). DeepSeek's docs state "1M"
  ;; (https://api-docs.deepseek.com/quick_start/pricing/).
  {"deepseek-flash"  {:display-name "DeepSeek Flash"  :context-window 1048576}
   "deepseek-v4-pro" {:display-name "DeepSeek V4 Pro" :context-window 1048576}})

(mu/defn context-window-tokens :- [:maybe :int]
  "The input context window for `model`, or nil when it isn't one we know."
  [model :- [:maybe :string]]
  (get-in supported-models [model :context-window]))

(def ^:private thinking-enabled-payload
  "Sent whenever thinking is allowed. Explicit rather than omitted: DeepSeek ignores an
  unrecognized `thinking.type` and leaves thinking on, so only the exact disable payload turns
  it off and an omitted directive is indistinguishable from a typo."
  {:type "enabled"})

(def ^:private thinking-disabled-payload
  {:type "disabled"})

(defn reasoning-model?
  "Whether `model` streams reasoning back to us. Every DeepSeek model we offer does, subject to the
  per-request suppression in [[thinking-enabled?]]."
  [model]
  (contains? supported-models model))

(mu/defn streams-reasoning? :- :boolean
  "Registry capability. DeepSeek answers from the model name."
  [{:keys [model]} :- adapter/ResolvedRef]
  (reasoning-model? model))

(mu/defn list-models :- adapter/ModelListing
  "List the DeepSeek models supported by this adapter (see [[supported-models]]).

  The `/models` catalog it intersects is OpenAI-style even though the chat surface is not, so the fail-closed
  extraction in [[adapter/fetch-catalog]] applies. It doubles as the credential round-trip behind the admin
  Connect button — it 401s on a bad key. Display names come from [[supported-models]]: DeepSeek catalog
  entries carry no `:name`.
  `:ai-proxy?` is not supported for DeepSeek and throws when true."
  ([] (list-models {}))
  ([opts :- adapter/ListOpts]
   (adapter/model-listing supported-models (adapter/fetch-catalog provider opts))))

;;; --------------------------------------------- The thinking contract ------------------------------------------
;;;
;;; DeepSeek validates thinking provenance over the *currently open turn* — everything after the
;;; last plain user message. Every assistant message there carrying a `tool_use` must also carry a
;;; thinking block, or hold a tool-call id minted by a thinking-enabled generation; one offending
;;; message 400s the whole request. `thinking {:type "disabled"}` bypasses the check entirely.

(defn- plain-user-message?
  "Whether `part` is a plain user message — the only thing that closes a turn. Tool results are
  user-role on the wire but do not close it."
  [part]
  (and (nil? (:type part))
       (contains? #{nil :user "user"} (:role part))))

(defn- open-turn-parts
  "The parts after the last plain user message."
  [input]
  (if-let [i (->> input
                  (keep-indexed (fn [i part] (when (plain-user-message? part) i)))
                  last)]
    (drop (inc i) input)
    input))

(def ^:private assistant-part-type?
  "Part types [[claude/parts->claude-messages]] renders as assistant-role content, and so merges
  into one message."
  #{:reasoning :text :tool-input})

(defn- signed-reasoning?
  "Whether `part` is a thinking block DeepSeek will accept back. A signature is the only
  provenance it recognizes: [[claude/parts->claude-messages]] also vouches for a part carrying
  `:redactedData`, but `redacted_thinking` is one of the block types DeepSeek does not support, and
  DeepSeek never emits one for us to replay."
  [part]
  (and (= :reasoning (:type part))
       (some? (get-in part [:provider-metadata :anthropic :signature]))))

(defn- unsigned-tool-call-in-open-turn?
  "Whether the open turn holds a tool call we cannot vouch for. Parts are grouped the way they merge
  onto the wire: a run of assistant-role parts becomes one message, and a run holding a `:tool-input`
  with no signed `:reasoning` is a message DeepSeek rejects. The SQL dialect preload never counts: it reaches
  this check as user text (see [[preloads->user-text]])."
  [input]
  (->> (open-turn-parts input)
       (partition-by (comp boolean assistant-part-type? :type))
       (some (fn [run]
               (and (some #(= :tool-input (:type %)) run)
                    (not-any? signed-reasoning? run))))
       boolean))

(defn- thinking-enabled?
  "Thinking is on unless the caller opted out, we are forcing a single structured-output tool call
  (`tool_choice {:type \"tool\"}` is rejected in thinking mode, unlike `{:type \"any\"}`), or the
  open turn carries a tool call with no signed reasoning to vouch for it."
  [{:keys [schema reasoning? input] :or {reasoning? true}}]
  (cond
    (not reasoning?)                         false
    (some? schema)                           false
    (unsigned-tool-call-in-open-turn? input) (do (log/debug "DeepSeek thinking disabled: unsigned tool call in the open turn")
                                                 false)
    :else                                    true))

;;; ------------------------------------------------ The dialect preload -------------------------------------------

(def ^:private preload-call-id-prefix
  "The start of the call id of a SQL dialect preload call. It is a copy of
  [[metabase.metabot.skills/preload-call-id-prefix]]: requiring that namespace here closes a load cycle."
  "skill_preload_")

(defn- preload-part?
  "Whether `part` is the call or the result of a SQL dialect preload."
  [part]
  (and (contains? #{:tool-input :tool-output} (:type part))
       (str/starts-with? (str (:id part)) preload-call-id-prefix)))

(defn- preload-text
  "The user text for the preload result `part`, in the shape of a `load_skill` result.

    {:id \"skill_preload_sql-dialect-postgresql\" :result {:output \"SQL rules…\"}}
    => \"<skill id=\\\"sql-dialect-postgresql\\\">\\nSQL rules…\\n</skill>\""
  [{:keys [id result]}]
  ;; the call id is the prefix plus the skill id ([[metabase.metabot.skills/dialect-preload-parts]])
  (format "<skill id=\"%s\">\n%s\n</skill>"
          (subs id (count preload-call-id-prefix))
          (core/tool-result-text result)))

(defn- preloads->user-text
  "`input` with each SQL dialect preload as user text in place of its call and result."
  [input]
  ;; The preload call has no signed reasoning, so as a tool call it turns thinking off in the open turn. As user text
  ;; it keeps thinking on, so the thinking mode stays the same between turns. A later turn replays the same text.
  ;; DeepSeek caches the thinking mode as part of the prompt prefix, so a change of mode misses the cache.
  (into []
        (keep (fn [part]
                (cond
                  (not (preload-part? part))    part
                  (= :tool-output (:type part)) {:role :user :content (preload-text part)}
                  :else                         nil)))
        input))

(mu/defn deepseek-request-body
  "Build the Anthropic Messages request body for an LLM request.

  DeepSeek's Anthropic surface accepts what [[claude/claude-request-body]] emits as-is, so the
  DeepSeek-specific work is small. The thinking directive must always be present: an omitted
  directive leaves thinking on. The SQL dialect preload goes as user text (see [[preloads->user-text]]).

  The three `cache_control` markers are inert here: DeepSeek lists the field among those it ignores
  and caches input prefixes on its own, with no request parameter to set. Hits are still reported,
  on the Anthropic-shaped `cache_read_input_tokens`.

  Where thinking is allowed this diverges from `claude-request-body` deliberately: DeepSeek accepts
  `tool_choice {:type \"any\"}` with thinking on, so the profiles that force a tool call keep their
  reasoning."
  [{:keys [model] :as opts
    :or   {model default-model}} :- core/LLMRequestOpts]
  (let [opts      (update opts :input preloads->user-text)
        thinking? (thinking-enabled? opts)]
    (cond-> (claude/claude-request-body
             (assoc opts
                    :model            model
                    :reasoning?       thinking?
                    :reasoning-config (when thinking? thinking-enabled-payload)))
      (not thinking?) (assoc :thinking thinking-disabled-payload))))

(mu/defn deepseek-raw
  "Perform a streaming request to the DeepSeek Anthropic Messages API.
  Opts map takes `:credentials` (`{:api-key ... :base-url ...}`) from the connection serving this request, and
  throws when they are missing.
  `:ai-proxy?` is not supported for DeepSeek and throws when true."
  [{:keys [model] :as opts
    :or   {model default-model}} :- core/LLMRequestOpts]
  (let [opts (assoc opts :model model)]
    (adapter/stream! provider opts
                     {:path    messages-path
                      :body    (deepseek-request-body opts)
                      :headers {"anthropic-version" anthropic-version}})))

(defn deepseek->aisdk-chunks-xf
  "Translates DeepSeek Anthropic Messages streaming events into AI SDK v5 protocol chunks."
  []
  (claude/claude->aisdk-chunks-xf))

(defn deepseek
  "Call the DeepSeek Anthropic Messages API, return AISDK stream."
  [& args]
  (let [raw (apply deepseek-raw args)]
    (eduction (deepseek->aisdk-chunks-xf) raw)))
