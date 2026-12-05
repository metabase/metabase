(ns metabase.metabot.agent.messages
  "Message formatting and history construction for the agent loop.

  The agent stores conversation history as AISDK parts — the format-neutral
  internal representation used throughout the agent loop.  Each LLM adapter
  is responsible for converting these parts into its own wire format (Claude
  messages, Chat Completions messages, OpenAI Responses input items, etc.)."
  (:require
   [clojure.string :as str]
   [metabase.metabot.agent.memory :as memory]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.agent.user-context :as user-context]
   [metabase.metabot.self.core :as self.core]
   [metabase.metabot.skills :as skills]
   [metabase.util.json :as json]
   [metabase.util.log :as log]))

;;; ──────────────────────────────────────────────────────────────────
;;; Input message → AISDK part normalisation
;;; ──────────────────────────────────────────────────────────────────

(defn- normalize-role
  "Normalize role to keyword for comparison.
  Handles both keyword roles (:user) and string roles (\"user\")."
  [role]
  (if (keyword? role)
    role
    (keyword role)))

(defn- decode-arguments-json
  "Decode the tool call arguments JSON string `s`, or return `s` unchanged when it is not valid JSON."
  [s]
  (try
    (json/decode s)
    (catch Exception e
      (log/warnf "Failed to decode tool call arguments: %s" (ex-message e))
      s)))

(defn- decode-tool-arguments
  "Decode tool call arguments, with keyword argument names at the top level only.

  The JSON string `{\"query\": {\"stages\": []}}` becomes `{:query {\"stages\" []}}`, the shape the stream parser gives.
  A map gets the same shape: `{\"query\" {:stages []}}` becomes `{:query {\"stages\" []}}`. A string that is not valid
  JSON comes back unchanged."
  [arguments]
  (let [decoded (cond-> arguments
                  (string? arguments) decode-arguments-json)]
    (cond-> decoded
      (map? decoded) (-> (update-keys keyword) self.core/stringify-nested-keys))))

(defn- tool-result-content
  "Normalise tool result content to a string suitable for :tool-output."
  [content]
  (cond
    (string? content) content
    (map? content)    (or (:output content) (pr-str content))
    :else             (str content)))

;; TODO (Sanya 2026-02-17): when we will use stored messages for context for AI agents we should be able to
;; simplify (or even drop) this significantly if we're storing in the same AISDK parts format.
(defn input-message->parts
  "Convert an input message (from the frontend / API) into a sequence of AISDK parts.

  Supported input shapes:
    {:role :user,      :content \"...\"}
    {:role :assistant, :content \"...\"}
    {:role :assistant, :content \"...\", :tool_calls [...]}
    {:role :assistant, :content [{:type \"tool_use\" ...}]}
    {:role :tool,      :tool_call_id \"...\", :content \"...\"}
    {:role :tool,      :tool_call_id \"...\", :content \"...\", :is_error true}
    {:role :tool,      :tool_call_id \"...\", :content \"...\", :is_error true, :error {:class ... :code ...}}

  Returns a sequence of AISDK parts (may be >1 for messages with tool calls)."
  [{:keys [content tool_calls] :as msg}]
  (let [role (normalize-role (:role msg))]
    (case role
      :user
      ;; User messages that contain tool_result content blocks (pre-formatted
      ;; from conversation history) are expanded into :tool-output parts.
      (if (and (sequential? content)
               (every? #(= "tool_result" (:type %)) content))
        (mapv (fn [{:keys [tool_use_id content]}]
                {:type   :tool-output
                 :id     tool_use_id
                 :result {:output (tool-result-content content)}})
              content)
        [{:role :user :content (if (sequential? content)
                                 ;; Mixed content blocks: join text parts
                                 (->> content
                                      (filter #(= "text" (:type %)))
                                      (map :text)
                                      (apply str))
                                 (or content ""))}])

      :assistant
      ;; Assistant messages may have text, tool_use content blocks, or
      ;; OpenAI-style :tool_calls.  Normalise all into AISDK parts.
      (let [ ;; Extract text — either plain string or from content blocks
            text        (cond
                          (string? content)     content
                          (sequential? content) (let [texts (->> content
                                                                 (filter #(= "text" (:type %)))
                                                                 (map :text))]
                                                  (when (seq texts) (apply str texts))))
            ;; Extract tool calls — from content blocks or :tool_calls key
            tool-inputs (cond
                          (sequential? content)
                          (->> content
                               (filter #(= "tool_use" (:type %)))
                               (mapv (fn [{:keys [id name input]}]
                                       {:type      :tool-input
                                        :id        id
                                        :function  name
                                        :arguments (decode-tool-arguments input)})))

                          (seq tool_calls)
                          (mapv (fn [{:keys [id name arguments]}]
                                  {:type      :tool-input
                                   :id        id
                                   :function  name
                                   :arguments (decode-tool-arguments arguments)})
                                tool_calls))]
        (cond-> []
          text                (conj {:type :text :text text})
          (seq tool-inputs)   (into tool-inputs)))

      :tool
      [{:type   :tool-output
        :id     (:tool_call_id msg)
        :result (cond-> {:output (tool-result-content content)}
                  ;; The Claude and Gemini adapters mark a result with `:error` as failed. The OpenAI
                  ;; Responses and Chat Completions adapters send only its text. A message with no
                  ;; `:error` comes from a row with no valid class and code of the failure, such as an
                  ;; older row. In a later turn the model can try again, so that failure is recoverable.
                  (:is_error msg) (assoc :error (or (:error msg)
                                                    {:class :recoverable :code ::replayed-failure})))}]

      ;; system — pass through as-is (not really an AISDK part, but adapters
      ;; handle it separately via the :system option anyway)
      :system
      [{:role :system :content content}]

      ;; Fallback
      (do
        (log/warn "Unknown message role, passing through" {:role role})
        [{:role role :content content}]))))

;;; ──────────────────────────────────────────────────────────────────
;;; History construction
;;; ──────────────────────────────────────────────────────────────────

(defn- sent-part?
  "Whether a request sends `part`. No request sends text that is only whitespace: it adds nothing for the model, and
  some providers reject it. The steps of this turn and the history of earlier turns both leave it out here, before
  they go into a request, so the next turn's request starts with the bytes that this turn sent."
  [part]
  (not (and (= :text (:type part)) (str/blank? (:text part)))))

(defn- step->parts
  "Extract AISDK parts from a step, filtering out non-message types."
  [step]
  (->> (:parts step)
       (filter #(#{:text :tool-input :tool-output :reasoning} (:type %)))))

(defn steps->parts
  "The AISDK parts of agent `steps` that a request sends, in order."
  [steps]
  (into [] (comp (mapcat step->parts) (filter sent-part?)) steps))

(defn- later-turn-context
  "The template variables of a later turn's `<context>` block: the current time and what the user is viewing."
  [context]
  ;; The history replays the block of each earlier turn, and that block can name an item that the user no longer
  ;; views. So this block always says something about what the user views now, also when it cannot describe the item:
  ;; the formatted text is blank when every item fails to format or the user cannot read it.
  (let [viewing-text (when (seq (:user_is_viewing context))
                       (user-context/format-viewing-context context))]
    (assoc (user-context/time-context context)
           :viewing_context
           (cond
             (empty? (:user_is_viewing context)) "The user is not looking at any item now."
             (str/blank? viewing-text)           "The user is looking at an item that cannot be described now."
             :else                               viewing-text))))

(defn render-context-block
  "The `<context>` block for the most recent input message, rendered from `context`, as `{:block <block> :full?
  <whether it holds all of the context>}`, or nil when that message is not the user's. The agent renders it once per
  turn and keeps it in memory (see [[memory/set-context-block]]).

  When `full?` is true (the default), the block holds all of the context: the current time, the user and the
  glossary, what the user is viewing, and the recent views. It reads the app DB. The result is `:full?` only when the
  block holds the user information.

  When `full?` is false, the block holds only the date lines (see [[user-context/time-context]]) and what the user is
  viewing. When the user views no item, or no viewed item can be described, it says so.

  The web chat stores and replays the block. It sends a full block on each turn where
  `metabase.metabot.persistence/replays-full-context?` is false, for example on the first turn of a conversation.
  Slack Metabot stores the block, does not replay it, and sends a full block on every turn."
  ([context memory]
   (render-context-block context memory true))
  ([context memory full?]
   (when (= :user (:role (last (memory/get-input-messages memory))))
     ;; The history replays the full block of an earlier turn, and the rest of the context does not change
     ;; materially from turn to turn. So a later turn sends less. A full block without the user information does not
     ;; count as full, so that the next turn sends one again.
     (if full?
       (let [template-context (user-context/enrich-context-for-template context)]
         {:block (prompts/context-injection template-context)
          :full? (some? (:current_user_info template-context))})
       {:block (prompts/context-injection (later-turn-context context))
        :full? false}))))

(defn- messages-with-injected-context
  "Returns messages from memory with the turn's `<context>` block put before the most recent one. The block is the
  one memory keeps, or one rendered from `context` when memory keeps none."
  [context memory]
  (let [all-messages (vec (memory/get-input-messages memory))
        block        (if (memory/context-block-rendered? memory)
                       (memory/context-block memory)
                       (:block (render-context-block context memory)))]
    (cond-> all-messages
      block (update (dec (count all-messages)) update :content #(str block %)))))

(defn dialect-preload
  "The parts that preload the SQL dialect skill of the engine the user views in `context`, or [] when the turn sends
  none.

  `tools` is the active tool registry (name -> tool). The skill is preloaded only when it contains a SQL-writing
  tool: the dialect body is SQL-writing guidance, and a profile without those tools (e.g. `:embedding_next` with the
  native editor open in a full-app embed) has no tool that could act on it.

  `preloaded-skill-ids` holds the ids, as strings, of the dialect skills that the replayed history has already
  preloaded. A skill in it is not preloaded again: the history holds it, and a second copy would change the prefix
  that later turns replay. nil counts as an empty set."
  [context tools preloaded-skill-ids]
  (let [parts     (if (prompts/sql-generation-tools? tools)
                    (skills/dialect-preload-parts (user-context/extract-sql-dialect context))
                    [])
        skill-ids (get-in (first parts) [:arguments :ids])]
    (if (some (set preloaded-skill-ids) skill-ids)
      []
      parts)))

(defn build-message-history
  "Build the conversation history as a flat sequence of AISDK parts.

  Injects the context into the most recent user message.

  Returns a vector of items that are either:
  - `{:role :user, :content \"...\"}` for user messages
  - `{:type :text, :text \"...\"}` for assistant text
  - `{:type :tool-input, :id ..., :function ..., :arguments ...}` for tool calls
  - `{:type :tool-output, :id ..., :result ...}` for tool results

  After the input messages come the parts of the SQL dialect preload: the ones memory keeps (see
  [[memory/set-dialect-preload]]), or, when memory has kept no preload for this turn (see
  [[memory/dialect-preload-rendered?]]), [[dialect-preload]] of `context` and `tools`. An empty kept preload is
  used as is. The 2-arity has no tools, so it preloads only what memory keeps.

  Each LLM adapter converts this to its own wire format."
  ([context memory]
   (build-message-history context memory nil))
  ([context memory tools]
   (let [input-messages (messages-with-injected-context context memory)
         steps          (memory/get-steps memory)
         input-parts    (into [] (comp (mapcat input-message->parts) (filter sent-part?)) input-messages)
         step-parts     (steps->parts steps)
         ;; Preload the active SQL dialect (if any) as a synthetic load_skill
         ;; tool-call/result pair. It is placed after the input messages (so the
         ;; first message is still the user's) and before this turn's steps, which
         ;; keeps it below the system cache breakpoint. The web chat stores it before
         ;; the turn's first step, so later turns replay it at this position.
         preload-parts  (if (memory/dialect-preload-rendered? memory)
                          (memory/dialect-preload memory)
                          (dialect-preload context tools nil))
         result         (vec (concat input-parts preload-parts step-parts))]
     (log/info "Building message history"
               {:input-message-count (count input-messages)
                :step-count          (count steps)
                :preload-parts       (count preload-parts)
                :total-parts         (count result)})
     result)))

;;; ──────────────────────────────────────────────────────────────────
;;; System message
;;; ──────────────────────────────────────────────────────────────────

(defn system-prompt-inputs
  "The inputs of the system prompt for `context`, `profile` and `tools`, see [[prompts/system-prompt-inputs]]. The
  agent builds them once per turn: [[system-message]] renders the prompt from them, and the prompt fingerprint
  renders its own variants from the same values."
  [context profile tools]
  (let [profile-context (when-let [ctx-fn (:system-prompt-context profile)]
                          (ctx-fn context))]
    (prompts/system-prompt-inputs profile
                                  (merge {:unavailable_tools (not-empty (:unavailable-tools profile))}
                                         profile-context)
                                  tools
                                  (:capabilities context))))

(defn system-message
  "The system message `{:role \"system\" :content \"...\"}` for the `inputs` that [[system-prompt-inputs]] returns."
  [inputs]
  {:role    "system"
   :content (prompts/render-system-prompt-inputs inputs)})

(defn build-system-message
  "Build system message with templated prompt.

  Parameters:
  - context: Context map from API (with user_is_viewing, user_recently_viewed, etc.)
  - profile: Profile map with :prompt-template key. May carry a `:system-prompt-context` fn of the
    request context that returns extra, feature-specific template vars — this is how a profile
    injects its own system-prompt content without the generic agent knowing what it is.
  - tools: Tool registry map (name -> var)

  Returns message map with {:role \"system\" :content \"...\"}."
  [context profile tools]
  (system-message (system-prompt-inputs context profile tools)))
