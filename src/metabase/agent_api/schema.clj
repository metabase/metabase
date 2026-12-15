(ns metabase.agent-api.schema
  "Malli schemas for the agent-api module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private properties
  "The schema of each property of an AgentApiCallLog."
  {:created_at    ms/TemporalInstant
   :user_id       ::lib.schema.id/user
   :tenant_id     ms/PositiveInt
   :client_name   :string
   :operation     :string
   :status        [:or :keyword :string]
   :duration_ms   :int
   :ip_address    :string
   :error_message :string
   :id            ms/PositiveInt})

(mr/def ::agent-api-call-log
  "A AgentApiCallLog as selected from the app DB: every column of `:agent_api_call_log`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:created_at :user_id :tenant_id :client_name :operation :status :duration_ms :ip_address
               :error_message]}))

(mr/def ::agent-api-call-log.update
  "What an update (or insert) of a AgentApiCallLog accepts: every column of `:agent_api_call_log` except `id`, all optional."
  (models.schema/map-of
   properties
   {:optional [:created_at :user_id :tenant_id :client_name :operation :status :duration_ms :ip_address
               :error_message]}))

(mr/def ::agent-api-call-log.create
  "What recording an AgentApiCallLog takes: the call's user, tenant, client, operation, outcome and duration, and the
  optional IP address and error message."
  (models.schema/map-of
   properties
   {:required [:status]
    :optional [:user_id :tenant_id :client_name :operation :duration_ms :ip_address :error_message]}))

(mr/def ::query-object
  "A query a client sends as a JSON object, validated by the representations pipeline that reads it."
  [:map {:closed false, :description "a query as a JSON object"}])
