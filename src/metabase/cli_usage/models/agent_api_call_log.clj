(ns metabase.cli-usage.models.agent-api-call-log
  "The Metabase CLI call log. [[metabase.cli-usage.usage/wrap-record-cli-usage]] writes one row for every `/api/*`
  call whose User-Agent is the Metabase CLI, whatever the endpoint; the EE CLI analytics page reads the rows through
  the `v_agent_api_calls` view. The model, the table and the view keep the name of the Agent API, which recorded its
  calls here until 0.67 removed it."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.cli-usage.db :as cli-usage.db]
   [metabase.cli-usage.schema :as cli-usage.schema]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/AgentApiCallLog [_model] :agent_api_call_log)

(doto :model/AgentApiCallLog
  (derive :metabase/model))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn create-agent-api-call-logs! :- [:sequential :map]
  "Record the CLI calls `rows` in one transaction and return the new instances, in order."
  [rows :- [:sequential ::cli-usage.schema/agent-api-call-log.create]]
  (app-db/create-batched! :model/AgentApiCallLog rows {}))

(def call-log-ids-created-before
  "The ids of the AgentApiCallLogs created before a cutoff, see [[cli-usage.db/call-log-ids-created-before]]."
  cli-usage.db/call-log-ids-created-before)

(mu/defn delete-agent-api-call-logs! :- :nil
  "Delete the AgentApiCallLogs with `ids` in one transaction."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/AgentApiCallLog ids {}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/AgentApiCallLog [_model]
  {:skip? true})

(defmethod serialization.spec/spec :model/AgentApiCallLog [_model]
  nil)
