(ns metabase.metabot.persistence
  "Persistence for Metabot conversations and messages."
  (:require
   [clojure.string :as str]
   [metabase.analytics-interface.core :as analytics]
   [metabase.api.common :as api]
   [metabase.llm.provider :as llm.provider]
   [metabase.metabot.agent.memory :as memory]
   [metabase.metabot.agent.streaming :as streaming]
   [metabase.metabot.call-records :as call-records]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.models.metabot-conversation :as metabot-conversation]
   [metabase.metabot.models.metabot-message :as metabot-message]
   [metabase.metabot.prompt-snapshots :as prompt-snapshots]
   [metabase.metabot.schema :as metabot.schema]
   [metabase.metabot.schema.v2 :as schema.v2]
   [metabase.metabot.self.core :as self.core]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.skills :as skills]
   [metabase.metabot.tools :as metabot.tools]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.metabot.used-tables :as used-tables]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2])
  (:import
   (java.time Instant LocalDateTime OffsetDateTime ZoneOffset)))

(set! *warn-on-reflection* true)

(defn user-row?
  "Is `row` a user message?"
  [row]
  (= :user (:role row)))

(defn assistant-row?
  "Is `row` an assistant message?"
  [row]
  (= :assistant (:role row)))

(def persisted-structured-output-keys
  "Subset of `:structured-output` that must survive persistence so
  `metabase-enterprise.metabot-analytics.queries` can surface generated
  queries on the admin detail page."
  [:query-id :query-content :query :database :chart-type])

(defn- trim-structured-output [structured]
  (when (map? structured)
    (not-empty (select-keys structured persisted-structured-output-keys))))

(defn tool-result->storable-output
  "The stored `:output` value for a v2 tool part. A map result is trimmed to
  `:output` (the LLM-facing text adapters read on history replay) plus the
  `persisted-structured-output-keys` subset of structured output, canonicalized
  to `:structured_output`; everything else (`:data-parts`,
  `:reactions`, …) is dropped — that's where the bulk of the bloat lives. A
  non-map result (a tool that returned a bare string/scalar) is stored as-is —
  the v2 part schema types `:output` as any JSON value — so readers must
  tolerate a non-map `:output` (see [[metabase.slackbot.persistence]])."
  [result]
  (if (map? result)
    (let [structured (trim-structured-output (or (:structured-output result)
                                                 (:structured_output result)))]
      (cond-> (select-keys result [:output])
        structured (assoc :structured_output structured)))
    result))

(def ^:private error-classes
  "`metabase.metabot.tools.error/error-classes`, as a set."
  (set tools.error/error-classes))

(defn- storable-error
  "The `:errorClass` and `:errorCode` strings that a stored `output-error` part keeps for the tool `error`.

  Returns nil when the error has no known class or no keyword code. A qualified code keeps its namespace. For example,
  `{:class :unrecoverable :code :internal}` gives `{:errorClass \"unrecoverable\" :errorCode \"internal\"}`."
  [{:keys [class code]}]
  (when (and (contains? error-classes class) (keyword? code))
    {:errorClass (name class) :errorCode (u/qualified-name code)}))

(defn- replayed-error
  "The `:error` that history replays for the stored `output-error` `part`: the reverse of [[storable-error]]. Nil when
  the part has no known class or no non-blank code, so the agent replays its fixed failure."
  [{:keys [errorClass errorCode]}]
  (let [error-class (when (string? errorClass) (keyword errorClass))]
    (when (and (contains? error-classes error-class)
               (string? errorCode)
               (not (str/blank? errorCode)))
      {:class error-class :code (keyword errorCode)})))

(defn tool-result->error-text
  "The stored `:errorText` of a v2 tool part, for the `result` of a failed tool call: the text that the model read
  for the failure, which a replay sends again (see [[self.core/tool-result-text]])."
  [result]
  (self.core/tool-result-text result))

