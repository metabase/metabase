(ns metabase.metabot.tools.shared.readable
  "Whether `run_query` would let the model read a query's results in this session. The tools that build a query ask
   it, so they do not depend on `run_query` itself, which uses their pipeline."
  (:require
   [metabase.api.common :as api]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.tools.shared :as shared]))

(set! *warn-on-reflection* true)

(defn results-readable?
  "Whether `run_query` would let the model read a notebook query's results in this session.
   That holds, the query's own checks aside, when the session offers the tool, query execution is allowed, and the
   conversation belongs to the current user alone."
  []
  (let [conversation-id (shared/current-conversation-id)]
    (boolean (and (shared/tool-offered? "run_query")
                  (metabot.settings/metabot-query-execution-enabled?)
                  (some? conversation-id)
                  (some? api/*current-user-id*)
                  (not (metabot.db/conversation-open-to-others? conversation-id api/*current-user-id*))))))

(defn sql-results-readable?
  "Whether `run_query` would let the model read a SQL query's results in this session.
   That holds when [[results-readable?]] does and SQL execution is allowed."
  []
  (and (scope/sql-execution-allowed?) (results-readable?)))
