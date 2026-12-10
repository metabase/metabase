(ns metabase.workspaces.core
  "OSS-side public API for workspace mode.

   ## Three related-but-distinct concepts

   1. **Workspace mode** — a state of the remote sync worktree that the thread works in. True when the EE
      `workspaces-enabled` setting is on (the instance is a workspace), or when that worktree has a workspace of its
      own for any Database. The `workspace-mode?` predicate. The default worktree, where sync and scheduled jobs
      run, is in workspace mode only when the instance is.

   2. **Workspace-managed database** — a *database-scoped state*. True iff the
      instance's workspace or the worktree's workspace has an output schema for the database. The
      `(ws/db-workspace-namespace db-id)` predicate (EE only).

   3. **Table remapping engaged** — a *query-time data state*. True iff the worktree whose workspace
      the thread uses for the database ([[workspace-worktree-id]]) has `:model/TableRemapping` rows for it. The
      `(ws.remapping/enabled-for-db? db-id)` predicate. Transforms create the
      rows only while the database is workspace-managed, but rows can outlive
      that state. The rewriting responds to row existence alone; it does not
      check workspace mode.

   ## What this namespace gates

   `check-not-in-workspace-mode!` uses concept (1). Features blocked here (DB routing, actions, editing table data,
   CSV upload, model persistence) are refused in workspace mode for every Database, not per Database. On a
   workspace instance those features can't already be configured: it starts with empty everything except content
   (per Dan in proj-workspaces 2026-04-30).

   A worktree shares its Databases, their settings and database routing with the default worktree, so what the
   default worktree configures applies in a worktree that is in workspace mode. Two checks are per Database for
   that reason: a Database that any worktree has a workspace for can't become a router (and a router or
   destination can't be in a worktree's workspace), and the data-test guard asks whether the connection to the
   Database uses a workspace's login.

   ## OSS vs EE

   The OSS jar has no workspace mode (`workspace-mode?` returns false), so
   the gates are no-ops. The EE impl in `metabase-enterprise.workspaces.core`
   reads the `workspaces-enabled` setting and the workspace of the worktree."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.premium-features.core :refer [defenterprise]]))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *workspace-cache*
  "An atom bound by [[with-workspace-cache]] that keeps the workspace of each remote sync worktree that `body` read, or
  nil to read it from the app DB at each lookup. A binding per request, not a cache per process, so that a write on
  another node is seen at the next request."
  nil)

(defmacro with-workspace-cache
  "Run `body` with each remote sync worktree's workspace read once outside app-DB transactions, and again after a write
  in `body` that changes it. Inside a transaction, each lookup reads it. Nesting reuses the enclosing cache."
  [& body]
  `(binding [*workspace-cache* (or *workspace-cache* (atom {:generation 0, :by-worktree {}}))]
     ~@body))

(defn workspace-cache
  "The atom of the enclosing [[with-workspace-cache]], or nil."
  []
  *workspace-cache*)

(defenterprise workspace-mode?
  "True if the remote sync worktree this thread works in is in workspace mode: the EE `workspaces-enabled` setting
   is on, or the worktree has a workspace of its own for any Database.

   For the per-database check, use the EE function
   `metabase-enterprise.workspaces.core/db-workspace-namespace` (returns the
   workspace-isolated output namespace map when the workspace has an output schema for the database).

   The OSS fallback returns false."
  metabase-enterprise.workspaces.core
  []
  false)

(defenterprise workspace-worktree-id
  "The id of the remote sync worktree whose workspace this thread uses for the Database with `db-id`: the worktree it
  works in when that worktree has a workspace of its own for the Database, else the default worktree. The OSS
  fallback returns the default worktree."
  metabase-enterprise.workspaces.core
  [_db-id]
  mdb/default-worktree-id)

(defenterprise worktrees-deleted!
  "Forget what this process keeps for the remote sync worktrees with `worktree-ids`, whose delete committed: the
  workspaces that the enclosing [[with-workspace-cache]] read, and the connection pools opened with them. The OSS
  fallback does nothing."
  metabase-enterprise.workspaces.core
  [_worktree-ids]
  nil)

(defenterprise workspace-database-exists?
  "True if any workspace, including the workspace of any remote sync worktree, has a database row for the Database
   with `database-id`. The OSS fallback returns false, since OSS has no workspaces."
  metabase-enterprise.workspaces.core
  [_database-id]
  false)

(defenterprise check-database-workspace-schema-write!
  "Throws an HTTP 400 `ex-info` when a write would change a database's `database-workspace-schema` from
   `stored-schema` to `new-schema` while the `MB_WORKSPACES_ENABLED` env var is set. Does nothing when the two are
   equal. The OSS fallback does nothing."
  metabase-enterprise.workspaces.core
  [_stored-schema _new-schema]
  nil)

(defenterprise do-with-checked-database-settings
  "Call `write!`, which stores its argument as the whole settings of `database`, with `settings`, and return its value.
   `database` is the Database as it is stored, before the write. The EE implementation trims the
   `database-workspace-schema` of `settings`. When it differs from the stored one, it throws an HTTP 400 `ex-info`
   when the workspace of a remote sync worktree writes to that schema or the name is longer than the warehouse keeps,
   and no other workspace can take the schema while `write!` runs, in an app-DB transaction. The OSS fallback only
   calls `write!`."
  metabase-enterprise.workspaces.core
  [_database settings write!]
  (write! settings))

(defn check-not-in-workspace-mode!
  "Throws an HTTP 400 `ex-info` if the remote sync worktree this thread works in is in workspace mode.

   Use at API entry points and at write points for features that must be refused
   in a workspace (DB routing, actions, editing table data, CSV upload, model persistence). The check is for every
   Database, not per Database — see namespace docstring for the rationale."
  [feature-name]
  (when (workspace-mode?)
    (throw (ex-info (str feature-name " is not supported in a workspace.")
                    {:status-code 400
                     :feature feature-name
                     :workspace-mode true}))))