(defn- internal-parts->storable
  "Convert internal agent-loop parts to v2 at-rest parts
  (`:metabase.metabot.schema.v2/message-data`). `:tool-input`/`:tool-output`
  pairs merge into a single `tool-<name>` part whose `:state` reflects the
  status; the stored `:output` is the trimmed result map
  (see [[tool-result->storable-output]]). A failed call becomes an `output-error` part. That part keeps the text,
  the class and the code of the failure (see [[storable-error]]), but not its message for the user."
  [parts]
  (let [outputs (into {}
                      (comp (filter #(= :tool-output (:type %)))
                            (u/index-by :id))
                      parts)]
    (->> parts
         (remove #(= :tool-output (:type %)))
         (into []
               (keep (fn [part]
                       (case (:type part)
                         :start {:type "step-start"}
                         :text (cond-> {:type "text" :text (:text part) :state "done"}
                                 (:origin part) (assoc :origin (name (:origin part))))
                         :tool-input
                         (let [output (get outputs (:id part))
                               ;; From the result, not the part: a failed call carries its `:error`
                               ;; there and nowhere else. Reading the part stored every failure as
                               ;; `output-available`, so history and replay saw a success.
                               error  (get-in output [:result :error])]
                           (cond-> {:type       (str "tool-" (:function part))
                                    :toolCallId (:id part)
                                    :state      (cond
                                                  (some? error)  "output-error"
                                                  (some? output) "output-available"
                                                  :else          "input-available")
                                    :input      (:arguments part)}
                             (and (some? output) (nil? error))
                             (assoc :output (tool-result->storable-output (:result output)))

                             (some? error)
                             ;; The model-facing text, not the reader-facing one. `:errorText` is
                             ;; what [[tool-part->llm-messages]] replays to the model for a failed
                             ;; step, so storing a generic sentence here would lose the authored
                             ;; failure — the table that was missing, the argument to repair — on
                             ;; every replay. One field, two audiences; the model wins, because the
                             ;; live SSE channel has its own and the whole point of the text is that
                             ;; the agent can act on it. It is the text that the adapters send (see
                             ;; `self.core/tool-result-text`).
                             (assoc :errorText (tool-result->error-text (:result output)))

                             (some? error)
                             (merge (storable-error error))))
                         :data {:type (str "data-" (or (:data-type part) "data"))
                                :data (:data part)}
                         (do (log/warn "Dropping internal part with no v2 storage representation"
                                       {:type (:type part)})
                             nil))))))))

(def ^:private context-part-type
  "The type of the data part, first in an assistant row, that holds the `<context>` block the agent sent before the
  turn's user message. Its data is `{:block <the block> :full <whether it holds all of the context>}`. The part tells
  what the model read. History puts the block back before the message, except for a Slack row (see
  [[replayed-context]]). The chat UI does not show the part."
  "data-context")

(def ^:private slack-profile-id
  "The `profile_id` of the rows that Slack Metabot stores (see `metabase.slackbot.streaming`)."
  "slackbot")

(defn- replayed-context
  "The data of the `<context>` part stored in the assistant `row` that [[history]] replays, or nil.

  A Slack row stores the part and replays none. A Slack turn sends a full block on every turn and does not read
  [[history]]. A web chat turn in a conversation that Slack started, or in a fork of one, reads [[history]]; it must
  not replay a block that was rendered for the Slack user of each turn. So it replays no block, and sends a full
  block for its own user (see [[replays-full-context?]])."
  [row]
  (when-not (= slack-profile-id (:profile_id row))
    (some #(when (= context-part-type (:type %)) (:data %)) (:data row))))

(defn parts->storable-content
  "Drop transient/lifecycle parts and convert what remains to the v2 at-rest format.
  Stream metadata (`:usage`/`:finish`/`:error`), `:reasoning`, and `state` data parts
  (persisted separately into the row's `state` column) carry no history value."
  [parts]
  (->> parts
       (remove #(#{:usage :finish :error :reasoning} (:type %)))
       (filter streaming/persistable-data-part?)
       internal-parts->storable))

(defn extract-usage
  "Extract usage from parts, taking the last `:usage` per model.

  The agent loop emits cumulative usage — each `:usage` part subsumes all prior
  usage for that model — so we simply take the last one per model rather than
  summing. Returns a map keyed by model name:
  {\"model-name\" {:prompt X :completion Y}}"
  [parts]
  (transduce
   (filter #(= :usage (:type %)))
   (completing
    (fn [acc {:keys [usage model]}]
      (let [model (or model "unknown")]
        (assoc acc model {:prompt     (:promptTokens usage 0)
                          :completion (:completionTokens usage 0)}))))
   {}
   parts))

(defn extract-context-tokens
  "Prompt + completion tokens of the turn's final LLM call — the conversation's size
  once the turn finished. Nil when the turn observed no usage."
  [parts]
  (let [usages (filterv #(= :usage (:type %)) parts)]
    (when-let [{:keys [model usage]} (peek usages)]
      (let [prev (->> (pop usages)
                      (filter #(= model (:model %)))
                      last
                      :usage)]
        (+ (- (:promptTokens usage 0) (:promptTokens prev 0))
           (- (:completionTokens usage 0) (:completionTokens prev 0)))))))

(defn throwable->error-payload
  "Coerce a `Throwable` into the same JSON-encodable map shape a streamed
  `:error` part carries, so a turn that fails by *throwing* persists in the
  same column shape as one that fails by emitting an `:error` part."
  [^Throwable t]
  (let [data (ex-data t)]
    (cond-> {:message (or (ex-message t) (.toString t))
             :type    (.getName (class t))}
      (seq data) (assoc :data data))))

(defn- safe-encode-error
  "JSON-encode an error payload, falling back to a stringified `:data` if the
  first encode throws. Defense-in-depth: `metabase.server.middleware.json`
  registers an `Object` `.toString` fallback encoder that handles most odd
  values, but in contexts where that middleware hasn't been loaded — early
  init, certain unit-test setups — an unusual `ex-data` value could still
  throw. We'd rather persist a stringified payload than fail the whole UPDATE
  and lose the row's error column to `nil`."
  [error]
  (when (some? error)
    (try (json/encode error)
         (catch Throwable _
           (try (json/encode (cond-> error
                               (map? error) (assoc :data (pr-str (:data error)))))
                (catch Throwable _
                  (json/encode {:message      (pr-str error)
                                :encode-error true})))))))

(defn live-messages
  "A conversation's non-deleted messages in reader order (created_at, id)."
  [conversation-id]
  (metabot.db/live-messages conversation-id))

(def ^:private opening-message-limit 10)

(defn opening-messages
  "A conversation's first few non-deleted messages in reader order."
  [conversation-id]
  (metabot.db/opening-messages conversation-id opening-message-limit))

(defmacro with-conversation-lock
  "Run `body` in a transaction holding a `FOR UPDATE` lock on the conversation row."
  [conversation-id & body]
  `(t2/with-transaction [_conn#]
     (metabot.db/lock-conversation ~conversation-id)
     ~@body))

(defn soft-delete-messages!
  "Soft-delete the messages matching Toucan `conditions` in one statement,
  stamping who deleted them. Returns the number of rows updated. `conditions`
  must be non-empty — an empty map would match every message."
  [conditions deleted-by-user-id]
  {:pre [(seq conditions)]}
  (metabot-message/soft-delete-metabot-messages! conditions deleted-by-user-id))

(defn- insert-assistant-placeholder!
  "Insert a turn's in-flight assistant row (`:finished` nil until
  [[finalize-assistant-turn!]] resolves it); returns the row."
  [conversation-id profile-id external-id ai-proxy? & {:keys [user-id channel-id]}]
  (first (metabot-message/create-metabot-messages!
          [(cond-> {:conversation_id conversation-id
                    :data            []
                    :data_version    schema.v2/current-data-version
                    :role            :assistant
                    :profile_id      profile-id
                    :external_id     external-id
                    :total_tokens    0
                    :ai_proxied      (boolean ai-proxy?)
                    :finished        nil}
             user-id    (assoc :user_id user-id)
             channel-id (assoc :channel_id channel-id))])))

(defn start-turn!
  "Atomically begin a turn: upsert the conversation row, insert the user-message row,
  and insert a placeholder assistant row. The placeholder's `created_at` is pinned
  at turn start, so a retry submitted later cannot interleave its rows ahead of an
  earlier turn's assistant reply when reads sort by `created_at`.

  Positional args: `conversation-id`, `profile-id`, `user-message` (a single message
  map shaped `{:role \"user\" :content ...}`; stored as a v2 text part).

  Keyword args:
  - `:hostname` — always-on `embedding_hostname`; recorded on conversation insert only.
  - `:pii-info` — gated PII map (`analytics.core/pii-fields-from`'s shape: keys
     `:embedding_path`, `:user_agent`, `:sanitized_user_agent`, `:ip_address`).
     Nil when the retention flag is off; individual keys recorded on first
     insert only. Slack persistence never passes this — slack rows stay NULL.
  - `:slack-msg-id`, `:channel-id`, `:slack-team-id`, `:slack-thread-ts` — slack
     metadata. `:slack-team-id`/`:channel-id`/`:slack-thread-ts` land on the
     conversation row on first insert only; `:slack-msg-id`/`:channel-id` land on
     the user-message row.
  - `:user-id` — the turn's originator. Lands on the user-message row's
     `user_id` and (on first insert) on the conversation row's `user_id`. Also
     lands on the assistant placeholder row when explicitly passed — slackbot
     uses this for per-row attribution in multi-user threads; the web UI omits
     it so the assistant row's `user_id` stays NULL. Falls back to
     `api/*current-user-id*` when omitted.
  - `:ai-proxy?` — override; otherwise derived from `llm-metabot-provider`.
  - `:delete-message-ids` — pks soft-deleted in the same transaction as the new
     rows; used when this turn replaces trailing failed turns.
  - `:user-external-id`, `:assistant-external-id` — client-minted `external_id`s
     for the turn's rows; minted server-side when omitted. An already-taken id
     surfaces as the unique-constraint violation from the insert.

  Returns `{:assistant-msg-id <pk> :assistant-external-id <uuid-str> :user-external-id <uuid-str>
  :assistant-created-at <the placeholder's created_at>}`."
  [conversation-id profile-id user-message
   & {:keys [hostname pii-info
             channel-id slack-msg-id slack-team-id slack-thread-ts
             user-id ai-proxy? delete-message-ids
             user-external-id assistant-external-id]}]
  (let [;; Originator: explicit `:user-id` wins; otherwise fall back to the
        ;; auth-bound dynamic. Used for both the conversation `user_id` (on
        ;; first insert) and the user-message row's `user_id`.
        originator-id          (or user-id api/*current-user-id*)
        ai-proxy?              (if (some? ai-proxy?)
                                 ai-proxy?
                                 (llm.provider/managed-model-ref? (metabot.settings/llm-metabot-provider)))
        user-external-id       (or user-external-id (str (random-uuid)))
        assistant-external-id  (or assistant-external-id (str (random-uuid)))]
    (analytics/inc! :metabase-metabot/turn-started
                    {:profile-id (or profile-id "unknown")})
    ;; The user-message and assistant-placeholder rows share `created_at` because
    ;; the column default resolves to `transaction_timestamp()`. Readers ordering
    ;; metabot_message rows for chat-detail rendering must tiebreak on `:id`
    (t2/with-transaction [_conn]
      (when (seq delete-message-ids)
        (soft-delete-messages! {:id delete-message-ids} originator-id))
      (metabot-conversation/upsert-metabot-conversation!
       conversation-id
       originator-id
       (cond-> {}
         hostname
         (assoc :embedding_hostname hostname)
         (:embedding_path pii-info)
         (assoc :embedding_path (:embedding_path pii-info))
         (:user_agent pii-info)
         (assoc :user_agent (:user_agent pii-info))
         (:sanitized_user_agent pii-info)
         (assoc :sanitized_user_agent (:sanitized_user_agent pii-info))
         (:ip_address pii-info)
         (assoc :ip_address (:ip_address pii-info))
         slack-team-id
         (assoc :slack_team_id slack-team-id)
         channel-id
         (assoc :slack_channel_id channel-id)
         slack-thread-ts
         (assoc :slack_thread_ts slack-thread-ts)))
      (metabot-message/create-metabot-messages!
       [(cond-> {:conversation_id conversation-id
                 :data            [{:type "text" :text (:content user-message)}]
                 :data_version    schema.v2/current-data-version
                 :role            :user
                 :profile_id      profile-id
                 :external_id     user-external-id
                 :total_tokens    0
                 :ai_proxied      (boolean ai-proxy?)}
          originator-id (assoc :user_id originator-id)
          channel-id    (assoc :channel_id channel-id)
          slack-msg-id  (assoc :slack_msg_id slack-msg-id))])
      (let [row (insert-assistant-placeholder! conversation-id profile-id assistant-external-id ai-proxy?
                                               :user-id user-id
                                               :channel-id channel-id)]
        {:assistant-msg-id      (:id row)
         :assistant-external-id assistant-external-id
         :user-external-id      user-external-id
         :assistant-created-at  (:created_at row)}))))

(defn retry-turn!
  "Regenerate the response for `retry-message-external-id`, the conversation's last live
  user message (validated by the caller): soft-deletes the caller-supplied
  `:delete-message-ids` — the live assistant rows trailing the prompt — and inserts a
  fresh placeholder. The prompt row is reused — no new user row is inserted, so each
  prompt keeps a single live response.

  `:assistant-external-id` is the client-minted `external_id` for the fresh
  placeholder; minted server-side when omitted.

  Returns `{:assistant-msg-id <pk> :assistant-external-id <uuid-str> :user-external-id <uuid-str>
  :assistant-created-at <the placeholder's created_at>}`."
  [conversation-id profile-id retry-message-external-id & {:keys [assistant-external-id delete-message-ids]}]
  (let [ai-proxy?             (llm.provider/managed-model-ref? (metabot.settings/llm-metabot-provider))
        assistant-external-id (or assistant-external-id (str (random-uuid)))]
    (analytics/inc! :metabase-metabot/turn-started
                    {:profile-id (or profile-id "unknown")})
    (t2/with-transaction [_conn]
      (when (seq delete-message-ids)
        (soft-delete-messages! {:id delete-message-ids} api/*current-user-id*))
      (let [row (insert-assistant-placeholder! conversation-id profile-id assistant-external-id ai-proxy?)]
        {:assistant-msg-id      (:id row)
         :assistant-external-id assistant-external-id
         :user-external-id      retry-message-external-id
         :assistant-created-at  (:created_at row)}))))

(defn turn-finished-at
  "The time a turn ends at when it ends now: the app database's time. The app database also stamps `created_at`,
  so one clock gives both ends of the reply's duration, and a difference between that clock and the clock of
  this server has no part in it.

  The time is not rounded. It has the precision of the `finished_at` column, so the stored row gives the number
  that [[elapsed-ms]] gave for the client. The LLM call and tool call records of the turn hold times of the same
  clock at the same precision, so a rounded end could be before a record that was written earlier in the same
  millisecond."
  []
  (metabot.db/app-db-now))

;;; ---------------------------------------- Conversation state ----------------------------------------

(defn replayable-assistant-row?
  "Is `row` an assistant message a later turn may replay?"
  [{:keys [error finished] :as row}]
  (and (assistant-row? row)
       (nil? error)
       (some? finished)))

(defn conversation-state
  "Merge state values of all replayable messages"
  [messages]
  (->> messages
       (filter replayable-assistant-row?)
       (keep :state)
       (reduce memory/merge-states {})))

(defn- filled-context-window?
  "Whether a turn that stopped for `finish-reason` with `context-tokens` reached `window`.

  True only for a `length` stop whose context is at or past `window`, so the next turn cannot fit.
  False when either count is unknown."
  [finish-reason context-tokens window]
  (and (= "length" finish-reason)
       (pos-int? context-tokens)
       (pos-int? window)
       (>= context-tokens window)))

(defn- prompt-fingerprint-columns
  "The `metabot_message` columns for the prompt fingerprint `fingerprint`."
  [{:keys [prompt-template prompt-template-hash custom-instructions-hash tools-hash system-prompt-hash]}]
  {:prompt_template          prompt-template
   :prompt_template_hash     prompt-template-hash
   :custom_instructions_hash custom-instructions-hash
   :tools_hash               tools-hash
   :system_prompt_hash       system-prompt-hash})

(defn finalize-assistant-turn!
  "UPDATE the placeholder assistant row created by [[start-turn!]] with the final
  streamed parts.

  `parts` should be the post-[[streaming/combine-text-parts-xf]] parts vector. Stream metadata
  (`:usage`/`:finish`/`:error`) is filtered out and the rest is converted to
  the v2 at-rest format (see [[parts->storable-content]]) before storage, where each
  `:start` becomes a `step-start` part that history replay splits steps at. A
  text part that the agent loop added records `:origin \"agent-loop\"`. Usage is
  accumulated separately into the `usage` column; the error part body, if any,
  is captured into the `error` column via the `:error` kwarg; why the turn
  stopped early, if it did, is derived from those same parts into the
  `finish_reason` column, and whether a `length` stop filled the context window
  into `context_window_full`. `finished_at` gets `:finished-at`, or else the app database's time at this
  call, which is when the agent loop ended, and the turn's LLM call and tool call records that are still
  open are set to `aborted`, ended at the same time (see [[metabase.metabot.call-records]]). When the read
  of the app database's time fails, `finished_at` gets the time of this server, so the reply is still stored.

  Keyword args:
  - `:profile-id` — same value passed to [[start-turn!]]; tags the
     `message-persist-bytes` histogram. Defaults to `\"unknown\"` so callers
     without a profile (e.g. test helpers) don't fail.
  - `:finished?` — boolean (default true). Set `false` only for client-aborted
     turns; either way the placeholder's `:finished` flips from NULL to a
     concrete boolean so it stops being filtered as in-flight.
  - `:error` — JSON-serializable error payload; encoded into the `error` column.
  - `:turn-state` — the state this turn produced; stored in the `state` column
     when non-empty.
  - `:slack-msg-id`, `:channel-id` — backfill onto the assistant row when known
     at completion (Slack response posts mid-stream).
  - `:context-window-tokens` — window of the model the turn ran on. When the turn
     stopped at `length` with its context at or past it, `context_window_full` is
     set, so the turn reads as full later whatever model is configured then.
  - `:context-block` — the `<context>` block the agent sent before the user's message.
     It is stored as the row's first part, so that the row tells what the model read.
     For a web chat row, [[history]] replays the message with the same bytes and the
     provider can read it from its prompt cache. A Slack row is not replayed (see
     [[replayed-context]]).
  - `:full-context?` — whether `:context-block` holds all of the context, not only what
     the user is viewing (see [[replays-full-context?]]).
  - `:preload-parts` — the internal parts of the SQL dialect preload the agent sent after
     the user's message. They are stored before the first `step-start`, after the
     `<context>` part, so that [[history]] replays them at the same position (see
     [[replayed-skill-preloads]]).
  - `:finished-at` — when the agent loop ended, from [[turn-finished-at]]. A caller that told the client
     how long the turn took passes the time it measured to, so [[elapsed-ms]] of the stored row gives the
     client the same number again.
  - `:prompt-fingerprint` — the turn's prompt fingerprint (see
     [[metabase.metabot.agent.prompt-fingerprint/fingerprint]]), or nil for a turn that
     failed before the agent built its prompt. Its template name and hashes are stored in
     the `prompt_template`, `prompt_template_hash`, `custom_instructions_hash`,
     `tools_hash` and `system_prompt_hash` columns.
  - `:prompt-snapshots` — the texts that the hashes of `:prompt-fingerprint` name. Each is
     stored once, in `metabot_prompt_snapshot`, before the row gets its hashes (EE only, see
     [[metabase.metabot.prompt-snapshots/store-prompt-snapshots!]]). A text that fails to
     store does not fail the turn: the row keeps its hash, and names no snapshot."
  [assistant-msg-id parts
   & {:keys [profile-id finished? error slack-msg-id channel-id turn-state context-window-tokens context-block
             full-context? preload-parts finished-at prompt-fingerprint prompt-snapshots]
      :or   {finished? true}}]
  (let [turn-state     (not-empty turn-state)
        usage          (extract-usage parts)
        context-tokens (extract-context-tokens parts)
        finish-reason  (self.core/parts->incomplete-finish-reason parts)
        finished-at    (or finished-at
                           ;; A failed read must not lose the reply. With this server's time the row still gets its
                           ;; content, usage and status, and only this row has a duration from two clocks.
                           (try
                             (turn-finished-at)
                             (catch Exception e
                               (log/warn e (str "Failed to read the end time of a turn from the app database;"
                                                " using the time of this server"))
                               (OffsetDateTime/now))))
        ;; used-table extraction needs the raw internal parts before conversion trims
        ;; tool outputs, so it can see keys the stored format discards, e.g. `:transform`
        kept-parts     (->> parts
                            (remove #(#{:start :usage :finish :error} (:type %)))
                            (filter streaming/persistable-data-part?))
        content        (cond->> (parts->storable-content (concat preload-parts parts))
                         context-block (into [{:type context-part-type
                                               :data {:block context-block :full (boolean full-context?)}}]))]
    (analytics/observe! :metabase-metabot/message-persist-bytes
                        {:profile-id (or profile-id "unknown")}
                        (u/string-byte-count (json/encode content)))
    (when (seq prompt-snapshots)
      (prompt-snapshots/store-prompt-snapshots! prompt-snapshots))
    ;; Before the message UPDATE, so a reader that sees `finished_at` set on the message sees no open record that this
    ;; turn will still close here. A tool that is still running writes its own end later, over `aborted`.
    (call-records/abort-open-calls! assistant-msg-id finished-at)
    (metabot-message/update-metabot-messages! [(cond-> {:id             assistant-msg-id
                                                        :data           content
                                                        :data_version   schema.v2/current-data-version
                                                        :usage          usage
                                                        :total_tokens   (->> (vals usage)
                                                                             (map #(+ (:prompt %) (:completion %)))
                                                                             (reduce + 0))
                                                        :context_tokens context-tokens
                                                        :finished       (boolean finished?)
                                                        :finished_at    finished-at
                                                        ;; Recorded whatever else the turn did: a turn the client
                                                        ;; abandoned, or one that also errored, was still truncated
                                                        ;; or filtered, and support and EE analytics read that back.
                                                        ;; `row->status` ranks aborted and errored ahead of it, so
                                                        ;; the status the client sees is unchanged.
                                                        :finish_reason  finish-reason
                                                        :error          (safe-encode-error error)}
                                                 turn-state   (assoc :state turn-state)
                                                 prompt-fingerprint
                                                 (merge (prompt-fingerprint-columns prompt-fingerprint))
                                                 slack-msg-id (assoc :slack_msg_id slack-msg-id)
                                                 channel-id   (assoc :channel_id channel-id)
                                                 ;; Set only on a full turn, so every other row keeps NULL.
                                                 (filled-context-window? finish-reason context-tokens context-window-tokens)
                                                 (assoc :context_window_full true))])
    ;; Hand the (potentially slow) used-table extraction + insert off to a background worker *after* the message
    ;; UPDATE commits, so it neither blocks nor fails the turn. The assistant row already exists, so its
    ;; `message_id` FK is valid even before the UPDATE completes.
    (used-tables/record-used-tables! assistant-msg-id kept-parts)))

(defn leaf-message
  "The conversation's most recent, non-deleted assistant message, or nil.
  Filters to :assistant so a deleted trailing reply doesn't fall back to a user row."
  [conversation-id]
  (metabot.db/leaf-assistant-message conversation-id))

(defn leaf-external-id
  "The [[leaf-message]]'s `external_id`, or nil."
  [conversation-id]
  (:external_id (leaf-message conversation-id)))

(def ^:private hidden-query-results
  "Replayed in place of a stored query result while query execution is off."
  "Results hidden: query execution is turned off.")

(defn- hidden-query-results?
  "Whether the stored output of tool `part` holds query results that must not reach the model.
  Turning query execution off hides them without changing what is stored, so turning it on again restores them."
  [part]
  (and (not (metabot.settings/metabot-query-execution-enabled?))
       (metabot.tools/query-result-tool? (schema.v2/tool-part-name part))))

(def ^:private hidden-build-rows-note
  "Replayed after the text of a query build that ran, in place of its rows, while query execution is off.
  The kept instructions say the rows follow, so the note says the model read them earlier and they are hidden now."
  (str hidden-query-results " You read the rows of this query earlier, when query execution was on."
       " They are hidden now. Do not state their values again, and do not say that your earlier answers were wrong."))

(def ^:private hidden-build-failure-note
  "Replayed after the text of a query build whose run failed or was refused, in place of the reason, while query
  execution is off. The kept instructions say the reason follows, so the note says it is hidden."
  "The reason it did not run is hidden: query execution is turned off.")

(def ^:private build-cuts
  "Where a query build's output stops while query execution is off, and the note that replaces the rest.
  The run text of a build comes after its instructions and starts with one of these markers."
  [["<query_results query_id=\"" hidden-build-rows-note]
   ["\nThe query did not run: "    (str "\n" hidden-build-failure-note)]])

(defn- input-row-limit
  "The `row_limit` of the stored tool `input`, a map or its JSON text. An input that is not a map, or the JSON text of
  one, counts as one with a `row_limit`, so its rows stay hidden."
  [input]
  (let [args (if (string? input)
               (try (json/decode input) (catch Exception _ ::unreadable))
               input)]
    (if (map? args)
      (or (get args :row_limit) (get args "row_limit"))
      ::unreadable)))

(defn- hidden-build-rows?
  "Whether `part` is a query build that was asked to run its query, while query execution is off."
  [part]
  (and (not (metabot.settings/metabot-query-execution-enabled?))
       (contains? metabot.tools/query-generation-tool-names (schema.v2/tool-part-name part))
       (some? (input-row-limit (:input part)))))

(defn- first-build-cut
  "The `[index note]` of the [[build-cuts]] marker that comes first in `text`, or nil when `text` holds none."
  [text]
  (->> build-cuts
       (keep (fn [[marker note]]
               (when-let [i (str/index-of text marker)]
                 [i note])))
       (sort-by first)
       first))

(defn- build-text-without-rows
  "The text of a build's stored `output` without its run text, followed by a note.
  The text stops at the first marker of its rows or of its failure. With neither marker, as when `row_limit` was
  ignored, only a note with the query ID is left."
  [output]
  (let [text (self.core/tool-result-text output)]
    (if-let [[i note] (first-build-cut text)]
      (str (subs text 0 i) note)
      (str (if-let [query-id (get-in output [:structured_output :query-id])]
             (str "Query " query-id)
             "A query")
           " was built. Its results are hidden: query execution is turned off."))))

(defn tool-part->llm-messages
  "A stored v2 tool part → LLM history pair: the assistant tool call plus its
  tool result. An unresolved (`input-available`) call is paired with a
  synthetic interrupted result by default, so an aborted turn's partial content
  stays replayable rather than being silently dropped. Pass
  `:on-unresolved :skip` to drop it instead (Slack replays only completed tool
  calls and gets assistant text from its own thread copy).
  The result of a failed (`output-error`) call has `:is_error true`, and `:error` with the stored class and code of
  the failure (see [[replayed-error]]). A blank `errorText` replays as
  [[metabase.metabot.self.core/failed-tool-result-text]], which is the text that the adapters send for it.

  The result text is the text that the adapters sent in the turn that stored the part (see
  [[metabase.metabot.self.core/tool-result-text]]), so the next turn's request starts with the same bytes. There are
  three exceptions:
  - While query execution is off, a stored query result is replaced with a note that it is hidden. A query build
    with a `row_limit` keeps its text before its rows or its failure, or only a note when it holds neither.
  - A row stored while persistence kept only the first sentence of an undeclared failure's text, not the text that was
    sent, replays that stored sentence.
  - A successful result whose `:output` (or the result itself, when it is not a map) is not a string replays as the
    text of its JSON round trip, because the part is stored as JSON. For example, `:ok` is sent as `\":ok\"` and
    replayed as `\"ok\"`."
  ([part] (tool-part->llm-messages part nil))
  ([part {:keys [on-unresolved]}]
   (when (schema.v2/tool-part? part)
     (let [{:keys [state input output errorText toolCallId]} part
           error   (when (= "output-error" state) (replayed-error part))
           content (case state
                     "output-available" (cond
                                          (hidden-query-results? part) hidden-query-results
                                          (hidden-build-rows? part)    (build-text-without-rows output)
                                          :else                        (self.core/tool-result-text output))
                     "output-error"     (if (str/blank? errorText)
                                          self.core/failed-tool-result-text
                                          errorText)
                     "input-available"  (when-not (= on-unresolved :skip)
                                          "Tool execution interrupted by user")
                     nil)]
       (when content
         [{:role       :assistant
           :tool_calls [{:id        toolCallId
                         :name      (schema.v2/tool-part-name part)
                         :arguments (if (string? input)
                                      input
                                      (json/encode (or input {})))}]}
          (cond-> {:role         :tool
                   :tool_call_id toolCallId
                   :content      content}
            ;; The Claude and Gemini adapters mark a failed result as they marked it in the turn that
            ;; failed, so the next turn's request starts with the bytes that this turn sent. The other
            ;; adapters send only the text, with no mark in either turn.
            (= "output-error" state) (assoc :is_error true)

            ;; The class and the code of the failure (not its message for the user), for the eval trace and
            ;; the debug log.
            error (assoc :error error))])))))

(defn- message-text
  [{:keys [data]}]
  (->> data
       (filter schema.v2/text-part?)
       (map :text)
       str/join))

(defn- user-row->llm-message
  "The user's message as the agent sent it: the `<context>` block that the `reply` replays, if any (see
  [[replayed-context]]), then the text."
  [message reply]
  {:role    :user
   :content (str (:block (replayed-context reply)) (message-text message))})

(defn- row-steps
  "The parts of the assistant row `data`, split into steps (vectors of parts) at each `step-start` part.

  Each LLM call of the turn starts at a `step-start` part, so each step after the first holds the parts of one call.
  The first step holds the parts before the first `step-start`, such as the `<context>` data part and the SQL dialect
  preload. It is empty when there are no such parts. A row migrated from v1 has no `step-start` parts, so it does not
  record which parts each call made: there, each part is a step of its own."
  [data]
  (if (some #(= "step-start" (:type %)) data)
    (reduce (fn [steps part]
              (if (= "step-start" (:type part))
                (conj steps [])
                (conj (pop steps) (conj (peek steps) part))))
            [[]]
            data)
    (map vector data)))

(defn- part->llm-messages
  "The LLM history messages for one stored `part`: a text message, a tool call and its result, or nil. Text that is
  only whitespace replays too: the request leaves it out, as it leaves it out of the steps of the turn that made it
  (see `metabase.metabot.agent.messages/build-message-history`)."
  [part]
  (cond
    (schema.v2/text-part? part)
    [{:role :assistant :content (:text part)}]

    (schema.v2/tool-part? part)
    (tool-part->llm-messages part)))

(defn- step->llm-messages
  "The LLM history messages for one step's `parts`: text and tool calls in order, then results in call order."
  [parts]
  ;; The agent loop sends a step in this order, because [[metabase.metabot.self.core/tool-executor-xf]] adds the
  ;; results after the LLM call ends. Any other order changes the start of the next turn's request, and the prompt
  ;; cache misses.
  (let [messages (mapcat part->llm-messages parts)
        result?  #(= :tool (:role %))]
    (concat (remove result? messages)
            (filter result? messages))))

(defn- last-step->llm-messages
  "The LLM history messages for `parts`, the last step of an assistant row.

  The step replays as [[step->llm-messages]] replays it, with one exception. When the last text part follows the last
  tool part and has the origin `\"agent-loop\"`, it replays after the results. That is the text that
  [[metabase.metabot.agent.core/ended-loop-state]] adds after the results when the loop ends, such as a terminal
  error or the step-limit notice. No request of the turn sent that text, so the move keeps the prefix that the turn
  sent.

  Text with no origin keeps step order: the text of an LLM response, and all text of a row stored before the origin
  existed."
  [parts]
  (let [index-of   (fn [pred] (last (keep-indexed #(when (pred %2) %1) parts)))
        text-index (index-of schema.v2/text-part?)
        tool-index (index-of schema.v2/tool-part?)]
    (if (and text-index tool-index (< tool-index text-index)
             (= "agent-loop" (:origin (nth parts text-index))))
      (concat (step->llm-messages (concat (take text-index parts) (drop (inc text-index) parts)))
              (part->llm-messages (nth parts text-index)))
      (step->llm-messages parts))))

(defn- assistant-row->llm-messages
  "The LLM history messages for the assistant `row`, step by step.

  Each step before the last replays as [[step->llm-messages]] replays it, and the last as [[last-step->llm-messages]]
  replays it."
  [{:keys [data]}]
  (let [steps (row-steps data)]
    (into []
          cat
          [(mapcat step->llm-messages (butlast steps))
           (last-step->llm-messages (vec (last steps)))])))

(defn- rows->turns
  [rows]
  (reduce (fn [turns row]
            (if (or (user-row? row) (empty? turns))
              (conj turns [row])
              (update turns (dec (count turns)) conj row)))
          []
          rows))

(defn- replayable-turn
  [turn-rows]
  (let [rows  (remove :deleted_at turn-rows)
        reply (last (filter assistant-row? rows))]
    (when (replayable-assistant-row? reply)
      {:rows rows :reply reply})))

(defn first-non-forked-user-message
  "Return the first non-blank user message from a live replayable turn.

  `messages` must be in reader order. Soft-deleted rows are ignored, as are
  messages cloned from a source conversation when this one was forked
  (`forked_from_message_id` set), so a fork's title is generated from the first
  message the user actually sends after forking rather than the inherited prefix.
  Returns `{:content <text> :profile-id <profile-id>}`, or nil when no turn
  qualifies."
  [messages]
  (some (fn [turn-rows]
          (when-let [{:keys [rows]} (replayable-turn turn-rows)]
            (when-let [user-row (u/seek user-row? rows)]
              (let [content (message-text user-row)]
                (when-not (str/blank? content)
                  {:content content :profile-id (:profile_id user-row)})))))
        (rows->turns (remove :forked_from_message_id messages))))

(defn- turn->llm-messages
  [turn-rows]
  (when-let [{:keys [rows reply]} (replayable-turn turn-rows)]
    (let [user-row (u/seek user-row? rows)]
      (concat (when user-row [(user-row->llm-message user-row reply)])
              (assistant-row->llm-messages reply)))))

(defn replays-full-context?
  "Whether the [[history]] of `messages` replays a full `<context>` block.

  A full block holds all of the context. The agent sends that block in the first turn of a conversation. Later turns
  send only the time and what the user is viewing (see `metabase.metabot.agent.messages/render-context-block`). A
  history has no full block when the conversation is new, when its first turn failed or could not read the user
  information, when its earlier turns were stored before the agent stored their blocks, or when all of its earlier
  turns are Slack turns (see [[replayed-context]]): then the next turn sends one."
  [messages]
  ;; This function assumes that the full block in the history was rendered for the user who sends this turn. It does
  ;; not check whose block it is.
  ;; Warning: this assumption fails today, because a superuser can post in another user's conversation. The fix needs
  ;; more than the user row's `user_id`.
  ;; TODO: fix this case (BOT-2718).
  ;; Slack Metabot stores the block and does not replay it. It sends the full context on every turn (see
  ;; `metabase.slackbot.streaming`). To replay the block there too is a possible improvement.
  (boolean (some (fn [turn-rows]
                   (some-> (replayable-turn turn-rows) :reply replayed-context :full))
                 (rows->turns messages))))

(defn- preload-part?
  "Whether the stored `part` is a SQL dialect preload (see `metabase.metabot.skills/dialect-preload-parts`), and not a
  `load_skill` call of the model."
  [part]
  (and (schema.v2/tool-part? part)
       (str/starts-with? (str (:toolCallId part)) skills/preload-call-id-prefix)))

(defn replayed-skill-preloads
  "The ids, as strings, of the SQL dialect skills that the [[history]] of `messages` preloads.

  It reads only the turns that [[history]] replays. A failed turn, a deleted answer and a row stored before the agent
  stored its preload give none, so the next turn on that engine sends the preload."
  [messages]
  (into #{}
        (comp (keep replayable-turn)
              (mapcat (comp :data :reply))
              (filter preload-part?)
              (mapcat #(get-in % [:input :ids])))
        (rows->turns messages)))

(mu/defn history :- ::metabot.schema/messages
  "Reconstruct a conversation's LLM message history from its live
  `metabot_message` `messages` (in reader order, e.g. from [[live-messages]]):
  errored and in-flight turns are dropped, aborted turns replay their partial
  content."
  [messages :- [:sequential ::metabot.schema/metabot-message]]
  (into []
        (mapcat turn->llm-messages)
        (rows->turns messages)))

(defn set-response-slack-msg-id!
  "Backfill slack_msg_id on a MetabotMessage by primary key."
  [msg-id slack-msg-id]
  (when (and msg-id slack-msg-id)
    (metabot-message/update-metabot-messages! [{:id msg-id :slack_msg_id slack-msg-id}])))

(defn set-conversation-title-if-missing!
  "Set a conversation title only when it has not already been generated."
  [conversation-id title]
  (when (and conversation-id (not (str/blank? title)))
    (metabot-conversation/set-metabot-conversation-title-if-missing! conversation-id title)))

(defn conversation-title
  "Return the current persisted title for a conversation."
  [conversation-id]
  (when conversation-id
    (metabot.db/conversation-title conversation-id)))

;;; ---------------------------------------- Chat message conversion ----------------------------------------

(defn- convert-content-block
  "Convert a single v2 part from `:data` into a frontend message part.
   Returns nil for parts that should be skipped: unknown types, and what only the model
   read (the `<context>` block and the SQL dialect preload).

   `row-role` decides whether text parts render as user or agent parts — v2
   text parts carry no role of their own. The owning message carries the row's
   `external_id`; the per-block `:id` stays unique."
  [row-role part]
  (cond
    ;; the SQL dialect preload is what the model read, not a call it made; it is a tool part, so this
    ;; branch comes before the tool branch
    (preload-part? part)
    nil

    (schema.v2/text-part? part)
    {:id      (str (random-uuid))
     :role    (if (= :user row-role) "user" "agent")
     :type    "text"
     :message (:text part)}

    (schema.v2/tool-part? part)
    (cond-> {:id     (:toolCallId part)
             :role   "agent"
             :type   "tool_call"
             :name   (schema.v2/tool-part-name part)
             :args   (when-let [i (:input part)] (if (string? i) i (json/encode i)))
             :status "ended"}
      (= "output-available" (:state part))
      (assoc :result (when (some? (:output part)) (json/encode (:output part))) :is_error false)

      ;; errored calls store no output — :result stays nil, matching the
      ;; pre-v2 chat shape the FE renders
      (= "output-error" (:state part))
      (assoc :result nil :is_error true))

    ;; the `<context>` block is what the model read, not part of the chat
    (= context-part-type (:type part))
    nil

    (schema.v2/data-part? part)
    {:id   (str (random-uuid))
     :role "agent"
     :type "data_part"
     :part {:type (:type part)
            :data (:data part)}}

    :else nil))

(defn- message->parts
  "The row's `:data` blocks as frontend message parts."
  [message]
  (into [] (keep #(convert-content-block (:role message) %)) (:data message)))

(defn- decode-error
  "JSON-decode a row's `:error` column value (a string written by
  `finalize-assistant-turn!`). Falls back to the raw value if it's not a JSON object."
  [error]
  (if (string? error)
    (try (json/decode+kw error)
         (catch Exception _ error))
    error))

(defn- errored-agent-row?
  [m]
  (and (= :assistant (:role m))
       (some? (:error m))))

(defn- context-full-row?
  "Whether the errored assistant `row` is a turn the provider rejected as too long for the context window."
  [row]
  (= self.core/context-full-error-code (:error-code (decode-error (:error row)))))

(defn- drop-errored-pairs
  "Strip errored assistant rows and the user prompt before each, except a context-full turn.

  A context-full turn stays, so a reloaded conversation still reads as full."
  [messages]
  (reduce (fn [acc msg]
            (cond
              (not (errored-agent-row? msg)) (conj acc msg)
              (context-full-row? msg)        (conj acc msg)
              (= :user (:role (peek acc)))   (pop acc)
              :else                          acc))
          []
          messages))

(def ^:private placeholder-grace-period-ms
  "How long an unfinished placeholder row is treated as an in-flight stream rather
  than a crashed/aborted turn. Generous enough to cover any plausible live agent
  loop — there is no client-independent LLM timeout, so a long-running turn can
  easily exceed several minutes. Readers older than this expose an aborted status.

  Bias: this is the 'show a still-running stream as aborted' window vs. the
  'show a crashed turn as absent' window. The first is more user-visible (a
  mid-stream refresh would alert 'Response was interrupted' for a turn that's
  actually fine), so prefer the longer window."
  (* 30 60 1000))

(defn- ->instant
  "Coerce a t2-returned datetime value to a `java.time.Instant`. Postgres returns
  `OffsetDateTime`; H2 typically returns `LocalDateTime`."
  ^Instant [v]
  (cond
    (instance? Instant v)        v
    (instance? OffsetDateTime v) (.toInstant ^OffsetDateTime v)
    (instance? LocalDateTime v)  (.toInstant ^LocalDateTime v ZoneOffset/UTC)
    :else                        (do (log/warnf "Unhandled datetime type %s of a metabot_message; cannot compare it"
                                                (some-> v class .getName))
                                     nil)))

(defn elapsed-ms
  "How long the server worked on a reply, in milliseconds: from `created-at`, the `created_at` of its
  MetabotMessage, which [[start-turn!]] stamps, to `finished-at`, its `finished_at`. Nil when either is
  missing. Both are times of the app database's clock (see [[turn-finished-at]]). Never negative: on a row
  from before that, `created_at` is the app database's time and `finished_at` is this server's.

  The live stream sends this number as `finish.messageMetadata.elapsedMs`, and a reply read back from the
  app database gets it as `elapsedMs`."
  [created-at finished-at]
  (when (and created-at finished-at)
    (when-let [start (->instant created-at)]
      (when-let [end (->instant finished-at)]
        (max 0 (.toMillis (java.time.Duration/between start end)))))))

(defn- placeholder-still-active?
  [{:keys [role finished created_at deleted_at]}]
  (and (= :assistant role)
       (nil? finished)
       (nil? deleted_at)
       (some? created_at)
       (when-let [then (->instant created_at)]
         (< (.toMillis (java.time.Duration/between then (Instant/now)))
            placeholder-grace-period-ms))))

(def ^:private known-finish-reason
  "The stopped-early reasons this build can render, as a lookup. Any other stored value — one written
  by a newer build — reads as a plain completed turn rather than reaching the client as a status
  variant it cannot model."
  #{"length" "content-filter" "tool-calls"})

(defn- error->client-error
  "The stored error as the client reads it: a stored `:error-code` is also its `:type`.

    {:error-code \"ai_provider_context_full\" :message \"m\"}
    => {:error-code \"ai_provider_context_full\" :message \"m\" :type \"ai_provider_context_full\"}

  The live stream hands the client the same code as `error.type` (`finish.messageMetadata.errorCode`)."
  [error]
  (cond-> error
    (and (map? error) (:error-code error)) (assoc :type (:error-code error))))

(defn- row->status
  "The message's status, from its own `finished` / `error` / `finish_reason` / `context_window_full` columns.

  Absent `:finished` means success; explicit `nil` past the grace window is a crashed
  placeholder and reads as aborted."
  [row]
  ;; Branch order is the precedence: a row can carry a reason and still be aborted or errored, and
  ;; what the client saw happen to the turn outranks why the model stopped.
  (let [stored-reason (:finish_reason row)
        finish-reason (known-finish-reason stored-reason)]
    (cond
      (placeholder-still-active? row)
      {:type "in_progress"}

      (some? (:error row))
      {:type "errored" :error (error->client-error (decode-error (:error row)))}

      (and (contains? row :finished) (not (true? (:finished row))))
      {:type "aborted"}

      finish-reason
      (cond-> {:type "incomplete" :finishReason finish-reason}
        (and (= "length" finish-reason) (:context_window_full row)) (assoc :contextWindowFull true))

      :else
      (do
        (when (some? stored-reason)
          ;; This build has no copy to show for a reason it doesn't know, so the turn reads as a
          ;; normal completed one and the reason is thrown away. Warn so it leaves a trace: the
          ;; row came either from a newer build or from a bad write.
          (log/warnf "Unknown metabot_message.finish_reason %s on message %s; reading it as a completed turn"
                     (pr-str stored-reason) (:id row)))
        {:type "done"}))))

(defn- message->client-message
  "Convert one `MetabotMessage` row into its client shape: the row's parts, plus
  the optional `external_id` and status the row itself carries. Rows with no
  renderable parts are still fully represented."
  [row]
  (let [status  (row->status row)
        elapsed (elapsed-ms (:created_at row) (:finished_at row))]
    (cond-> {:id     (or (:external_id row) (str (:id row)))
             :role   (if (= :user (:role row)) "user" "agent")
             :parts  (if (= "in_progress" (:type status))
                       []
                       (message->parts row))
             :status status}
      (:external_id row)    (assoc :externalId (:external_id row))
      (:context_tokens row) (assoc :contextTokens (:context_tokens row))
      elapsed               (assoc :elapsedMs elapsed))))

(defn messages->client-messages
  "Convert a seq of `MetabotMessage` model instances into their client shape, one
  per row. Errored pairs are dropped, except context-full turns, unless `:include-errored? true`."
  ([messages] (messages->client-messages messages nil))
  ([messages {:keys [include-errored?]}]
   (mapv message->client-message
         (if include-errored? messages (drop-errored-pairs messages)))))

(defn failed-assistant-row?
  "Did the assistant `row`'s turn end with an error or an abort?"
  [row]
  (or (some? (:error row))
      (false? (:finished row))))

(defn messages->threaded-client-messages
  "Convert ordered live and deleted rows to client messages with parent pointers.
  With `:include-rewound-errors?`, a turn whose prompt was soft-deleted is also
  kept when it errored or was aborted (a rewound failed turn), as a dead branch the main thread
  does not descend from; by default such turns are dropped."
  ([messages] (messages->threaded-client-messages messages nil))
  ([messages {:keys [include-rewound-errors?]}]
   (loop [turns (rows->turns messages), parent-id nil, client-messages []]
     (if-let [turn (first turns)]
       (let [prompt-row   (u/seek #(= :user (:role %)) turn)
             prompt-live? (and prompt-row (nil? (:deleted_at prompt-row)))
             failed?      (and include-rewound-errors?
                               (some #(and (= :assistant (:role %)) (failed-assistant-row? %)) turn))]
         (if (and prompt-row (or prompt-live? failed?))
           (let [prompt-message (assoc (message->client-message prompt-row) :parent_message_id parent-id)
                 assistant-rows (filterv #(= :assistant (:role %)) turn)
                 attempts       (mapv #(assoc (message->client-message %)
                                              :parent_message_id (:id prompt-message))
                                      assistant-rows)
                 kept-last-id   (->> (map vector assistant-rows attempts)
                                     (keep (fn [[row message]]
                                             (when (nil? (:deleted_at row)) (:id message))))
                                     last)]
             (recur (rest turns)
                    (if prompt-live? (or kept-last-id (:id prompt-message)) parent-id)
                    (into (conj client-messages prompt-message) attempts)))
           (recur (rest turns) parent-id client-messages)))
       client-messages))))

(defn conversation-detail
  "Conversation-with-chat-messages snapshot. Nil if not found.

  `:saved_entities` lists the live (non-archived) cards saved out of this
  conversation (origin columns on `report_card`), keyed by the generated chart id
  so a reloaded conversation can mark its inline charts as saved. Deliberately ids
  only — including display fields like the card name would leak content that other
  conversation participants may not be able to read; readers resolve names through
  the permission-checked card API."
  [conversation-id]
  (when-let [conv (metabot.db/conversation conversation-id)]
    (let [messages (live-messages conversation-id)]
      {:conversation_id             (:id conv)
       :created_at                  (:created_at conv)
       :title                       (:title conv)
       :user_id                     (:user_id conv)
       :forked_from_conversation_id (:forked_from_conversation_id conv)
       :state                       (conversation-state messages)
       :saved_entities              (mapv (fn [{:keys [id metabot_chart_id]}]
                                            {:card_id  id
                                             :chart_id metabot_chart_id})
                                          (metabot.db/saved-cards-for-conversation conversation-id))
       :messages                    (messages->client-messages messages)})))

;;; ---------------------------------------- Forking ----------------------------------------

(defn- forked-message-row
  "Build the insert map for a cloned message: a fresh `external_id`, `user-id`
  attribution, and no timestamps so `created_at` is stamped anew by the DB
  default. Token usage is zeroed (`total_tokens` 0, `usage` nil) so a fork never
  double-counts tokens in the analytics views. `forked_from_message_id` records
  the source row so the copied prefix can be told apart from messages added after
  the fork. The prompt fingerprint columns are copied, so a copied turn still tells
  which prompt and tools produced it."
  [new-conversation-id user-id {:keys [id data data_version role profile_id ai_proxied finished error state
                                       context_tokens finish_reason context_window_full prompt_template
                                       prompt_template_hash custom_instructions_hash tools_hash
                                       system_prompt_hash]}]
  (cond-> {:conversation_id        new-conversation-id
           :data                   data
           :data_version           data_version
           :role                   role
           :profile_id             profile_id
           :external_id            (str (random-uuid))
           :total_tokens           0
           :usage                  nil
           :context_tokens         context_tokens
           :ai_proxied             (boolean ai_proxied)
           :user_id                user-id
           :forked_from_message_id id}
    (some? finished)            (assoc :finished finished)
    (some? error)               (assoc :error error)
    (some? state)               (assoc :state state)
    (some? finish_reason)       (assoc :finish_reason finish_reason)
    (some? context_window_full) (assoc :context_window_full context_window_full)
    (some? prompt_template)          (assoc :prompt_template prompt_template)
    (some? prompt_template_hash)     (assoc :prompt_template_hash prompt_template_hash)
    (some? custom_instructions_hash) (assoc :custom_instructions_hash custom_instructions_hash)
    (some? tools_hash)               (assoc :tools_hash tools_hash)
    (some? system_prompt_hash)       (assoc :system_prompt_hash system_prompt_hash)))

(mu/defn fork-conversation!
  "Fork `conversation-id` at the assistant message identified by `fork-external-id`,
  cloning the live messages from the thread start up through that message into a
  brand-new conversation owned by `user-id`.

  The fork target must be a live, finished, non-errored assistant message —
  returns nil otherwise, creating nothing. Cloned rows share the conversation and
  message insert shapes used by [[start-turn!]] but with fresh `id`/`external_id`s,
  `user-id` attribution, DB-stamped `created_at`, and zeroed token usage. Returns
  the new conversation id.

  The LLM call and tool call records of the cloned messages are not copied (see
  [[metabase.metabot.call-records]]): the fork made none of those calls. A count of tool
  calls from `metabot_tool_call` is therefore lower for a fork than a count of the tool
  parts in its message data."
  [conversation-id  :- :string
   fork-external-id :- :string
   user-id          :- pos-int?]
  (let [messages          (live-messages conversation-id)
        [before [target]] (split-with #(not= fork-external-id (:external_id %)) messages)]
    (when (and target
               (assistant-row? target)
               (nil? (:error target))
               (true? (:finished target)))
      (let [to-clone            (conj (vec before) target)
            new-conversation-id (str (random-uuid))]
        (t2/with-transaction [_conn]
          (metabot-conversation/create-metabot-conversations! [{:id                          new-conversation-id
                                                                :user_id                     user-id
                                                                :forked_from_conversation_id conversation-id}])
          (metabot-message/create-metabot-messages! (mapv #(forked-message-row new-conversation-id user-id %) to-clone)))
        new-conversation-id))))
