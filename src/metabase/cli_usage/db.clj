(ns ^{:instrument/args true} metabase.cli-usage.db
  "Application database queries for `agent_api_call_log`, the Metabase CLI call log (see
  [[metabase.cli-usage.models.agent-api-call-log]]). Every function here is a direct Toucan 2 call with no additional
  logic."
  (:require
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn call-log-ids-created-before :- [:sequential ms/PositiveInt]
  "The ids of the AgentApiCallLogs created before `cutoff`."
  [cutoff :- ms/TemporalInstant]
  (vec (t2/select-pks-vec :model/AgentApiCallLog {:where [:< :created_at cutoff]})))
