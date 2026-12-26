(ns metabase.metabot.schema
  (:require
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.lib.util :as lib.util]
   [metabase.metabot.query-repair :as query-repair]
   [metabase.metabot.schema.v2 :as schema.v2]
   [metabase.models.schema :as models.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::curation-gates
  "Which curation signals count, as [[metabase.metabot.curation/feature-gates]] gives them."
  [:map {:closed true}
   [:verified?      :boolean]
   [:official?      :boolean]
   [:remote-synced? :boolean]
   [:library?       :boolean]])

(mr/def ::role
  [:enum
   {:encode/api-request u/->snake_case_en
    :decode/api-response keyword}
   :system :user :assistant :tool])

(mr/def ::message
  [:map
   [:role                          ::role]
   [:content    {:optional true}   [:maybe :string]]
   [:tool_calls {:optional true}   [:maybe [:vector [:map
                                                     [:id :string]
                                                     [:name :string]
                                                     [:arguments :string]]]]]
   [:tool_call_id {:optional true} [:maybe :string]]])

(mr/def ::messages
  [:sequential ::message])

(mr/def ::state-map-key
  "A dynamic state-map key, normalized to its canonical string representation."
  [:string {:decode/normalize lib.schema.common/normalize-string-key}])

(mr/def ::query
  "An MBQL 5 or legacy query in any state of normalization, as it round-trips through tool-call JSON or persisted turn
  state. Normalizing repairs a structured query that lost its `:lib/*` keys, so every tool reads a valid MBQL 5 query;
  see [[query-repair/repair-stripped-query]]."
  [:schema {:decode/normalize query-repair/repair-stripped-query}
   ::lib.util/query-like])

(mr/def ::todo
  "A todo item in conversation state persisted while Metabot had todo tools. `:todos` stays in [[::state]], a
  closed map, so those conversations still validate."
  [:map {:closed true}
   [:id :string]
   [:content  {:optional true} [:maybe :string]]
   [:status   {:optional true} [:maybe [:enum "pending" "in_progress" "completed" "cancelled"]]]
   [:priority {:optional true} [:maybe [:enum "high" "medium" "low"]]]])

(mr/def ::chart-timeline-event
  [:map {:closed true}
   [:name :string]
   [:description {:optional true} [:maybe :string]]
   [:timestamp :string]])

(mr/def ::column-info
  "A chart column's name and inferred type, as sent for chart analysis. Mirrors
  `metabase.metabot.context/ColumnInfoSchema`."
  [:map {:closed true}
   [:name :string]
   [:type {:optional true} [:maybe (into [:enum] #{"number" "string" "date" "datetime" "time" "boolean" "null"})]]])

(mr/def ::row-value.object
  "An object cell value in a chart series, forwarded as it arrived."
  [:map {:closed false, :description "an object cell value"}])

(mr/def ::references
  "The references a client attaches to a Metabot request, forwarded as they arrived."
  [:map {:closed false, :description "Metabot request references"}])

(mr/def ::row-value
  "One cell value in a chart series. The `object` arm is never read by this code -- it's forwarded to the
  interestingness stats/repr code as-is -- so it's opaque rather than typed. Mirrors
  `metabase.metabot.context/RowValueSchema`."
  [:maybe [:or :string number? :boolean ::row-value.object]])

(mr/def ::chart-data
  "One pre-materialized table of raw chart data (columns + rows). Mirrors
  `metabase.metabot.context/ChartDataSchema`."
  [:map {:closed true}
   [:columns [:sequential ::column-info]]
   [:rows [:sequential [:sequential [:or :string number?]]]]])

(mr/def ::series-config
  "One series of a chart, pre-materialized by the frontend for `analyze_chart`. Mirrors
  `metabase.metabot.context/SeriesConfigSchema`."
  [:map {:closed true}
   [:x ::column-info]
   [:y {:optional true} [:maybe ::column-info]]
   [:x_values {:optional true} [:maybe [:sequential ::row-value]]]
   [:y_values {:optional true} [:maybe [:sequential ::row-value]]]
   [:display_name :string]
   [:chart_type [:or :string :keyword]]
   [:stacked {:optional true} [:maybe :boolean]]])

(mr/def ::chart-config
  "A `chart_configs` entry: a chart's title, pre-materialized series data, and the query that produced it.
  Mirrors `metabase.metabot.context/ChartConfigSchema`."
  [:map {:closed true}
   [:title {:optional true} [:maybe :string]]
   [:description {:optional true} [:maybe :string]]
   [:data {:optional true} [:maybe [:sequential ::chart-data]]]
   [:series {:optional true} [:maybe (ms/string-keyed-map ::series-config)]]
   [:timeline_events {:optional true} [:maybe [:sequential ::chart-timeline-event]]]
   [:query {:optional true} [:maybe ::query]]
   [:display_type {:optional true} [:maybe [:or :string :keyword]]]])

(mr/def ::chart
  [:map {:closed true}
   [:chart_id {:optional true} [:maybe :string]]
   [:query_id {:optional true} [:maybe :string]]
   [:queries {:optional true} [:maybe [:sequential [:maybe ::query]]]]
   ;; The title and description a tool gave the chart, which an edit of the chart that gives none keeps.
   [:title {:optional true} [:maybe :string]]
   [:description {:optional true} [:maybe :string]]
   [:visualization_settings {:optional true}
    [:maybe [:map {:closed true}
             [:chart_type {:optional true} [:maybe [:or :string :keyword]]]
             ;; The number formats the model gave the chart's columns. See `metabase.metabot.tools.charts.settings`.
             [:column_settings {:optional true} [:maybe ::lib.schema.visualization/column-settings]]]]]
   [:timeline_events {:optional true} [:maybe [:sequential ::chart-timeline-event]]]
   [:chart_config {:optional true} [:maybe ::chart-config]]])

(mr/def ::transform.target
  [:map {:closed true}
   [:type [:or [:= :table] [:= "table"]]]
   [:name {:optional true} [:maybe :string]]
   [:database {:optional true} [:maybe :int]]
   [:schema {:optional true} [:maybe :string]]])

(mr/def ::transform.source-table
  "One entry of a Python transform's `source-tables`. Mirrors
  `metabase.metabot.context/TransformSourceTableSchema`."
  [:map {:closed true}
   [:alias :string]
   [:table_id {:optional true} [:maybe :int]]
   [:schema {:optional true} [:maybe :string]]
   [:database_id {:optional true} [:maybe :int]]])

(mr/def ::transform.source
  [:multi {:dispatch (comp keyword :type)}
   [:query [:map {:closed true}
            [:type [:or [:= :query] [:= "query"]]]
            [:query {:optional true} [:maybe ::query]]]]
   [:python [:map {:closed true}
             [:type [:or [:= :python] [:= "python"]]]
             [:body {:optional true} [:maybe :string]]
             [:source-database {:optional true} [:maybe :int]]
             [:source-tables {:optional true} [:maybe [:sequential ::transform.source-table]]]]]])

(mr/def ::transform
  [:map {:closed true}
   [:id {:optional true} [:maybe :string]]
   [:name {:optional true} [:maybe :string]]
   [:description {:optional true} [:maybe :string]]
   [:target {:optional true} [:maybe ::transform.target]]
   [:source {:optional true} [:maybe ::transform.source]]])

(mr/def ::state
  [:map {:closed true}
   [:queries {:optional true} [:map-of ::state-map-key ::query]]
   [:charts {:optional true} [:map-of ::state-map-key ::chart]]
   [:chart-configs {:optional true} [:map-of ::state-map-key ::chart-config]]
   [:todos {:optional true} [:sequential ::todo]]
   [:transforms {:optional true} [:map-of ::state-map-key ::transform]]
   [:link-registry {:optional true} [:map-of ::state-map-key :string]]
   ;; JSON has no sets, so a state read back out of metabot_message arrives as a vector here and
   ;; is validated before [[normalize-state]] gets a chance to turn it back into one
   [:client-ids {:optional true} [:or {:decode/normalize set}
                                  [:set ::state-map-key]
                                  [:sequential ::state-map-key]]]])

(defn normalize-state
  "Normalize dynamic state-map keys to strings according to [[::state]]."
  [state]
  (mc/decode ::state state (mtx/transformer {:name :normalize})))

;;; ------------------------------- Client message shape -------------------------------

(mr/def ::client-message-part
  "One part of a persisted message: its a text, tool call, or data blob."
  [:multi {:dispatch :type}
   ["text"
    [:map
     [:id      :string]
     [:role    [:enum "user" "agent"]]
     [:type    [:= "text"]]
     [:message :string]]]
   ["tool_call"
    [:map
     [:id       :string]
     [:role     [:= "agent"]]
     [:type     [:= "tool_call"]]
     [:name     :string]
     [:args     [:maybe :string]]
     [:status   [:enum "started" "ended"]]
     ;; both can be absent if a call is unresolved  and
     ;; conversation is loaded while agent loop is still running
     [:result   {:optional true} [:maybe :string]]
     [:is_error {:optional true} :boolean]]]
   ["data_part"
    [:map
     [:id   :string]
     [:role [:= "agent"]]
     [:type [:= "data_part"]]
     [:part [:map
             [:type :string]
             [:data :any]]]]]])

(mr/def ::client-message-status
  "Where a message's turn got to."
  [:multi {:dispatch :type}
   ["done" [:map [:type [:= "done"]]]]
   ["aborted" [:map [:type [:= "aborted"]]]]
   ["in_progress" [:map [:type [:= "in_progress"]]]]
   ["incomplete"
    [:map
     [:type         [:= "incomplete"]]
     ;; why the model stopped before finishing; the client turns it into its own copy
     [:finishReason [:enum "length" "content-filter" "tool-calls"]]
     ;; the turn stopped at `length` because the context window was full
     [:contextWindowFull {:optional true} :boolean]]]
   ["errored"
    [:map
     [:type  [:= "errored"]]
     ;; the decoded `error` column, or its raw text when it isn't JSON; a stored error-code is also its type
     [:error [:or
              :string
              [:map
               [:message {:optional true} [:maybe :string]]
               [:type    {:optional true} :string]
               [:data    {:optional true} :any]]]]]]])

(mr/def ::client-message
  "One persisted message as the client models it."
  [:map
   [:id            :string]
   [:externalId    {:optional true} :string]
   [:role          [:enum "user" "agent"]]
   [:parts         [:sequential ::client-message-part]]
   [:status        ::client-message-status]
   ;; how much of the window the conversation occupied once this message was
   ;; produced; absent on all user rows and legacy agent records
   [:contextTokens {:optional true} :int]
   ;; how long the server worked on the reply, in milliseconds; absent on user rows, on a reply
   ;; that has not ended, on the copied replies of a fork, and on replies older than `finished_at`
   [:elapsedMs     {:optional true} :int]])

(def ^:private ai-usage-log-properties
  "The schema of each property of an AiUsageLog."
  {:created_at            ms/TemporalInstant
   :source                [:or :keyword :string]
   :model                 [:or :keyword :string]
   :provider              :string
   :model_name            :string
   :prompt_tokens         :int
   :completion_tokens     :int
   :total_tokens          :int
   :user_id               ::lib.schema.id/user
   :tenant_id             ms/PositiveInt
   :conversation_id       :string
   :profile_id            :string
   :request_id            :string
   :ai_proxied            :boolean
   :cache_creation_tokens :int
   :cache_read_tokens     :int
   :id                    ms/PositiveInt})

(mr/def ::ai-usage-log
  "A AiUsageLog as selected from the app DB: every column of `:ai_usage_log`."
  (mu/map-of
   ai-usage-log-properties
   {:required [:id]
    :optional [:created_at :source :model :provider :model_name :prompt_tokens :completion_tokens :total_tokens
               :user_id :tenant_id :conversation_id :profile_id :request_id :ai_proxied :cache_creation_tokens
               :cache_read_tokens]}))

(mr/def ::ai-usage-log.update
  "What an update (or insert) of a AiUsageLog accepts: every column of `:ai_usage_log` except `id`, all optional."
  (mu/map-of
   ai-usage-log-properties
   {:optional [:created_at :source :model :provider :model_name :prompt_tokens :completion_tokens :total_tokens
               :user_id :tenant_id :conversation_id :profile_id :request_id :ai_proxied :cache_creation_tokens
               :cache_read_tokens]}))

(mr/def ::ai-usage-log.create
  "What recording an AiUsageLog takes: the source, model and token counts of one LLM call, and who it was made for."
  (mu/map-of
   ai-usage-log-properties
   {:optional [:source :model :provider :model_name :prompt_tokens :completion_tokens :total_tokens :user_id
               :tenant_id :conversation_id :profile_id :request_id :ai_proxied :cache_creation_tokens
               :cache_read_tokens]}))

(mr/def ::metabot
  "A Metabot as selected from the app DB: every column of `:metabot`."
  ::metabot.update)

(def ^:private metabot-properties
  "The schema of each property of a Metabot, with the keys that hydration and serialization add."
  {:id                   ms/PositiveInt
   :name                 :string
   :description          :string
   :entity_id            ms/NanoIdString
   :created_at           ms/TemporalInstant
   :updated_at           ms/TemporalInstant
   :use_verified_content [:boolean {:default false}]
   :collection_id        ::lib.schema.id/collection
   :serdes/meta          ::models.schema/external-meta
   :prompts              [:sequential {:default []} [:ref ::external-metabot-prompt]]})

(mr/def ::metabot.update
  "What an update of a Metabot takes: its `:id` and the columns to change, each optional."
  (mu/map-of
   metabot-properties
   {:required [:id]
    :optional [:name :description :entity_id :created_at :updated_at :use_verified_content :collection_id]}))

(mr/def ::metabot.create
  "What creating a Metabot takes: its name, and optionally its description, entity id, Collection and whether it uses
  only verified content."
  (mu/map-of
   metabot-properties
   {:required [:name]
    :optional [:description :entity_id :use_verified_content :collection_id]}))

(def ^:private metabot-conversation-properties
  "The schema of each property of a MetabotConversation."
  {:created_at                  ms/TemporalInstant
   :user_id                     ::lib.schema.id/user
   :title                       :string
   :ip_address                  :string
   :slack_team_id               :string
   :slack_channel_id            :string
   :slack_thread_ts             :string
   :embedding_hostname          :string
   :embedding_path              :string
   :user_agent                  :string
   :sanitized_user_agent        :string
   :forked_from_conversation_id :string
   :id                          :string})

(mr/def ::metabot-conversation
  "A MetabotConversation as selected from the app DB: every column of `:metabot_conversation`."
  (mu/map-of
   metabot-conversation-properties
   {:required [:id]
    :optional [:created_at :user_id :title :ip_address :slack_team_id :slack_channel_id :slack_thread_ts
               :embedding_hostname :embedding_path :user_agent :sanitized_user_agent :forked_from_conversation_id]}))

(mr/def ::metabot-conversation.update
  "What an update (or insert) of a MetabotConversation accepts: every column of `:metabot_conversation` except `id`, all optional."
  (mu/map-of
   metabot-conversation-properties
   {:optional [:created_at :user_id :title :ip_address :slack_team_id :slack_channel_id :slack_thread_ts
               :embedding_hostname :embedding_path :user_agent :sanitized_user_agent :forked_from_conversation_id]}))

(mr/def ::metabot-conversation.create
  "What creating a MetabotConversation takes: its client-generated id, its user, and the conversation it was forked
  from."
  (mu/map-of
   metabot-conversation-properties
   {:required [:user_id :id]
    :optional [:forked_from_conversation_id]}))

(def ^:private metabot-feedback-properties
  "The schema of each property of a MetabotFeedback."
  {:message_id        ms/PositiveInt
   :positive          :boolean
   :issue_type        [:or :keyword :string]
   :freeform_feedback :string
   :created_at        ms/TemporalInstant
   :updated_at        ms/TemporalInstant
   :user_id           ::lib.schema.id/user
   :id                ms/PositiveInt})

(mr/def ::metabot-feedback
  "A MetabotFeedback as selected from the app DB: every column of `:metabot_feedback`."
  (mu/map-of
   metabot-feedback-properties
   {:required [:id]
    :optional [:message_id :positive :issue_type :freeform_feedback :created_at :updated_at :user_id]}))

(mr/def ::metabot-feedback.update
  "What an update (or insert) of a MetabotFeedback accepts: every column of `:metabot_feedback` except `id`, all optional."
  (mu/map-of
   metabot-feedback-properties
   {:optional [:message_id :positive :issue_type :freeform_feedback :created_at :updated_at :user_id]}))

(mr/def ::metabot-message.data-part
  "One entry of the `:data` column of a MetabotMessage, decoded."
  ::schema.v2/ui-message-part)

(mr/def ::metabot-message.usage
  "The `:usage` column of a MetabotMessage, decoded."
  (ms/string-keyed-map [:map {:closed true}
                        [:prompt :int]
                        [:completion :int]]))

(defn normalize-usage
  "Normalize the model keys of a MetabotMessage `:usage` value to strings according to [[::metabot-message.usage]]."
  [usage]
  (mc/decode ::metabot-message.usage usage (mtx/transformer {:name :normalize})))

(mr/def ::metabot-message.state
  "The `:state` column of a MetabotMessage, decoded."
  ::state)

(def ^:private metabot-message-properties
  "The schema of each property of a MetabotMessage."
  {:id                       ms/PositiveInt
   :created_at               ms/TemporalInstant
   :profile_id               :string
   :role                     [:or :keyword :string]
   :data                     [:sequential ::metabot-message.data-part]
   :usage                    ::metabot-message.usage
   :total_tokens             :int
   :conversation_id          :string
   :slack_msg_id             :string
   :channel_id               :string
   :deleted_at               ms/TemporalInstant
   :deleted_by_user_id       ::lib.schema.id/user
   :user_id                  ::lib.schema.id/user
   :ai_proxied               :boolean
   :external_id              :string
   :finished                 :boolean
   :error                    :string
   :data_version             :int
   :state                    ::metabot-message.state
   :forked_from_message_id   ms/PositiveInt
   :context_tokens           :int
   :finish_reason            :string
   :context_window_full      :boolean
   :finished_at              ms/TemporalInstant
   :prompt_template          :string
   :prompt_template_hash     :string
   :custom_instructions_hash :string
   :tools_hash               :string
   :system_prompt_hash       :string})

(mr/def ::metabot-message
  "A MetabotMessage as selected from the app DB: every column of `:metabot_message`."
  (mu/map-of
   metabot-message-properties
   {:required [:id]
    :optional [:created_at :profile_id :role :data :usage :total_tokens :conversation_id :slack_msg_id :channel_id
               :deleted_at :deleted_by_user_id :user_id :ai_proxied :external_id :finished :error :data_version
               :state :forked_from_message_id :context_tokens :finish_reason :context_window_full :finished_at
               :prompt_template :prompt_template_hash :custom_instructions_hash :tools_hash :system_prompt_hash]}))

(mr/def ::metabot-message.update
  "What an update of a MetabotMessage takes: its `:id` and the columns to set."
  ::metabot-message)

(mr/def ::metabot-message.soft-delete-conditions
  "Which MetabotMessages a soft delete matches: at least one of an id or ids, a channel, a Slack message and a role."
  [:and
   [:map {:closed true}
    [:id           {:optional true} [:maybe [:or ms/PositiveInt [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]]
    [:channel_id   {:optional true} [:maybe :string]]
    [:slack_msg_id {:optional true} [:maybe :string]]
    [:role         {:optional true} [:maybe [:or :keyword :string]]]]
   [:fn {:error/message "must have at least one condition"} seq]])

(mr/def ::metabot-message.create
  "What creating a MetabotMessage takes: its conversation and role, and any of its other columns but its timestamps
  and deletion."
  (mu/map-of
   metabot-message-properties
   {:required [:role :conversation_id]
    :optional [:profile_id :data :usage :total_tokens :slack_msg_id :channel_id :user_id :ai_proxied :external_id
               :finished :error :data_version :state :forked_from_message_id :context_tokens :finish_reason
               :context_window_full :prompt_template :prompt_template_hash :custom_instructions_hash :tools_hash
               :system_prompt_hash]}))

(mr/def ::metabot-prompt-snapshot.kind
  "What a MetabotPromptSnapshot holds: the system prompt of a turn, the admin's custom instructions, or the tool
  declarations."
  [:enum "system_prompt" "custom_instructions" "tools"])

(def ^:private metabot-prompt-snapshot-properties
  "The schema of each property of a MetabotPromptSnapshot."
  {:kind              ::metabot-prompt-snapshot.kind
   :hash              [:re #"^[0-9a-f]{64}$"]
   :content           :string
   :encrypted_content :string
   :created_at        ms/TemporalInstant
   :id                ms/PositiveInt})

(mr/def ::metabot-prompt-snapshot.create
  "What storing a MetabotPromptSnapshot takes. `:hash` is the SHA-256 of the row's plain text. The text is in
  `:encrypted_content` for the custom instructions, and in `:content` for the other kinds."
  (mu/map-of
   metabot-prompt-snapshot-properties
   {:required [:kind :hash :created_at]
    :optional [:content :encrypted_content]}))

(mr/def ::metabot-prompt-snapshot
  "A MetabotPromptSnapshot as selected from the app DB: every column of `:metabot_prompt_snapshot`."
  (mu/map-of
   metabot-prompt-snapshot-properties
   {:required [:kind :hash :created_at :id]
    :optional [:content :encrypted_content]}))

(mr/def ::metabot-prompt
  "A MetabotPrompt as selected from the app DB: every column of `:metabot_prompt`."
  ::metabot-prompt.update)

(def ^:private metabot-prompt-properties
  "The schema of each property of a MetabotPrompt, with the keys that hydration and serialization add."
  {:id          ms/PositiveInt
   :model       ::lib.schema.common/keyword
   :card_id     ::lib.schema.id/card
   :entity_id   ms/NanoIdString
   :prompt      :string
   :created_at  ms/TemporalInstant
   :updated_at  ms/TemporalInstant
   :metabot_id  ms/PositiveInt
   :serdes/meta ::models.schema/external-meta})

(mr/def ::metabot-prompt.update
  "What an update of a MetabotPrompt takes: its `:id` and the columns to set, each optional.
  The write function sets `:model` and ignores one given here."
  (mu/map-of
   metabot-prompt-properties
   {:required         [:id]
    :optional         [:model :entity_id :prompt :created_at :updated_at :metabot_id]
    :optional-not-nil [:card_id]}))

(mr/def ::metabot-prompt.create
  "What creating a MetabotPrompt takes: its Metabot, its Card and its text, and for an import its entity id and model. Its
  model follows the type of its Card."
  (mu/map-of
   metabot-prompt-properties
   {:required [:card_id :prompt :metabot_id]
    :optional [:model :entity_id]}))

(def ^:private metabot-source-feedback-properties
  "The schema of each property of a MetabotSourceFeedback."
  {:message_id  ms/PositiveInt
   :user_id     ::lib.schema.id/user
   :source_id   ms/PositiveInt
   :source_type [:or :keyword :string]
   :positive    :boolean
   :created_at  ms/TemporalInstant
   :updated_at  ms/TemporalInstant
   :id          ms/PositiveInt})

(mr/def ::metabot-source-feedback
  "A MetabotSourceFeedback as selected from the app DB: every column of `:metabot_source_feedback`."
  (mu/map-of
   metabot-source-feedback-properties
   {:required [:id]
    :optional [:message_id :user_id :source_id :source_type :positive :created_at :updated_at]}))

(mr/def ::metabot-source-feedback.update
  "What an update (or insert) of a MetabotSourceFeedback accepts: every column of `:metabot_source_feedback` except `id`, all optional."
  (mu/map-of
   metabot-source-feedback-properties
   {:optional [:message_id :user_id :source_id :source_type :positive :created_at :updated_at]}))

(def ^:private metabot-used-table-properties
  "The schema of each property of a MetabotUsedTable."
  {:message_id ms/PositiveInt
   :table_id   ::lib.schema.id/table
   :created_at ms/TemporalInstant
   :id         ms/PositiveInt})

(mr/def ::metabot-used-table
  "A MetabotUsedTable as selected from the app DB: every column of `:metabot_used_table`."
  (mu/map-of
   metabot-used-table-properties
   {:required [:id]
    :optional [:message_id :table_id :created_at]}))

(mr/def ::metabot-used-table.update
  "What an update (or insert) of a MetabotUsedTable accepts: every column of `:metabot_used_table` except `id`, all optional."
  (mu/map-of
   metabot-used-table-properties
   {:optional [:message_id :table_id :created_at]}))

(mr/def ::metabot-used-table.create
  "What recording a MetabotUsedTable takes: the message that used the table, and the table."
  (mu/map-of
   metabot-used-table-properties
   {:required [:message_id :table_id]}))

(mr/def ::metabot-llm-call.status
  "The state of an LLM call attempt. `running` until it ends; `aborted` when its turn ended first, or its consumer
  stopped reading it."
  [:enum "running" "ok" "error" "aborted"])

(def ^:private metabot-llm-call-properties
  "The schema of each property of a MetabotLlmCall."
  {:id              ms/PositiveInt
   :finished_at     ms/TemporalInstant
   :status          ::metabot-llm-call.status
   :error_class     :string
   :error_status    :int
   :retry_delay_ms  :int
   :finish_reason   :string
   :usage_log_id    ms/PositiveInt
   :message_id      ms/PositiveInt
   :conversation_id :string
   :user_id         ::lib.schema.id/user
   :request_id      :string
   :source          :string
   :profile_id      :string
   :provider        :string
   :model           :string
   :iteration       :int
   :attempt         ms/PositiveInt
   :started_at      ms/TemporalInstant
   :trace_id        :string})

(mr/def ::metabot-llm-call
  "A MetabotLlmCall as selected from the app DB: every column of `:metabot_llm_call`."
  (mu/map-of
   metabot-llm-call-properties
   {:required [:id :status :attempt :started_at]
    :optional [:finished_at :error_class :error_status :retry_delay_ms :finish_reason :usage_log_id :message_id
               :conversation_id :user_id :request_id :source :profile_id :provider :model :iteration :trace_id]}))

(mr/def ::metabot-llm-call.create
  "What recording a MetabotLlmCall takes: its attempt number, start time and status, and any of its other columns."
  (mu/map-of
   metabot-llm-call-properties
   {:required [:status :attempt :started_at]
    :optional [:finished_at :error_class :error_status :retry_delay_ms :finish_reason :usage_log_id :message_id
               :conversation_id :user_id :request_id :source :profile_id :provider :model :iteration :trace_id]}))

(mr/def ::metabot-llm-call.update
  "What an update of a MetabotLlmCall takes: its `:id` and the columns that the end of the attempt sets."
  (mu/map-of
   metabot-llm-call-properties
   {:required         [:id]
    :optional         [:finished_at :error_class :error_status :retry_delay_ms :finish_reason :usage_log_id]
    :optional-not-nil [:status]}))

(mr/def ::metabot-tool-call.status
  "The state of a tool call. `running` from its submit until it ends; `skipped` when a stream error came before it
  started; `aborted` when its turn ended first."
  [:enum "running" "ok" "error" "skipped" "aborted"])

(def ^:private metabot-tool-call-properties
  "The schema of each property of a MetabotToolCall."
  {:id           ms/PositiveInt
   :started_at   ms/TemporalInstant
   :finished_at  ms/TemporalInstant
   :status       ::metabot-tool-call.status
   :error_class  :string
   :output       ::schema.v2/tool-io
   :trace_id     :string
   :llm_call_id  ms/PositiveInt
   :message_id   ms/PositiveInt
   :tool_call_id :string
   :tool_name    :string
   :created_at   ms/TemporalInstant
   :input        ::schema.v2/tool-io})

(mr/def ::metabot-tool-call
  "A MetabotToolCall as selected from the app DB: every column of `:metabot_tool_call`."
  (mu/map-of
   metabot-tool-call-properties
   {:required [:id :status :tool_call_id :tool_name :created_at]
    :optional [:started_at :finished_at :error_class :output :trace_id :llm_call_id :message_id :input]}))

(mr/def ::metabot-tool-call.create
  "What recording a MetabotToolCall takes: the provider's id of the call, the tool, the submit time and the status,
  and any of its other columns."
  (mu/map-of
   metabot-tool-call-properties
   {:required [:status :tool_call_id :tool_name :created_at]
    :optional [:started_at :finished_at :error_class :output :trace_id :llm_call_id :message_id :input]}))

(mr/def ::metabot-tool-call.update
  "What an update of a MetabotToolCall takes: its `:id` and the columns that the end of the call sets."
  (mu/map-of
   metabot-tool-call-properties
   {:required         [:id]
    :optional         [:started_at :finished_at :error_class :output :trace_id]
    :optional-not-nil [:status]}))

(mr/def ::external-metabot
  "A Metabot as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    metabot-properties
    {:required [:name :entity_id :use_verified_content :prompts]
     :optional [:description :collection_id :serdes/meta]})])

(mr/def ::external-metabot-prompt
  "A MetabotPrompt as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc metabot-prompt-properties :entity_id ::models.schema/external-child-entity-id)
    {:required [:model :card_id :prompt :entity_id]
     :optional [:serdes/meta]})])
