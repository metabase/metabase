(ns metabase.slackbot.streaming
  "Streaming AI responses to Slack using Slack's chat streaming API
   (startStream/appendStream/stopStream)."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.api.common :as api]
   [metabase.appearance.core :as appearance]
   [metabase.channel.slack :as channel.slack]
   [metabase.llm.provider :as llm.provider]
   [metabase.metabot.agent.core :as agent]
   [metabase.metabot.agent.memory :as memory]
   [metabase.metabot.agent.streaming :as agent.streaming]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.context :as metabot.context]
   [metabase.metabot.envelope :as metabot.envelope]
   [metabase.metabot.persistence :as metabot.persistence]
   [metabase.metabot.self :as metabot.self]
   [metabase.metabot.self.core :as self.core]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.usage :as metabot.usage]
   [metabase.permissions.core :as perms]
   [metabase.slackbot.channel :as slackbot.channel]
   [metabase.slackbot.client :as slackbot.client]
   [metabase.slackbot.events :as slackbot.events]
   [metabase.slackbot.persistence :as slackbot.persistence]
   [metabase.slackbot.query :as slackbot.query]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.string :as u.str])
  (:import
   (java.util.concurrent
    Callable
    ExecutionException
    ExecutorService
    Executors
    Future)))

(set! *warn-on-reflection* true)

(def ^:private viz-prefetch-pool-size
  "Maximum number of visualization rendering threads. Limits concurrent query execution
   during streaming so we don't overwhelm the QP or database connections."
  8)

(defonce ^:private ^ExecutorService viz-prefetch-executor
  (Executors/newFixedThreadPool viz-prefetch-pool-size (u/thread-factory "viz-prefetch-%d")))

(def ^:private slack-writer-await-timeout-ms
  "Maximum time to wait for the Slack writer agent to flush pending writes."
  (* 30 1000))

(def ^:private thinking-placeholder
  "Displayed while waiting for AI response. Excluded from history."
  "_Thinking..._")

(defn- ignore-msg?
  "True for messages that should be excluded from chat history."
  [msg]
  (and (slackbot.events/bot-message? msg)
       (or (= (:text msg) thinking-placeholder)
           (str/blank? (:text msg)))))

(defn- user-msg-content
  "What a user message contributes to the chat history: its text without the bot mention.
  A message with no other text names its attachments instead, or contributes nothing."
  [{:keys [text files]} bot-user-id]
  ;; The model rejects an empty user message, and a file shared on its own arrives with empty text.
  (let [content (slackbot.events/strip-bot-mention (or text "") bot-user-id)]
    (if-not (str/blank? content)
      content
      (when-let [names (seq (keep :name files))]
        (str "Attached files: " (str/join ", " names))))))

(defn- thread->bot-msg-ids
  "Slack message ids produced by our bot."
  [thread]
  (->> (:messages thread)
       (filter slackbot.events/bot-message?)
       (keep :ts)
       set))

(defn- thread->history
  "Convert a Slack thread to an ai-service history object.
   For user messages: uses Slack text (respects edits), strips bot mentions.
   For bot messages: merges tool calls/data from DB with text from Slack.
   This preserves tool history that Slack doesn't store while respecting edits."
  [thread bot-user-id conversation-id]
  (let [bot-msg-ids (thread->bot-msg-ids thread)
        msg-history (slackbot.persistence/message-history conversation-id bot-msg-ids)
        deleted-ids (slackbot.persistence/deleted-message-ids conversation-id bot-msg-ids)]
    (->> (:messages thread)
         (remove ignore-msg?)
         (remove (fn [{:keys [ts] :as msg}]
                   (and (slackbot.events/bot-message? msg)
                        (contains? deleted-ids ts))))
         (mapcat (fn [{:keys [ts text] :as msg}]
                   (if (slackbot.events/bot-message? msg)
                     ;; bot messages: merge on tool call info from db
                     (conj (get msg-history ts []) {:role :assistant :content text})
                     ;; user messages: user slack history instead to respect user edits
                     (when-let [content (user-msg-content msg bot-user-id)]
                       [{:role :user :content content}]))))
         vec)))

