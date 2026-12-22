(ns metabase.transforms-base.workspace-hooks
  "Workspace-isolation hooks for transform execution paths that bypass the QP middleware
   pipeline. EE implementations live in `metabase-enterprise.workspaces.transform-hooks`."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.premium-features.core :refer [defenterprise]]))

(set! *warn-on-reflection* true)

(defenterprise rewrite-native-sql-for-workspace
  "Rewrite canonical table references in `sql` to their workspace-isolation counterparts.

   Hook for native-transform exec paths that hand compiled SQL directly to
   `driver/run-transform!` and bypass the QP's Phase 2 SQL rewriter.

   OSS / no-workspace fallback: returns the SQL unchanged."
  metabase-enterprise.workspaces.transform-hooks
  [_driver _db-id sql]
  sql)

(defenterprise writable-database-ids
  "The ids of the only Databases that a transform run in the remote sync worktree of this thread can write to: those
  that the worktree has a workspace for. Nil when a run writes to any, outside a [[mdb/workspace-worktree?]].

  OSS / no-workspace fallback: none, or nil outside a [[mdb/workspace-worktree?]]."
  metabase-enterprise.workspaces.transform-hooks
  []
  (when (mdb/workspace-worktree?)
    #{}))

(defenterprise workspace-output
  "The `metabase.transforms-base.output/TransformOutput` of a transform with `target` on `db-id`, when the workspace of
  this thread's remote sync worktree has the Database: the worktree's own copy of the target. Nil otherwise. Writes
  nothing.

  OSS / no-workspace fallback: nil."
  metabase-enterprise.workspaces.transform-hooks
  [_db-id _target]
  nil)
