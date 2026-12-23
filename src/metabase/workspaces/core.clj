(ns metabase.workspaces.core
  "OSS-side public API for workspaces."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise workspace-database-exists?
  "True if any workspace has a database row for the Database with `database-id`. The OSS
   fallback returns false, since OSS has no workspaces."
  metabase-enterprise.workspaces.core
  [_database-id]
  false)
