(ns metabase.workspaces.core
  "OSS-side public API for workspaces."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defn workspace-mode?
  "Whether this instance is a workspace as a whole, which no instance is."
  []
  false)

(defenterprise workspace-database-exists?
  "True if any workspace has a database row for the Database with `database-id`. The OSS
   fallback returns false, since OSS has no workspaces."
  metabase-enterprise.workspaces.core
  [_database-id]
  false)

(defn check-not-in-workspace-mode!
  "Throws an HTTP 400 `ex-info` if this instance is running in workspace mode.

   Use at API entry points and at write points for features that must be refused
   on a workspace child instance (DB routing, actions, editing table data, CSV
   upload, model persistence). The check is *instance-level*, not per-database
   — see namespace docstring for the rationale."
  [feature-name]
  (when (workspace-mode?)
    (throw (ex-info (str feature-name " is not supported on a workspace instance.")
                    {:status-code 400
                     :feature feature-name
                     :workspace-mode true}))))
