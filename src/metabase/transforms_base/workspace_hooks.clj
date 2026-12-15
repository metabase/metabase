(ns metabase.transforms-base.workspace-hooks
  "Workspace-isolation hooks for transform execution paths that bypass the QP middleware
   pipeline. EE implementations live in `metabase-enterprise.workspaces.transform-hooks`."
  (:require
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

(defenterprise ensure-workspace!
  "Make sure, before a transform run on `db-id`, that the remote sync worktree of this thread has a workspace for it, so
   that the run writes to the workspace's output namespace. Does nothing in the default worktree. The EE impl makes the
   workspace at the first run of the worktree on the database, and throws when it can't.

   OSS / no-workspace fallback: does nothing; in a worktree other than the default one, the write connections of the
   run then need a workspace that the worktree already has for the database."
  metabase-enterprise.workspaces.transform-hooks
  [_db-id]
  nil)

(defenterprise worktree-runs-transforms?
  "Whether a transform can run in the remote sync worktree of this thread, other than the default one, which needs a
   workspace for that. A run on a database still throws when the worktree can't have a workspace for it.

   OSS / no-workspace fallback: false."
  metabase-enterprise.workspaces.transform-hooks
  []
  false)

(defenterprise workspace-transform-target
  "The target a transform targeting `target` on `db-id` would write to, without recording
   anything. On a workspaced database that is the workspace's remapped copy; checks such as
   \"does the target table already exist\" must ask about that table, not the canonical one.
   The EE impl throws a 400 on a workspace instance when the database has no workspace schema.

   OSS / no-workspace fallback: returns `target` unchanged."
  metabase-enterprise.workspaces.transform-hooks
  [_db-id target]
  target)

(defenterprise record-workspace-target-remapping!
  "Record the `TableRemapping` from the canonical `target` on `db-id` to the workspace copy
  [[workspace-transform-target]] resolves it to. Idempotent.

  OSS / no-workspace fallback: no-op."
  metabase-enterprise.workspaces.transform-hooks
  [_db-id _target]
  nil)

(defenterprise sync-workspace-copy!
  "Describe the copy that a run wrote for `target`, the canonical `:schema` and `:name` of a table of `database`, in
  the workspace of the worktree of this thread: sync the copy into rows of its own, and make readers that follow the
  workspace read it in the place of `target`. Changes no stored row that exists; inserts an inactive stored Table when
  the warehouse table of `target` has none, and an inactive stored Field for each column that only the copy has.
  Returns the Table row of `target`, or nil when no copy was described: the remapping of `target` is gone, the copy
  has no columns, or its sync failed, which is logged.

  OSS / no-workspace fallback: no-op that returns nil; without workspaces no run writes a copy."
  metabase-enterprise.workspaces.transform-hooks
  [_database _target]
  nil)

(defenterprise deactivate-workspace-copy!
  "Stop readers from listing the table whose copy in the workspace of the worktree of this thread is the warehouse
  table at `copy`, a `{:db :schema :name}` in the Database with `db-id`, after that warehouse table was dropped.
  Changes no stored row that describes the warehouse.

  OSS / no-workspace fallback: no-op."
  metabase-enterprise.workspaces.transform-hooks
  [_db-id _copy]
  nil)