(defn- compute-capabilities
  "Compute capability strings for the current user based on their permissions."
  []
  (let [{:keys [can-create-queries can-create-native-queries]}
        (perms/query-creation-capabilities api/*current-user-id*)]
    (cond-> []
      can-create-queries        (conj "permission:save_questions")
      can-create-native-queries (conj "permission:write_sql_queries"))))

(defn- escape-slack-link-text
  "Escape characters that have structural meaning inside Slack mrkdwn links (`<URL|label>`)."
  [s]
  (-> s
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "|" "\u2502")))

(def ^:private image-alt-text-limit
  "Slack rejects an `image` block whose `alt_text` exceeds this many characters.
   Tighter than [[slackbot.channel/section-text-limit]], so a title can fit the section and still
   fail here.
   See https://docs.slack.dev/reference/block-kit/blocks/image-block."
  2000)

(defn- format-viz-title
  "Build the title text for a visualization message, combining the title with a link to the query.
   Returns nil when nothing is left to show, and never exceeds
   [[slackbot.channel/section-text-limit]]."
  [title link]
  (let [limit     slackbot.channel/section-text-limit
        full-link (when link (str (system/site-url) link))
        text      (cond
                    (and title full-link) (str "\ud83d\udcca <" full-link "|" (escape-slack-link-text title) ">")
                    title                 title
                    full-link             (str "\ud83d\udcca <" full-link "|Open in Metabase>")
                    :else                 nil)]
    ;; An adhoc `/question#<base64-query>` link can run past the section limit on its own, and Slack
    ;; then rejects the whole message (BOT-1606). A cut URL is a broken URL, so drop the link rather
    ;; than truncate it; with no title left, `viz-output->blocks` falls back to "Query results".
    (if (and text (> (count text) limit))
      (do
        ;; Either way the answer is the same elided title -- only what we report differs, because
        ;; with no link there is nothing to drop and the counter would overstate what happened.
        (if full-link
          (do
            (log/infof "[slackbot] viz title over limit, dropping query link (text_length=%d link_length=%d limit=%d)"
                       (count text) (count full-link) limit)
            (analytics/inc! :metabase-slackbot/viz-links-dropped))
          (log/infof "[slackbot] viz title over limit with no link to drop, eliding it (title_length=%d limit=%d)"
                     (count text) limit))
        (u.str/elide title limit))
      text)))

(defn- viz-output->blocks
  "Build blocks for a visualization to be included in the finalized stop-stream message."
  [{:keys [type content]} filename title link]
  (let [text (or (format-viz-title title link) "Query results")]
    (case type
      :table (let [title-block {:type "section"
                                :text {:type "mrkdwn" :text text}}
                   blocks      (into [title-block] content)]
               blocks)
      :image (let [{:keys [id]} (channel.slack/upload-file! content (str filename ".png"))
                   blocks      [{:type "section"
                                 :text {:type "mrkdwn" :text text}}
                                {:type       "image"
                                 :slack_file {:id id}
                                 ;; Plain text, so it is cut rather than elided -- no ellipsis to add.
                                 :alt_text   (or (some-> title (u.str/limit-chars image-alt-text-limit))
                                                 filename
                                                 "Visualization")}]]
               blocks))))

(def ^:private tool-friendly-names
  "Map of tool names to user-friendly gerund descriptions for slackbot profile tools."
  {"search"                   "Searching"
   "construct_notebook_query" "Building query"
   "list_available_fields"    "Finding available fields"
   "get_field_values"         "Getting field values"
   "static_viz"               "Running query"})

(def ^:private min-text-batch-size
  "Minimum characters to accumulate before considering a flush."
  250)

(def ^:private min-flush-interval-ms
  "Minimum milliseconds between consecutive text flushes to Slack.
   At Slack's rate limit of ~100 calls/minute, 600ms spacing leaves
   headroom for tool-update and other non-text API calls."
  600)

(def ^:private generic-error-message
  "Something went wrong. Please try again.")

(def ^:private no-response-copy
  "Shown when a turn left nothing to show: no streamed text, no tool progress and no visualization."
  "I wasn't able to generate a response. Please try again.")

(def ^:private no-response-block
  "[[no-response-copy]] as a muted aside, for a streamed DM reply that showed nothing.

   A block for the same reason as [[metabase.slackbot.channel/finish-reason-block]]: [[thread->history]]
   replays a bot message's text to the model as its own words, and this is Metabase speaking."
  {:type     "context"
   :elements [{:type "mrkdwn" :text (str "_" no-response-copy "_")}]})

(def ^:private provider-config-error-codes
  "Error codes that mean the LLM provider connection is misconfigured.

   Thrown by [[metabase.metabot.self/parse-provider-model]] and by the provider
   adapters' own setup validation; all deserve the same check-your-AI-settings copy."
  #{"llm-not-configured" "api-key-missing" "credentials-unavailable" "base-url-missing"
    "model-missing" "proxy-unsupported" "proxy-not-configured" "invalid-service-account-key"
    "not-a-service-account-key" "invalid-location" "project-id-required"
    "invalid-project-id" "invalid-model" "unsupported-model" "invalid-region"})

(defn- known-error-message
  "User-facing copy for a failure this namespace recognizes, or nil.

   Failures are recognized by error code, and permission denials also by the
   `:type :metabot/permission-denied` tag. `error` is a streamed `:error` part's
   payload or a thrown exception's ex-data; errors the agent loop caught nest their
   ex-data under `:data`. Only whitelisted markers get copy, and only the usage-limit
   and actionable provider-failure codes pass their server-authored message through:
   everything else, raw provider errors and permission keywords included, must stay out
   of shared Slack channels."
  [error]
  (let [code (some-> (or (:error-code error) (get-in error [:data :error-code])) name)]
    (cond
      (or (= code "permission_denied")
          (= :metabot/permission-denied (:type error))
          (= :metabot/permission-denied (get-in error [:data :type])))
      "You do not have permission to use the AI assistant."

      (#{"metabase_ai_managed_locked" "ai_usage_limit_reached"
         "ai_provider_billing" "ai_provider_rate_limit" "ai_provider_auth" "ai_provider_unavailable"} code)
      (:message error)

      ;; Not the web copy in `:message`: in Slack, the user continues in a new thread, not a new chat.
      (= code self.core/context-full-error-code)
      (tru "This conversation has reached its maximum length and can''t continue. Please start a new thread.")

      (provider-config-error-codes code)
      (format "The AI provider isn't configured correctly. Ask your %s admin to check the AI settings."
              (appearance/application-name))

      :else nil)))

(defn- error-message
  "[[known-error-message]] with the generic fallback applied."
  [error]
  (or (known-error-message error) generic-error-message))

(def ^:private text-block-separator
  "Put between two text blocks of one response, so that Slack shows them as two paragraphs."
  "\n\n")

(def ^:private leading-blank-lines
  "Whole lines with only spaces or tabs at the start of a text. A last line without a newline is not one of them."
  #"^(?:[ \t]*\r?\n)+")

(def ^:private trailing-blank-lines
  "The newlines at the end of a text, with the spaces or tabs between them."
  #"(?:\r?\n[ \t]*)+$")

(defn- split-trailing-blank-lines
  "Split `text` into its body and the [[trailing-blank-lines]] it ends with.

  Example: `\"Answer.\\n\\n\"` gives `[\"Answer.\" \"\\n\\n\"]`, and `\"Answer.\"` gives `[\"Answer.\" \"\"]`."
  [text]
  (let [tail (or (re-find trailing-blank-lines text) "")]
    [(subs text 0 (- (count text) (count tail))) tail]))

(defn- separate-text-blocks-xf
  "Transducer that puts a [[text-block-separator]] text part between two text blocks.

  It adds none when a tool call comes between the blocks, or when the text parts have no `:id`. Where it adds one, the
  blank lines at the end of the old block and at the start of the new block are dropped, so that the break shows once.
  To see them, it holds back the blank lines that end a text part until the next part. When no new block follows, it
  sends them unchanged: before the next text of the block, before a part that is not text (except reasoning, which
  Slack does not show), and at the end of the stream.

  Example: the parts `\"First \"` and `\"point.\\n\\n\"` of block `t1`, and `\"\\n\\nSecond point.\"` of block `t2`,
  show as `\"First point.\\n\\nSecond point.\"`."
  []
  (fn [rf]
    (let [last-text-id (volatile! nil)
          ;; The text part with the blank lines that end the last block, not sent yet.
          held-tail    (volatile! nil)
          ;; The start of a new block that is only whitespace so far, such as an indent.
          held-head    (volatile! "")]
      (letfn [(send-text [result part]
                (let [[body tail] (split-trailing-blank-lines (:text part))]
                  (vreset! held-tail (when (seq tail) (assoc part :text tail)))
                  (if (seq body)
                    (let [result (rf result (assoc part :text body))]
                      (when (reduced? result)
                        (vreset! held-tail nil))
                      result)
                    result)))
              (release-tail [result]
                (if-let [tail @held-tail]
                  (do (vreset! held-tail nil)
                      (rf result tail))
                  result))
              (start-block [result part]
                (let [text (str/replace-first (str @held-head (:text part)) leading-blank-lines "")]
                  (if (str/blank? text)
                    ;; Only whitespace so far: the separator waits for the block's first visible text.
                    (do (vreset! held-head text)
                        result)
                    (do (vreset! held-head "")
                        (vreset! held-tail nil)
                        (vreset! last-text-id (:id part))
                        (let [result (rf result {:type :text :id (:id part) :text text-block-separator})]
                          (if (reduced? result)
                            result
                            (send-text result (assoc part :text text))))))))
              (continue-block [result part]
                (let [tail (:text @held-tail)]
                  (vreset! held-tail nil)
                  (vreset! last-text-id (:id part))
                  (send-text result (update part :text #(str tail %)))))]
        (fn
          ([] (rf))
          ([result] (rf (unreduced (release-tail result))))
          ([result part]
           (cond
             (= :reasoning (:type part))
             (rf result part)

             (not= :text (:type part))
             ;; The DM path adds its own break after a tool's task update, and the channel path at
             ;; the tool's start. Text after a tool keeps its blank lines: the DM break is added by the
             ;; Slack writer, which can run after that text is queued, so they can be the only break.
             (do (when (= :tool-input (:type part))
                   (vreset! last-text-id nil))
                 (vreset! held-head "")
                 (let [result (release-tail result)]
                   (if (reduced? result)
                     result
                     (rf result part))))

             (empty? (:text part))
             (rf result part)

             (let [id (:id part)]
               (and @last-text-id id (not= @last-text-id id)))
             (start-block result part)

             :else
             (continue-block result part))))))))

(defn- make-streaming-ai-request
  "Run the agent loop for a slackbot conversation, dispatching parts to callbacks.

   Callbacks:
   - on-text: Called with text content string
   - on-tool-start: Called with {:id :tool-name} when a tool starts
   - on-tool-end: Called with {:id :result} when a tool completes
   - on-data: Called with (index, {:type data-type :value data}) for each data part
   - req-slack-msg-id: The Slack message ts for the user's incoming message
   - get-res-slack-msg-id: Function that returns the Slack message ts for the bot's response

   Returns `{:msg-id <pk> :external-id <uuid-str> :finish-reason <reason-or-nil>}`. The ids let
   callers reference the assistant `metabot_message` row by primary key (e.g. to backfill
   `slack_msg_id` after `chat.postMessage` returns) and bake the `external_id` into feedback
   button payloads. `:finish-reason` is why the turn stopped early, for the notice the reply
   carries; it is nil when the turn also produced an `:error` part."
  [conversation-id prompt thread bot-user-id channel-id extra-history
   {:keys [on-text on-tool-start on-tool-end on-data req-slack-msg-id get-res-slack-msg-id
           request-prompt team-id thread-ts]}]
  (let [metabot         (metabot.config/resolve-metabot metabot.config/internal-metabot-id)
        message         (metabot.envelope/user-message prompt)
        model-ref       (metabot.settings/llm-metabot-provider)
        ai-proxy?       (llm.provider/managed-model-ref? model-ref)
        ;; Read with `ai-proxy?`, before the loop, so the row's verdict uses the model the turn ran on.
        window          (metabot.self/context-window-tokens model-ref)
        ;; Persist a placeholder assistant row up front so its `created_at` pins
        ;; turn ordering before any retry can sneak in earlier-timestamped rows.
        ;; `:user-id` stamps the author on both rows so participation-based
        ;; conversation read permissions work for multi-user Slack threads.
        {:keys [assistant-msg-id assistant-external-id]}
        (metabot.persistence/with-conversation-lock conversation-id
          (metabot.persistence/start-turn! conversation-id "slackbot" message
                                           :channel-id      channel-id
                                           :slack-team-id   team-id
                                           :slack-thread-ts thread-ts
                                           :slack-msg-id    req-slack-msg-id
                                           :user-id         api/*current-user-id*
                                           :ai-proxy?       ai-proxy?))
        ;; Slack replays message text from the thread itself, but the state earlier turns
        ;; produced only ever existed in the app DB — without it a follow-up cannot resolve
        ;; an id an earlier turn generated. Mirrors the in-app path in [[metabase.metabot.api]].
        ;;
        ;; Deliberately outside the lock's transaction: this turn's own rows are excluded
        ;; anyway (user row by role, placeholder by NULL `finished`), and a failure here
        ;; must not roll back the turn we just persisted (BOT-1279).
        state-messages  (slackbot.persistence/state-messages conversation-id)
        baseline-state  (metabot.persistence/conversation-state state-messages)
        data-idx        (volatile! -1)
        request-message (metabot.envelope/user-message (or request-prompt prompt))
        capabilities    (compute-capabilities)
        thread-history  (thread->history thread bot-user-id conversation-id)
        history         (into (vec thread-history) extra-history)
        context         (metabot.context/create-context
                         {:current_time_with_timezone (str (java.time.OffsetDateTime/now))
                          :capabilities               capabilities
                          :slack_channel_id           channel-id}
                         {:metabot metabot
                          :profile-id :slackbot})
        messages        (conj (vec history) request-message)
        parts-atom      (atom [])
        memory-atom     (atom nil)
        ;; Sibling capture for throwables that escape the agent loop's own
        ;; `catch Exception`. The slack `send-dm-response` / `send-channel-response`
        ;; wrappers already turn the rethrown error into a user-facing slack message;
        ;; this volatile is purely so the persisted row's `:error` column matches the
        ;; failure shape of a streamed `:error` part.
        thrown          (volatile! nil)
        dispatch-xf     (comp
                         (u/tee-xf parts-atom)
                         ;; After the tee, so the stored parts get no separator.
                         (separate-text-blocks-xf)
                         (keep (fn [part]
                                 (case (:type part)
                                   :text
                                   (when (and on-text (seq (:text part)))
                                     (on-text (:text part)))

                                   :tool-input
                                   (when on-tool-start
                                     (on-tool-start {:id        (:id part)
                                                     :tool-name (:function part)}))

                                   :tool-output
                                   (when on-tool-end
                                     (on-tool-end {:id     (:id part)
                                                   :result (:result part)}))

                                   :data
                                   (when on-data
                                     (on-data (vswap! data-idx inc)
                                              {:type  (:data-type part)
                                               :value (:data part)
                                               ;; A chart that this reply draws runs its query for this reply.
                                               :link  {:metabot-conversation-id conversation-id
                                                       :metabot-message-id      assistant-msg-id
                                                       :metabot-rerun?          false}}))

                                   :error
                                   (when on-text
                                     (on-text (error-message (:error part))))

                                   nil)
                                 nil)))]
    (try
      (transduce dispatch-xf (constantly nil) nil
                 (agent/run-agent-loop
                  {:messages        messages
                   :state           baseline-state
                   :metabot         metabot
                   :profile-id      :slackbot
                   :conversation-id conversation-id
                   :context         context
                   :memory-atom     memory-atom
                   :tracking-opts   {:source     "slackbot"
                                     :session-id conversation-id
                                     ;; The turn's LLM call and tool call records belong to this reply.
                                     :message-id assistant-msg-id}}))
      (catch Throwable t
        ;; Capture for the finally's `:error` payload, then re-throw so the
        ;; existing slack error-handling path (DM/channel) still surfaces a
        ;; user-facing message. Unlike the HTTP path we *do* want the throw to
        ;; propagate — the caller flushes / posts a fallback / cancels viz.
        (vreset! thrown t)
        (throw t))
      (finally
        ;; UPDATE the placeholder with whatever parts we collected, even if the
        ;; pipeline threw. Raw native parts (not the lossy AI-SDK-message
        ;; round-trip) preserve tool-output :structured-output for analytics.
        (let [combined-parts (into [] (agent.streaming/combine-text-parts-xf) @parts-atom)]
          (metabot.persistence/finalize-assistant-turn!
           assistant-msg-id
           combined-parts
           :profile-id            "slackbot"
           :slack-msg-id          (when get-res-slack-msg-id (get-res-slack-msg-id))
           :turn-state            (some-> @memory-atom memory/turn-state)
           ;; The `<context>` block the turn sent, stored so that the row tells what the model read. Slack
           ;; does not replay it: every turn sends a full block, and the history comes from the thread.
           :context-block         (some-> @memory-atom memory/context-block)
           :full-context?         (some-> @memory-atom memory/context-block-full?)
           :prompt-fingerprint    (some-> @memory-atom memory/prompt-fingerprint)
           :prompt-snapshots      (some-> @memory-atom memory/prompt-snapshots)
           :context-window-tokens window
           ;; A thrown error is more authoritative, but the agent loop catches most
           ;; failures internally and emits an `:error` part instead of throwing. Without
           ;; the fallback such a turn persists as a clean `finished` row, and
           ;; `conversation-state` then merges its partial state into every later turn.
           :error                 (or (some-> @thrown metabot.persistence/throwable->error-payload)
                                      (:error (u/seek #(= :error (:type %)) combined-parts)))))))
    {:msg-id        assistant-msg-id
     :external-id   assistant-external-id
     ;; Suppressed when the turn also errored: the error copy already explains the failure, and a
     ;; second aside about truncation would only muddy it -- the same reading web reload takes, where
     ;; an errored turn is errored whatever else it did. Persistence derives its own reason and stores
     ;; both, so nothing is lost here.
     :finish-reason (when-not (some #(= :error (:type %)) @parts-atom)
                      (self.core/parts->incomplete-finish-reason @parts-atom))}))

(def ^:private viz-data-types
  "DATA part types that represent visualizations."
  #{"static_viz" "adhoc_viz"})

(defn- generate-viz-output
  "Generate visualization output for a data-part. Called by the prefetch executor during streaming."
  [{:keys [type value link]}]
  (case type
    "static_viz"
    (let [card-id (or (:entity_id value)
                      (throw (ex-info "static_viz missing entity_id" {:value value})))]
      (slackbot.query/generate-card-output card-id link))
    "adhoc_viz"
    (let [query   (or (:query value)
                      (throw (ex-info "adhoc_viz missing query" {:value value})))
          display (or (some-> (:display value) keyword) :table)]
      (slackbot.query/generate-adhoc-output query :display display :link link))))

(defn- viz-error-message
  "Classify a visualization exception into a user-friendly message."
  [^Exception e]
  (let [data (ex-data e)]
    (cond
      (:permissions-error? data)
      "I don't have permission to access this data on your behalf."

      (= :card-not-found (:type data))
      "This saved question no longer exists or has been deleted."

      :else
      "Query execution failed, please try again.")))

(defn- post-viz-error!
  "Post a user-friendly error message for a failed visualization."
  [client channel thread-ts e]
  (try
    (slackbot.client/post-message client {:channel   channel
                                          :thread_ts thread-ts
                                          :text      (viz-error-message e)})
    (catch Exception post-e
      (log/errorf "Failed to post visualization error: %s" (ex-message post-e)))))

(defn- collect-viz-blocks
  "Wait for all in-flight visualization futures and return blocks to include in stop-stream.
   Returns {:blocks [...], :errors [Exception ...]}.
   For saved cards (static_viz), uses the actual card name as the title."
  [prefetched-viz]
  (reduce
   (fn [{:keys [blocks errors] :as acc} [idx {:keys [^Future future filename title link]}]]
     (try
       (let [output         (.get future)
             resolved-title (or (:card-name output) title)
             filename       (or (some-> resolved-title (u/slugify {:max-length 80})) filename)]
         (assoc acc :blocks (into blocks (viz-output->blocks output filename resolved-title link))))
       (catch ExecutionException e
         (let [cause (or (.getCause e) e)]
           (log/errorf "Visualization future %d failed: %s" idx (ex-message cause))
           {:blocks blocks :errors (conj errors cause)}))
       (catch Exception e
         (log/errorf "Visualization future %d failed: %s" idx (ex-message e))
         {:blocks blocks :errors (conj errors e)})))
   {:blocks [] :errors []}
   (sort-by first prefetched-viz)))

(defn- ensure-stream-started!
  "Ensure the Slack stream has been started, attempting once if not already tried."
  [client stream-opts stream-attempted? stream-state]
  (when (compare-and-set! stream-attempted? false true)
    (when-let [stream (slackbot.client/start-stream client stream-opts)]
      (reset! stream-state stream))))

(defn- dismiss-thinking-msg!
  "Delete the 'Thinking...' placeholder message. Idempotent via reset-vals!.
   Called from agent actions only."
  [client channel thinking-ts]
  (let [[ts] (reset-vals! thinking-ts nil)]
    (when ts
      (slackbot.client/delete-message client {:channel channel :ts ts}))))

(defn- drain-pending-text!
  "Drain all accumulated text from pending-text and send to Slack in one call.
   Called from agent actions only."
  [client stream-state pending-text thinking-ts]
  (when-let [{:keys [stream_ts channel]} @stream-state]
    (let [[text] (reset-vals! pending-text "")]
      (when (seq text)
        (dismiss-thinking-msg! client channel thinking-ts)
        (slackbot.client/append-markdown-text client channel stream_ts text)))))

(defn- viz-metadata
  "Extract title, filename, and link metadata from a visualization data-part."
  [{:keys [type value]}]
  (let [title    (:title value)
        filename (or (some-> title (u/slugify {:max-length 80}))
                     (case type
                       "static_viz" (str "chart-" (:entity_id value))
                       "adhoc_viz"  (str "adhoc-" (t/format "yyyy-MM-dd_HH-mm-ss" (t/zoned-date-time)))))
        link     (case type
                   "adhoc_viz"  (:link value)
                   "static_viz" (str "/question/" (:entity_id value)))]
    {:title title :filename filename :link link}))

(defn- drop-replaced-viz!
  "Cancel and forget the visualization of the query `query-id`, which a later query in the same reply rewrites, so
  Slack posts only the rewrite. Does nothing when no visualization has that query id."
  [prefetched-viz query-id]
  (when query-id
    (let [replaced? #(= query-id (:query-id %))
          [before]  (swap-vals! prefetched-viz #(into {} (remove (comp replaced? val)) %))]
      (doseq [viz (vals before) :when (replaced? viz)]
        (.cancel ^Future (:future viz) true)))))

(defn- make-viz-prefetch-callback
  "Create an `:on-data` callback that submits visualization rendering work eagerly.
  A visualization whose value names a query it `replaces` drops that query's visualization first."
  [prefetched-viz]
  (fn [idx content]
    (when (viz-data-types (:type content))
      (let [{:keys [title filename link]} (viz-metadata content)
            {:keys [query_id replaces]}    (:value content)
            task (bound-fn* #(generate-viz-output content))]
        (drop-replaced-viz! prefetched-viz replaces)
        (swap! prefetched-viz assoc idx
               {:future   (.submit viz-prefetch-executor ^Callable task)
                :filename filename
                :title    title
                :link     link
                :query-id query_id})))))

(defn- cancel-prefetched-viz!
  "Cancel any in-flight visualization futures."
  [prefetched-viz]
  (run! #(.cancel ^Future (:future %) true) (vals @prefetched-viz)))

(defn- make-streaming-callbacks
  "Create streaming callback functions and associated control functions.
   Slack API writes are dispatched to a background agent so the AI stream reader is never
   blocked by Slack I/O. The agent serializes writes to preserve ordering.

   Text is coalesced via a shared `pending-text` atom: the callback thread appends text there,
   and each agent action drains everything accumulated since the last write. This means multiple
   flushes that pile up while a Slack API call is in flight get combined into a single append,
   preventing the agent queue from falling further behind over time.

   A 'Thinking...' placeholder message can be posted before the stream starts via
   `:start-with-thinking!`. It is automatically deleted when the first text or tool update
   is sent to the stream, or explicitly via `:dismiss-thinking!` for a reply that sends neither.

   Visualization DATA parts are prefetched: when a `static_viz` or `adhoc_viz` DATA part
   arrives mid-stream, the full visualization pipeline (query execution + rendering) is
   submitted to the executor immediately, overlapping with remaining text generation.

   Returns a map with:
   - `:on-text`, `:on-tool-start`, `:on-tool-end`, `:on-data` — callbacks for [[make-streaming-ai-request]]
   - `:start-with-thinking!` — posts a 'Thinking...' placeholder in the thread
   - `:request-flush!` — schedules a drain of pending text to Slack
   - `:dismiss-thinking!` — schedules deletion of that placeholder, for a reply that streamed no text
   - `:text-streamed?` — atom, true once any non-blank text has reached the stream
   - `:tools-streamed?` — atom, true once any tool progress (a task update) has reached the stream
   - `:stream-state` — atom holding `{:stream_ts :channel}` once started, nil before
   - `:slack-writer` — agent; callers should `(await slack-writer)` before stopping the stream
   - `:prefetched-viz` — atom holding `{index -> {:future Future :filename str :title str :link str :query-id str}}` for in-flight visualizations"
  [client {:keys [channel thread-ts team-id user-id]}]
  (let [stream-state      (atom nil)
        stream-attempted? (atom false)
        tool-id->name     (atom {})
        ;; Text awaiting write to Slack. Callback thread appends here; agent thread drains.
        ;; An atom because it's shared across threads (callback thread writes, agent thread reads).
        pending-text      (atom "")
        ;; Whether any text ever reached the stream. A reply with none may have left the placeholder
        ;; standing, so the DM path deletes it before it finalizes.
        text-streamed?    (atom false)
        ;; Whether any tool progress reached the stream. The user watched it, so a reply that ends with
        ;; no text is still not an empty one.
        tools-streamed?   (atom false)
        ;; Holds the ts of the "Thinking..." placeholder message, or nil if not posted / already dismissed.
        thinking-ts       (atom nil)
        slack-writer      (agent nil
                                 :error-mode    :continue
                                 :error-handler (fn [_ e] (log/warnf "[slackbot] Async Slack write failed: %s" (ex-message e))))
        stream-opts       {:channel   channel
                           :thread_ts thread-ts
                           :team_id   team-id
                           :user_id   user-id}

        ;; Nil means "no flush has happened yet", so the first flush should always pass.
        last-flush-timer (atom nil)

        request-flush!  (fn do-request-flush
                          ([] (do-request-flush false))
                          ([force?]
                           (ensure-stream-started! client stream-opts stream-attempted? stream-state)
                           (when @stream-state
                             (when (or force?
                                       (nil? @last-flush-timer)
                                       (>= (u/since-ms @last-flush-timer) min-flush-interval-ms))
                               (reset! last-flush-timer (u/start-timer))
                               (send-off slack-writer
                                         (bound-fn* (fn [_] (drain-pending-text! client stream-state pending-text thinking-ts) nil)))))))

        start-with-thinking! (fn []
                               (let [response (slackbot.client/post-message client {:channel   channel
                                                                                    :thread_ts thread-ts
                                                                                    :text      thinking-placeholder})]
                                 (when (:ok response)
                                   (reset! thinking-ts (:ts response)))))

        dismiss-thinking! (fn []
                            (send-off slack-writer
                                      (bound-fn* (fn [_] (dismiss-thinking-msg! client channel thinking-ts) nil))))

        on-text (fn [text]
                  (when (seq text)
                    (when-not (str/blank? text)
                      (reset! text-streamed? true))
                    (swap! pending-text str text)
                    (when (>= (count @pending-text) min-text-batch-size)
                      (request-flush!))))

        send-task-update! (fn [id tool-name status]
                            (when-let [{:keys [stream_ts channel]} @stream-state]
                              (reset! tools-streamed? true)
                              (send-off slack-writer
                                        (fn [_]
                                          (drain-pending-text! client stream-state pending-text thinking-ts)
                                          (when (= status "in_progress")
                                            (dismiss-thinking-msg! client channel thinking-ts))
                                          (slackbot.client/append-stream client channel stream_ts
                                                                         [{:type   "task_update"
                                                                           :id     id
                                                                           :title  (tool-friendly-names tool-name "Thinking")
                                                                           :status status}])
                                          (when (#{"complete" "error"} status)
                                            (swap! pending-text #(str "\n\n" %)))
                                          nil))))

        on-tool-start (fn [{:keys [id tool-name]}]
                        (request-flush!)
                        (swap! tool-id->name assoc id tool-name)
                        (send-task-update! id tool-name "in_progress"))

        on-tool-end (fn [{:keys [id result]}]
                      (send-task-update! id (get @tool-id->name id) (if (:error result) "error" "complete"))
                      (swap! tool-id->name dissoc id))

        prefetched-viz (atom {})
        on-data        (make-viz-prefetch-callback prefetched-viz)]
    {:on-text              (bound-fn* on-text)
     :on-tool-start        on-tool-start
     :on-tool-end          on-tool-end
     :on-data              on-data
     :request-flush!       (bound-fn* request-flush!)
     :start-with-thinking! start-with-thinking!
     :dismiss-thinking!    dismiss-thinking!
     :text-streamed?       text-streamed?
     :tools-streamed?      tools-streamed?
     :stream-state         stream-state
     :slack-writer         slack-writer
     :prefetched-viz       prefetched-viz}))

(defn- slack-thread->conversation-id
  "Generate deterministic conversation ID from Slack thread identifiers.
   Same thread always produces the same UUID (v3)."
  [team-id channel thread-ts]
  (str (java.util.UUID/nameUUIDFromBytes
        (.getBytes (str "slack:" team-id ":" channel ":" thread-ts)))))

(defn- feedback-blocks
  "Build the feedback-button block appended to the final assistant reply.
   `message-external-id` lets the modal handler resolve the rated
   `metabot_message` row directly, without a `(channel, slack_msg_id)` reverse
   lookup. Nil is tolerated for safety (e.g. callers racing persistence) but
   the modal handler will then have to fall back to the slack_msg_id path."
  [conversation-id message-external-id]
  [{:type     "context_actions"
    :block_id "metabot_feedback"
    :elements [{:type            "feedback_buttons"
                :action_id       "metabot_feedback"
                :positive_button {:text  {:type "plain_text" :text "Good"}
                                  :value (json/encode {:conversation_id     conversation-id
                                                       :message_external_id message-external-id
                                                       :positive            true})}
                :negative_button {:text  {:type "plain_text" :text "Bad"}
                                  :value (json/encode {:conversation_id     conversation-id
                                                       :message_external_id message-external-id
                                                       :positive            false})}}]}])

(defn- prepare-response-context
  "Fetch thread/auth context shared by DM and channel delivery paths."
  [client event]
  (let [channel-id      (:channel event)
        message-ctx     (slackbot.events/event->reply-context event)
        channel         (:channel message-ctx)
        thread-ts       (:thread_ts message-ctx)
        thread-future   (future (-> (slackbot.client/fetch-thread client event)
                                    (update :messages #(remove (fn [m] (= (:ts m) (:ts event))) %))))
        auth-future     (future (:body (slackbot.client/auth-test client)))
        auth-info       @auth-future
        thread          @thread-future
        bot-user-id     (:user_id auth-info)
        prompt          (slackbot.events/event->prompt event bot-user-id)
        conversation-id (slack-thread->conversation-id (:team_id auth-info) channel thread-ts)]
    {:channel-id      channel-id
     :message-ctx     message-ctx
     :channel         channel
     :thread-ts       thread-ts
     :auth-info       auth-info
     :thread          thread
     :bot-user-id     bot-user-id
     :prompt          prompt
     :conversation-id conversation-id}))

(defn- send-dm-response
  [client event extra-history {:keys [channel-id message-ctx channel thread-ts auth-info thread bot-user-id prompt conversation-id]}]
  (let [{:keys [on-text on-tool-start on-tool-end on-data
                request-flush! start-with-thinking! stream-state slack-writer prefetched-viz
                dismiss-thinking! text-streamed? tools-streamed?]}
        (make-streaming-callbacks client {:channel   channel
                                          :thread-ts thread-ts
                                          :team-id   (:team_id auth-info)
                                          :user-id   (:user event)})]
    (start-with-thinking!)
    (try
      ;; Start stream early so assistant persistence has :slack_msg_id.
      (request-flush! true)
      (let [{message-external-id :external-id finish-reason :finish-reason}
            (make-streaming-ai-request
             conversation-id
             prompt
             thread
             bot-user-id
             channel-id
             extra-history
             {:on-text              on-text
              :on-tool-start        on-tool-start
              :on-tool-end          on-tool-end
              :on-data              on-data
              :team-id              (:team_id auth-info)
              :thread-ts            thread-ts
              :req-slack-msg-id     (:ts event)
              :get-res-slack-msg-id (fn [] (:stream_ts @stream-state))})]
        (request-flush! true)
        ;; With no text there was nothing to drain, so at most a tool update has taken the placeholder
        ;; down; deleting it again is a no-op.
        (when-not @text-streamed?
          (dismiss-thinking!))
        (when-not (await-for slack-writer-await-timeout-ms slack-writer)
          (log/warn "[slackbot] Timed out waiting for slack-writer agent to flush"))
        (if-let [{:keys [stream_ts channel]} @stream-state]
          ;; Hold stop-stream until all viz futures finish so text + viz + controls
          ;; finalize as a single message.
          (let [{:keys [blocks errors]} (collect-viz-blocks @prefetched-viz)
                ;; A reply is empty only when the user saw nothing: no text, no tool progress and no
                ;; visualization. Only then does it get the "couldn't answer" copy -- and not even then
                ;; when a finish-reason notice already says why it is empty.
                empty-reply?            (not (or @text-streamed? @tools-streamed? (seq blocks)))
                notice-block            (or (slackbot.channel/finish-reason-block finish-reason)
                                            (when empty-reply? no-response-block))
                final-blocks            (-> []
                                            (cond-> notice-block (conj notice-block))
                                            (into blocks)
                                            (into (feedback-blocks conversation-id message-external-id)))
                stop-result             (slackbot.client/stop-stream client channel stream_ts final-blocks)]
            (log/debugf "[slackbot] stop-stream finalize attempt channel=%s thread_ts=%s stream_ts=%s block_count=%d block_types=%s"
                        channel thread-ts stream_ts (count final-blocks) (pr-str (mapv :type final-blocks)))
            (when-not (:ok stop-result)
              (log/warnf "[slackbot] stop-stream fallback to post-message: %s" (:error stop-result))
              (let [fallback-result (slackbot.client/post-thread-reply client
                                                                       message-ctx
                                                                       "I generated a response, but Slack could not render it. Please try again.")]
                (when-not (:ok fallback-result)
                  (log/errorf "[slackbot] fallback post-message failed after stop-stream error: %s"
                              (:error fallback-result))
                  (analytics/inc! :metabase-slackbot/responses-undeliverable))))
            (doseq [e errors]
              (post-viz-error! client channel thread-ts e)))
          (slackbot.client/post-thread-reply client message-ctx no-response-copy)))
      (catch Exception e
        (cancel-prefetched-viz! prefetched-viz)
        (log/errorf "[slackbot] Error in streaming response: %s" (ex-message e))
        (when-not (await-for slack-writer-await-timeout-ms slack-writer)
          (log/warn "[slackbot] Timed out waiting for slack-writer agent to flush"))
        (let [message (error-message (ex-data e))]
          (if-let [{:keys [stream_ts channel]} @stream-state]
            (try
              (slackbot.client/append-markdown-text client channel stream_ts (str "\n" message))
              (let [stop-result (slackbot.client/stop-stream client channel stream_ts)]
                (when-not (:ok stop-result)
                  (log/warnf "[slackbot] stop-stream during error cleanup failed: %s" (:error stop-result))
                  (let [fallback-result (slackbot.client/post-thread-reply client message-ctx message)]
                    (when-not (:ok fallback-result)
                      (log/errorf "[slackbot] cleanup fallback post-message failed: %s" (:error fallback-result))))))
              (catch Exception stop-e
                (log/debugf "[slackbot] Failed to stop stream during error cleanup: %s" (ex-message stop-e))))
            (slackbot.client/post-thread-reply client message-ctx message)))))))

(defn send-response
  "Send a metabot response using Slack delivery suited to the conversation type.
   DMs stream progressively; non-DMs use a visible post/update flow."
  ([client event]
   (send-response client event nil))
  ([client event extra-history]
   (let [message-ctx (slackbot.events/event->reply-context event)]
     (try
       (metabot.usage/check-metabase-managed-free-limit!)
       (let [ctx (prepare-response-context client event)]
         (if (slackbot.events/dm? event)
           (send-dm-response client event extra-history ctx)
           (slackbot.channel/send-channel-response client
                                                   event
                                                   extra-history
                                                   ctx
                                                   {:tool-name->friendly        tool-friendly-names
                                                    :make-streaming-ai-request  make-streaming-ai-request
                                                    :collect-viz-blocks         collect-viz-blocks
                                                    :feedback-blocks            feedback-blocks
                                                    :post-viz-error!            post-viz-error!
                                                    :make-viz-prefetch-callback make-viz-prefetch-callback
                                                    :cancel-prefetched-viz!     cancel-prefetched-viz!
                                                    :error-message              error-message})))
       (catch Exception e
         (if-let [message (known-error-message (ex-data e))]
           (let [result (slackbot.client/post-thread-reply client message-ctx message)]
             (when-not (:ok result)
               (log/errorf "[slackbot] Failed to post pre-flight error message: %s" (:error result))
               (throw e)))
           (throw e)))))))
