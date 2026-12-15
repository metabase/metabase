(ns metabase.mcp.schema
  "Malli schemas for the mcp module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private mcp-feedback-properties
  "The schema of each property of a McpFeedback."
  {:user_id           ::lib.schema.id/user
   :positive          :boolean
   :issue_type        [:or :keyword :string]
   :freeform_feedback :string
   :prompt            :string
   :query             :string
   :created_at        ms/TemporalInstant
   :id                ms/PositiveInt})

(mr/def ::mcp-feedback
  "A McpFeedback as selected from the app DB: every column of `:mcp_feedback`."
  (models.schema/map-of
   mcp-feedback-properties
   {:required [:id]
    :optional [:user_id :positive :issue_type :freeform_feedback :prompt :query :created_at]}))

(mr/def ::mcp-feedback.update
  "What an update (or insert) of a McpFeedback accepts: every column of `:mcp_feedback` except `id`, all optional."
  (models.schema/map-of
   mcp-feedback-properties
   {:optional [:user_id :positive :issue_type :freeform_feedback :prompt :query :created_at]}))

(def ^:private mcp-query-handle-properties
  "The schema of each property of a McpQueryHandle."
  {:mcp_session_id  :string
   :core_session_id :string
   :encoded_query   :string
   :created_at      ms/TemporalInstant
   :prompt          :string
   :id              :string})

(mr/def ::mcp-query-handle
  "A McpQueryHandle as selected from the app DB: every column of `:mcp_query_handle`."
  (models.schema/map-of
   mcp-query-handle-properties
   {:required [:id]
    :optional [:mcp_session_id :core_session_id :encoded_query :created_at :prompt]}))

(mr/def ::mcp-query-handle.update
  "What an update (or insert) of a McpQueryHandle accepts: every column of `:mcp_query_handle` except `id`, all optional."
  (models.schema/map-of
   mcp-query-handle-properties
   {:optional [:mcp_session_id :core_session_id :encoded_query :created_at :prompt]}))

(def ^:private mcp-session-log-properties
  "The schema of each property of a McpSessionLog."
  {:created_at     ms/TemporalInstant
   :ended_at       ms/TemporalInstant
   :user_id        ::lib.schema.id/user
   :tenant_id      ms/PositiveInt
   :client_name    :string
   :client_version :string
   :ip_address     :string
   :user_agent     :string
   :id             :string})

(mr/def ::mcp-session-log
  "A McpSessionLog as selected from the app DB: every column of `:mcp_session_log`."
  (models.schema/map-of
   mcp-session-log-properties
   {:required [:id]
    :optional [:created_at :ended_at :user_id :tenant_id :client_name :client_version :ip_address :user_agent]}))

(mr/def ::mcp-session-log.update
  "What an update (or insert) of a McpSessionLog accepts: every column of `:mcp_session_log` except `id`, all optional."
  (models.schema/map-of
   mcp-session-log-properties
   {:optional [:created_at :ended_at :user_id :tenant_id :client_name :client_version :ip_address :user_agent]}))

(def ^:private mcp-tool-call-log-properties
  "The schema of each property of a McpToolCallLog."
  {:created_at           ms/TemporalInstant
   :user_id              ::lib.schema.id/user
   :tool_name            :string
   :status               [:or :keyword :string]
   :duration_ms          :int
   :error_code           :int
   :error_message        :string
   :client_name          :string
   :client_version       :string
   :tenant_id            ms/PositiveInt
   :ip_address           :string
   :user_agent           :string
   :sanitized_user_agent :string
   :id                   ms/PositiveInt})

(mr/def ::mcp-tool-call-log
  "A McpToolCallLog as selected from the app DB: every column of `:mcp_tool_call_log`."
  (models.schema/map-of
   mcp-tool-call-log-properties
   {:required [:id]
    :optional [:created_at :user_id :tool_name :status :duration_ms :error_code :error_message :client_name
               :client_version :tenant_id :ip_address :user_agent :sanitized_user_agent]}))

(mr/def ::mcp-tool-call-log.update
  "What an update (or insert) of a McpToolCallLog accepts: every column of `:mcp_tool_call_log` except `id`, all optional."
  (models.schema/map-of
   mcp-tool-call-log-properties
   {:optional [:created_at :user_id :tool_name :status :duration_ms :error_code :error_message :client_name
               :client_version :tenant_id :ip_address :user_agent :sanitized_user_agent]}))

(mr/def ::mcp-feedback.create
  "What recording MCP Apps visualization feedback takes: its author, rating and text, and the prompt and query it is
  about."
  (models.schema/map-of
   mcp-feedback-properties
   {:optional [:user_id :positive :issue_type :freeform_feedback :prompt :query]}))

(mr/def ::mcp-query-handle.create
  "What storing an McpQueryHandle takes besides its id: the MCP and core sessions it belongs to, the encoded query,
  and optionally the prompt that produced it."
  (models.schema/map-of
   mcp-query-handle-properties
   {:required [:mcp_session_id :encoded_query]
    :optional [:core_session_id :prompt]}))

(mr/def ::mcp-session-log.create
  "What recording an McpSessionLog takes: the session id, its user, tenant and client, and the optional user agent and
  IP address."
  (models.schema/map-of
   mcp-session-log-properties
   {:required [:id]
    :optional [:user_id :tenant_id :client_name :client_version :ip_address :user_agent]}))

(mr/def ::mcp-tool-call-log.create
  "What recording an McpToolCallLog takes: the tool, its caller and client, the outcome and duration, and the optional
  user agent and IP address."
  (models.schema/map-of
   mcp-tool-call-log-properties
   {:required [:tool_name]
    :optional [:user_id :status :duration_ms :error_code :error_message :client_name :client_version :tenant_id
               :ip_address :user_agent :sanitized_user_agent]}))

(mr/def ::mcp-group-permission.create
  "What setting the MCP policy of a group takes: the group, whether its members may connect, and its tool access."
  [:map {:closed true}
   [:group_id    ms/PositiveInt]
   [:mcp_enabled :boolean]
   [:tool_access :metabase.mcp.permissions/tool-access]])
