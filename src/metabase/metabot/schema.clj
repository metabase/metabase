(ns metabase.metabot.schema
  (:require
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.util :as lib.util]
   [metabase.metabot.query-repair :as query-repair]
   [metabase.metabot.schema.v2 :as schema.v2]
   [metabase.models.schema :as models.schema]
   [metabase.util :as u]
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
   [:visualization_settings {:optional true}
    [:maybe [:map {:closed true}
             [:chart_type {:optional true} [:maybe [:or :string :keyword]]]]]]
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

(mr/def ::ai-usage-log
  "A AiUsageLog as selected from the app DB: every column of `:ai_usage_log`."
  [:merge
   ::ai-usage-log.update
   [:map {:closed true}
    [:id                    ms/PositiveInt]]])

(mr/def ::ai-usage-log.update
  "What an update (or insert) of a AiUsageLog accepts: every column of `:ai_usage_log` except `id`, all optional."
  [:map {:closed true}
   [:created_at            {:optional true} [:maybe ms/TemporalInstant]]
   [:source                {:optional true} [:maybe [:or :keyword :string]]]
   [:model                 {:optional true} [:maybe [:or :keyword :string]]]
   [:provider              {:optional true} [:maybe :string]]
   [:model_name            {:optional true} [:maybe :string]]
   [:prompt_tokens         {:optional true} [:maybe :int]]
   [:completion_tokens     {:optional true} [:maybe :int]]
   [:total_tokens          {:optional true} [:maybe :int]]
   [:user_id               {:optional true} [:maybe ::lib.schema.id/user]]
   [:tenant_id             {:optional true} [:maybe ms/PositiveInt]]
   [:conversation_id       {:optional true} [:maybe :string]]
   [:profile_id            {:optional true} [:maybe :string]]
   [:request_id            {:optional true} [:maybe :string]]
   [:ai_proxied            {:optional true} [:maybe :boolean]]
   [:cache_creation_tokens {:optional true} [:maybe :int]]
   [:cache_read_tokens     {:optional true} [:maybe :int]]])

(mr/def ::ai-usage-log.create
  "What recording an AiUsageLog takes: the source, model and token counts of one LLM call, and who it was made for."
  [:map {:closed true}
   [:source                [:maybe [:or :keyword :string]]]
   [:model                 [:maybe [:or :keyword :string]]]
   [:provider              [:maybe :string]]
   [:model_name            [:maybe :string]]
   [:prompt_tokens         [:maybe :int]]
   [:completion_tokens     [:maybe :int]]
   [:total_tokens          [:maybe :int]]
   [:user_id               [:maybe ::lib.schema.id/user]]
   [:tenant_id             [:maybe ms/PositiveInt]]
   [:conversation_id       [:maybe :string]]
   [:profile_id            [:maybe :string]]
   [:request_id            [:maybe :string]]
   [:ai_proxied            [:maybe :boolean]]
   [:cache_creation_tokens [:maybe :int]]
   [:cache_read_tokens     [:maybe :int]]])

(mr/def ::metabot.row
  "Every column of a Metabot, with its default if it has one. The schemas of a Metabot select theirs from it and say
  which they require."
  [:map {:closed true}
   [:id                   ms/PositiveInt]
   [:name                 :string]
   [:description          [:maybe :string]]
   [:entity_id            ms/NanoIdString]
   [:created_at           [:maybe ms/TemporalInstant]]
   [:updated_at           [:maybe ms/TemporalInstant]]
   [:use_verified_content [:maybe {:default false} :boolean]]
   [:collection_id        [:maybe ::lib.schema.id/collection]]])

(mr/def ::metabot
  "A Metabot as selected from the app DB: every column of `:metabot`."
  [:require-only ::metabot.row [:id]])

(mr/def ::metabot.update
  "What an update of a Metabot takes: its `:id` and the columns to change, each optional."
  [:partial
   [:select-keys ::metabot.row
    [:id :name :description :entity_id :created_at :updated_at :use_verified_content :collection_id]]
   [:id]])

(mr/def ::metabot.create
  "What creating a Metabot takes: its name, and optionally its description, entity id, Collection and whether it uses
  only verified content."
  [:partial
   [:select-keys ::metabot.row
    [:name :description :entity_id :use_verified_content :collection_id]]
   [:name]])

(mr/def ::metabot-conversation
  "A MetabotConversation as selected from the app DB: every column of `:metabot_conversation`."
  [:merge
   ::metabot-conversation.update
   [:map {:closed true}
    [:id                          :string]]])

(mr/def ::metabot-conversation.update
  "What an update (or insert) of a MetabotConversation accepts: every column of `:metabot_conversation` except `id`, all optional."
  [:map {:closed true}
   [:created_at                  {:optional true} [:maybe ms/TemporalInstant]]
   [:user_id                     {:optional true} [:maybe ::lib.schema.id/user]]
   [:title                       {:optional true} [:maybe :string]]
   [:ip_address                  {:optional true} [:maybe :string]]
   [:slack_team_id               {:optional true} [:maybe :string]]
   [:slack_channel_id            {:optional true} [:maybe :string]]
   [:slack_thread_ts             {:optional true} [:maybe :string]]
   [:embedding_hostname          {:optional true} [:maybe :string]]
   [:embedding_path              {:optional true} [:maybe :string]]
   [:user_agent                  {:optional true} [:maybe :string]]
   [:sanitized_user_agent        {:optional true} [:maybe :string]]
   [:forked_from_conversation_id {:optional true} [:maybe :string]]])

(mr/def ::metabot-conversation.create
  "What creating a MetabotConversation takes: its client-generated id, its user, and the conversation it was forked
  from."
  [:map {:closed true}
   [:id                                           :string]
   [:user_id                                      ::lib.schema.id/user]
   [:forked_from_conversation_id {:optional true} [:maybe :string]]])

(mr/def ::metabot-feedback
  "A MetabotFeedback as selected from the app DB: every column of `:metabot_feedback`."
  [:merge
   ::metabot-feedback.update
   [:map {:closed true}
    [:id                ms/PositiveInt]]])

(mr/def ::metabot-feedback.update
  "What an update (or insert) of a MetabotFeedback accepts: every column of `:metabot_feedback` except `id`, all optional."
  [:map {:closed true}
   [:message_id        {:optional true} [:maybe ms/PositiveInt]]
   [:positive          {:optional true} [:maybe :boolean]]
   [:issue_type        {:optional true} [:maybe [:or :keyword :string]]]
   [:freeform_feedback {:optional true} [:maybe :string]]
   [:created_at        {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at        {:optional true} [:maybe ms/TemporalInstant]]
   [:user_id           {:optional true} [:maybe ::lib.schema.id/user]]])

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

(mr/def ::metabot-message
  "A MetabotMessage as selected from the app DB: every column of `:metabot_message`."
  [:map {:closed true}
   [:id                     ms/PositiveInt]
   [:created_at             {:optional true} [:maybe ms/TemporalInstant]]
   [:profile_id             {:optional true} [:maybe :string]]
   [:role                   {:optional true} [:maybe [:or :keyword :string]]]
   [:data                   {:optional true} [:maybe [:sequential ::metabot-message.data-part]]]
   [:usage                  {:optional true} [:maybe ::metabot-message.usage]]
   [:total_tokens           {:optional true} [:maybe :int]]
   [:conversation_id        {:optional true} [:maybe :string]]
   [:slack_msg_id           {:optional true} [:maybe :string]]
   [:channel_id             {:optional true} [:maybe :string]]
   [:deleted_at             {:optional true} [:maybe ms/TemporalInstant]]
   [:deleted_by_user_id     {:optional true} [:maybe ::lib.schema.id/user]]
   [:user_id                {:optional true} [:maybe ::lib.schema.id/user]]
   [:ai_proxied             {:optional true} [:maybe :boolean]]
   [:external_id            {:optional true} [:maybe :string]]
   [:finished               {:optional true} [:maybe :boolean]]
   [:error                  {:optional true} [:maybe :string]]
   [:data_version           {:optional true} [:maybe :int]]
   [:state                  {:optional true} [:maybe ::metabot-message.state]]
   [:forked_from_message_id {:optional true} [:maybe ms/PositiveInt]]
   [:context_tokens         {:optional true} [:maybe :int]]
   [:finish_reason          {:optional true} [:maybe :string]]
   [:context_window_full    {:optional true} [:maybe :boolean]]
   [:finished_at            {:optional true} [:maybe ms/TemporalInstant]]
   [:prompt_template          {:optional true} [:maybe :string]]
   [:prompt_template_hash     {:optional true} [:maybe :string]]
   [:custom_instructions_hash {:optional true} [:maybe :string]]
   [:tools_hash               {:optional true} [:maybe :string]]
   [:system_prompt_hash       {:optional true} [:maybe :string]]])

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
  [:map {:closed true}
   [:profile_id             {:optional true} [:maybe :string]]
   [:role                                    [:or :keyword :string]]
   [:data                   {:optional true} [:maybe [:sequential ::metabot-message.data-part]]]
   [:usage                  {:optional true} [:maybe ::metabot-message.usage]]
   [:total_tokens           {:optional true} [:maybe :int]]
   [:conversation_id                         :string]
   [:slack_msg_id           {:optional true} [:maybe :string]]
   [:channel_id             {:optional true} [:maybe :string]]
   [:user_id                {:optional true} [:maybe ::lib.schema.id/user]]
   [:ai_proxied             {:optional true} [:maybe :boolean]]
   [:external_id            {:optional true} [:maybe :string]]
   [:finished               {:optional true} [:maybe :boolean]]
   [:error                  {:optional true} [:maybe :string]]
   [:data_version           {:optional true} [:maybe :int]]
   [:state                  {:optional true} [:maybe ::metabot-message.state]]
   [:forked_from_message_id {:optional true} [:maybe ms/PositiveInt]]
   [:context_tokens         {:optional true} [:maybe :int]]
   [:finish_reason          {:optional true} [:maybe :string]]
   [:context_window_full    {:optional true} [:maybe :boolean]]
   [:prompt_template          {:optional true} [:maybe :string]]
   [:prompt_template_hash     {:optional true} [:maybe :string]]
   [:custom_instructions_hash {:optional true} [:maybe :string]]
   [:tools_hash               {:optional true} [:maybe :string]]
   [:system_prompt_hash       {:optional true} [:maybe :string]]])

(mr/def ::metabot-prompt-snapshot.kind
  "What a MetabotPromptSnapshot holds: the system prompt of a turn, the admin's custom instructions, or the tool
  declarations."
  [:enum "system_prompt" "custom_instructions" "tools"])

(mr/def ::metabot-prompt-snapshot.create
  "What storing a MetabotPromptSnapshot takes. `:hash` is the SHA-256 of the row's plain text. The text is in
  `:encrypted_content` for the custom instructions, and in `:content` for the other kinds."
  [:map {:closed true}
   [:kind                                ::metabot-prompt-snapshot.kind]
   [:hash                                [:re #"^[0-9a-f]{64}$"]]
   [:content           {:optional true} [:maybe :string]]
   [:encrypted_content {:optional true} [:maybe :string]]
   [:created_at                          ms/TemporalInstant]])

(mr/def ::metabot-prompt-snapshot
  "A MetabotPromptSnapshot as selected from the app DB: every column of `:metabot_prompt_snapshot`."
  [:merge
   ::metabot-prompt-snapshot.create
   [:map {:closed true}
    [:id ms/PositiveInt]]])

(mr/def ::metabot-prompt.row
  "Every column of a MetabotPrompt, with its default if it has one. The schemas of a MetabotPrompt select theirs
  from it and say which they require."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:model      ::lib.schema.common/keyword]
   [:card_id    ::lib.schema.id/card]
   [:entity_id  [:maybe ms/NanoIdString]]
   [:prompt     :string]
   [:created_at [:maybe ms/TemporalInstant]]
   [:updated_at [:maybe ms/TemporalInstant]]
   [:metabot_id [:maybe ms/PositiveInt]]])

(mr/def ::metabot-prompt
  "A MetabotPrompt as selected from the app DB: every column of `:metabot_prompt`."
  [:require-only ::metabot-prompt.row [:id]])

(mr/def ::metabot-prompt.update
  "What an update of a MetabotPrompt takes: its `:id` and the columns to set, each optional.
  The write function sets `:model` and ignores one given here."
  [:partial
   [:select-keys ::metabot-prompt.row
    [:id :model :card_id :entity_id :prompt :created_at :updated_at :metabot_id]]
   [:id]
   [:card_id]])

(mr/def ::metabot-prompt.create
  "What creating a MetabotPrompt takes: its Metabot, its Card and its text, and for an import its entity id and model. Its
  model follows the type of its Card."
  [:partial
   [:select-keys ::metabot-prompt.row
    [:metabot_id :card_id :prompt :model :entity_id]]
   [:metabot_id :card_id :prompt]])

(mr/def ::metabot-source-feedback
  "A MetabotSourceFeedback as selected from the app DB: every column of `:metabot_source_feedback`."
  [:merge
   ::metabot-source-feedback.update
   [:map {:closed true}
    [:id          ms/PositiveInt]]])

(mr/def ::metabot-source-feedback.update
  "What an update (or insert) of a MetabotSourceFeedback accepts: every column of `:metabot_source_feedback` except `id`, all optional."
  [:map {:closed true}
   [:message_id  {:optional true} [:maybe ms/PositiveInt]]
   [:user_id     {:optional true} [:maybe ::lib.schema.id/user]]
   [:source_id   {:optional true} [:maybe ms/PositiveInt]]
   [:source_type {:optional true} [:maybe [:or :keyword :string]]]
   [:positive    {:optional true} [:maybe :boolean]]
   [:created_at  {:optional true} [:maybe ms/TemporalInstant]]
   [:updated_at  {:optional true} [:maybe ms/TemporalInstant]]])

(mr/def ::metabot-used-table
  "A MetabotUsedTable as selected from the app DB: every column of `:metabot_used_table`."
  [:merge
   ::metabot-used-table.update
   [:map {:closed true}
    [:id         ms/PositiveInt]]])

(mr/def ::metabot-used-table.update
  "What an update (or insert) of a MetabotUsedTable accepts: every column of `:metabot_used_table` except `id`, all optional."
  [:map {:closed true}
   [:message_id {:optional true} [:maybe ms/PositiveInt]]
   [:table_id   {:optional true} [:maybe ::lib.schema.id/table]]
   [:created_at {:optional true} [:maybe ms/TemporalInstant]]])

(mr/def ::metabot-used-table.create
  "What recording a MetabotUsedTable takes: the message that used the table, and the table."
  [:map {:closed true}
   [:message_id ms/PositiveInt]
   [:table_id   ::lib.schema.id/table]])

(mr/def ::metabot-llm-call.status
  "The state of an LLM call attempt. `running` until it ends; `aborted` when its turn ended first, or its consumer
  stopped reading it."
  [:enum "running" "ok" "error" "aborted"])

(mr/def ::metabot-llm-call
  "A MetabotLlmCall as selected from the app DB: every column of `:metabot_llm_call`."
  [:merge
   ::metabot-llm-call.create
   [:map {:closed true}
    [:id ms/PositiveInt]]])

(mr/def ::metabot-llm-call.create
  "What recording a MetabotLlmCall takes: its attempt number, start time and status, and any of its other columns."
  [:map {:closed true}
   [:message_id            {:optional true} [:maybe ms/PositiveInt]]
   [:conversation_id       {:optional true} [:maybe :string]]
   [:user_id               {:optional true} [:maybe ::lib.schema.id/user]]
   [:request_id            {:optional true} [:maybe :string]]
   [:source                {:optional true} [:maybe :string]]
   [:profile_id            {:optional true} [:maybe :string]]
   [:provider              {:optional true} [:maybe :string]]
   [:model                 {:optional true} [:maybe :string]]
   [:iteration             {:optional true} [:maybe :int]]
   [:attempt                                ms/PositiveInt]
   [:started_at                             ms/TemporalInstant]
   [:finished_at           {:optional true} [:maybe ms/TemporalInstant]]
   [:status                                 ::metabot-llm-call.status]
   [:error_class           {:optional true} [:maybe :string]]
   [:error_status          {:optional true} [:maybe :int]]
   [:retry_delay_ms        {:optional true} [:maybe :int]]
   [:finish_reason         {:optional true} [:maybe :string]]
   [:usage_log_id          {:optional true} [:maybe ms/PositiveInt]]
   [:trace_id              {:optional true} [:maybe :string]]])

(mr/def ::metabot-llm-call.update
  "What an update of a MetabotLlmCall takes: its `:id` and the columns that the end of the attempt sets."
  [:map {:closed true}
   [:id                                     ms/PositiveInt]
   [:finished_at           {:optional true} [:maybe ms/TemporalInstant]]
   [:status                {:optional true} ::metabot-llm-call.status]
   [:error_class           {:optional true} [:maybe :string]]
   [:error_status          {:optional true} [:maybe :int]]
   [:retry_delay_ms        {:optional true} [:maybe :int]]
   [:finish_reason         {:optional true} [:maybe :string]]
   [:usage_log_id          {:optional true} [:maybe ms/PositiveInt]]])

(mr/def ::metabot-tool-call.status
  "The state of a tool call. `running` from its submit until it ends; `skipped` when a stream error came before it
  started; `aborted` when its turn ended first."
  [:enum "running" "ok" "error" "skipped" "aborted"])

(mr/def ::metabot-tool-call
  "A MetabotToolCall as selected from the app DB: every column of `:metabot_tool_call`."
  [:merge
   ::metabot-tool-call.create
   [:map {:closed true}
    [:id ms/PositiveInt]]])

(mr/def ::metabot-tool-call.create
  "What recording a MetabotToolCall takes: the provider's id of the call, the tool, the submit time and the status,
  and any of its other columns."
  [:map {:closed true}
   [:llm_call_id  {:optional true} [:maybe ms/PositiveInt]]
   [:message_id   {:optional true} [:maybe ms/PositiveInt]]
   [:tool_call_id                  :string]
   [:tool_name                     :string]
   [:created_at                    ms/TemporalInstant]
   [:started_at   {:optional true} [:maybe ms/TemporalInstant]]
   [:finished_at  {:optional true} [:maybe ms/TemporalInstant]]
   [:status                        ::metabot-tool-call.status]
   [:error_class  {:optional true} [:maybe :string]]
   [:input        {:optional true} [:maybe ::schema.v2/tool-io]]
   [:output       {:optional true} [:maybe ::schema.v2/tool-io]]
   [:trace_id     {:optional true} [:maybe :string]]])

(mr/def ::metabot-tool-call.update
  "What an update of a MetabotToolCall takes: its `:id` and the columns that the end of the call sets."
  [:map {:closed true}
   [:id                           ms/PositiveInt]
   [:started_at  {:optional true} [:maybe ms/TemporalInstant]]
   [:finished_at {:optional true} [:maybe ms/TemporalInstant]]
   [:status      {:optional true} ::metabot-tool-call.status]
   [:error_class {:optional true} [:maybe :string]]
   [:output      {:optional true} [:maybe ::schema.v2/tool-io]]
   [:trace_id    {:optional true} [:maybe :string]]])

(mr/def ::external-metabot
  "A Metabot as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::metabot.row [:name :description :entity_id :use_verified_content :collection_id]]
     [:entity_id :name :use_verified_content]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]
     [:prompts {:optional true} [:maybe [:sequential [:ref ::external-metabot-prompt]]]]]]])

(mr/def ::external-metabot-prompt
  "A MetabotPrompt as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::metabot-prompt.row [:entity_id :prompt :model :card_id]]
     [:card_id :prompt :model]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])
