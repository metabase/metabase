(ns metabase.remote-sync.table-remapping
  "The replacement tables that a remote sync worktree has in place of warehouse tables. The enterprise remote sync
  module keeps them."
  (:require
   [metabase.premium-features.defenterprise :refer [defenterprise]]))

(defenterprise ensure-replacement!
  "The schema and name, as `{:schema :name}`, of the table that runs in the current worktree write to in place of the
  table `target`, a map with `:schema` and `:name`, of the Database with `database-id`. The first call records the
  replacement. Throws a 400 when the Database has table remapping off, or when the schema of `target` starts with
  `mb__isolation`, as the schema of a replacement does. Returns nil in the default worktree, in the scope of every
  worktree, in OSS, and without the remote sync feature."
  metabase-enterprise.remote-sync.table-remapping
  [_database-id _target]
  nil)
