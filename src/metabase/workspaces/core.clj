(ns metabase.workspaces.core
  "OSS-side public API for workspace mode.

   ## Three related-but-distinct concepts

   1. **Workspace mode** — an *instance-level state*. True iff the EE
      `workspaces-enabled` setting is on, which only the `MB_WORKSPACES_ENABLED` env var
      sets. The `workspace-mode?` predicate.

   2. **Workspace-managed database** — a *database-scoped state*. True iff this
      instance is in workspace mode AND the database has a `database-workspace-schema`
      database-local setting. The `(ws/db-workspace-namespace db-id)` predicate (EE only).

   3. **Table remapping engaged** — a *query-time data state*. True iff
      `:model/TableRemapping` rows exist for the database. The
      `(ws.remapping/enabled-for-db? db-id)` predicate. Transforms create the
      rows only while the database is workspace-managed. The default worktree
      follows the rows only in workspace mode, which can't change after the app
      DB is set up ([[lock-workspace-mode!]]); another worktree follows its own
      rows.

   ## What this namespace gates

   `check-not-in-workspace-mode!` uses concept (1) — the *instance-level*
   check. Features blocked here (DB routing, actions, editing table data, CSV
   upload, model persistence) are refused on a child instance entirely,
   not per-database. Rationale: workspace children boot with empty everything
   except content; per Dan in proj-workspaces 2026-04-30, those features can't
   already be configured. The instance-level gate is simpler and defensive —
   no escape hatch.

   If a future use case requires running a feature against a non-workspace-
   managed database on a child, refine the call sites to per-database checks
   using the EE `db-workspace-namespace` predicate.

   ## OSS vs EE

   The OSS jar has no workspace mode (`workspace-mode?` returns false), so
   the gates are no-ops. The EE impl in `metabase-enterprise.workspaces.core`
   reads the `workspaces-enabled` setting."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise workspace-mode?
  "True if this instance is running in workspace mode — the EE `workspaces-enabled`
   setting is on, which only the `MB_WORKSPACES_ENABLED` env var sets.

   For the per-database check, use the EE function
   `metabase-enterprise.workspaces.core/db-workspace-namespace` (returns the
   workspace-isolated output namespace map if this instance is in workspace mode
   AND the database has a `database-workspace-schema`).

   The OSS fallback returns false."
  metabase-enterprise.workspaces.core
  []
  false)

(defenterprise lock-workspace-mode!
  "Startup step: keep this instance in the mode its application database was set up in. Stores the value of
   `MB_WORKSPACES_ENABLED` (unset is false) in an application database that has none, and throws when the stored
   value differs from it, which stops the startup. The OSS fallback does nothing."
  metabase-enterprise.workspaces.core
  []
  nil)

(defenterprise workspace-database-exists?
  "True if any workspace has a database row for the Database with `database-id`. The OSS
   fallback returns false, since OSS has no workspaces."
  metabase-enterprise.workspaces.core
  [_database-id]
  false)

(defenterprise delete-worktree-workspaces!
  "Tear down the workspaces of the remote sync worktrees with `worktree-ids`, then call `delete-worktrees!`, which
  deletes the worktrees, so that no transform run of a worktree makes a workspace in between. Throws, calling nothing,
  when a teardown fails, and then the worktrees must stay. The OSS fallback only calls `delete-worktrees!`, since OSS
  has no workspaces."
  metabase-enterprise.workspaces.core
  [_worktree-ids delete-worktrees!]
  (delete-worktrees!)
  nil)

(defenterprise call-refingerprinting-field
  "Make a new fingerprint of `field`, usually after its type changed, and return its stats, or the Exception or
  `:sync/no-connection` of a failure. Calls `refingerprint!`, which makes it from the table in the warehouse, unless a
  transform wrote a copy of the table into the workspace: those who read that copy get the fingerprint of the copy. The
  OSS fallback always calls `refingerprint!`."
  metabase-enterprise.workspaces.table-copy
  [_field refingerprint!]
  (refingerprint!))

(defenterprise linked-remappings-of-database
  "The remappings of tables of the Database with `_database-id` to the copies that transforms wrote into a workspace
  and that a reader in the worktree of this thread sees in the place of the tables, each as `[id synced-at]`, the time
  of the last sync of the copy in milliseconds, ordered by id. A later run that writes a copy again changes its time.
  The OSS fallback is empty."
  metabase-enterprise.workspaces.table-copy
  [_database-id]
  [])

(defenterprise linked-table-ids-of-database
  "The ids of the Tables of the Database with `_database-id` that have a copy that a transform wrote into a workspace
  and that readers of some worktree see in their place. The OSS fallback is empty."
  metabase-enterprise.workspaces.table-copy
  [_database-id]
  #{})

(defenterprise copy-field-ids
  "A map from Field id to the id of the Field of a copy that stands in for it, for each of the Fields with `_field-ids`
  whose Table has a linked copy that this thread follows (by [[metabase.app-db.core/copies-worktree-id]]). The Field
  of the copy holds the fingerprint and the list values. The OSS fallback is empty."
  metabase-enterprise.workspaces.table-copy
  [_field-ids]
  {})

(defenterprise worktree-workspace?
  "Whether the remote sync worktree of this thread has a workspace for the Database with `_database-id`: the default
  worktree on an instance in workspace mode whose Database has a `database-workspace-schema`, or another worktree with
  a workspace of its own. False costs one app DB read in a worktree other than the default one, and none in the
  default worktree outside workspace mode. The OSS fallback returns false."
  metabase-enterprise.workspaces.table-copy
  [_database-id]
  false)

(defenterprise sync-worktree-copies!
  "Describe the copies that transforms of the remote sync worktree of this thread wrote into its workspace for the
  Database with `_database-id`: every copy, or with `_target`, a map with the `:schema` and `:name` of a table, only
  the copy of that table. It runs in the scope of that worktree, with its workspace login, and writes rows only for
  tables that a remapping points to. The OSS fallback does nothing."
  metabase-enterprise.workspaces.table-copy
  [_database-id _target]
  nil)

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
