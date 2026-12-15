(ns metabase.workspaces.table-remapping
  "The OSS namespace for workspace table remapping."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise workspace-remap-schema+name
  "In workspace mode, a Table at the canonical identity `from-spec` may be backed
  by a physically-different warehouse table recorded in `table_remapping`. Returns
  a `{:db :schema :name}` map for the workspace destination when a remapping
  exists so sync asks the driver about the isolated warehouse location; returns
  nil otherwise (OSS fallback) so the driver is queried at the logical identity.

  Both input and output are the same `{:db :schema :name}` shape — symmetric so
  call sites don't have to translate between vector tuples and maps. Slot values
  are normalized to the form `:model/Table` rows actually carry: a string for
  engines that emit that AST position; `nil` for engines that don't. For MySQL,
  both `:db` and `:schema` are `nil` on a Table row (the connection's bound DB
  serves as the implicit catalog; MySQL has no schemas)."
  metabase-enterprise.workspaces.table-remapping
  [_db-id _from-spec]
  nil)

(defenterprise workspace-table-remapper
  "A function of a canonical `{:db :schema :name}` to what [[workspace-remap-schema+name]] returns for it on the
  Database with `db-id`, with the remappings read once for every Table of the Database; the OSS fallback maps every
  Table to nil."
  metabase-enterprise.workspaces.table-remapping
  [_db-id]
  (constantly nil))

(defenterprise call-with-display-context
  "Invoke `thunk` with workspace remapping suppressed. Used by display-only paths
  (the QB's `POST /api/dataset/native` SQL preview, anywhere we surface compiled
  SQL to the user) so users see canonical-schema SQL instead of the workspace
  isolation schema. The query still executes against the isolation schema at
  warehouse time -- this only affects what the user *sees* in the SQL preview.

  OSS fallback: just calls the thunk. EE impl binds
  `ws.remapping/*skip-remapping?*` true around it, which short-circuits both
  Phase 1 (metadata override) and Phase 2 (SQLGlot rewrite).

  Use [[with-display-context]] for the macro form."
  metabase-enterprise.workspaces.table-remapping
  [thunk]
  (thunk))

(defmacro with-display-context
  "Suppress workspace remapping inside `body` so compiled SQL surfaces in canonical
  vocabulary instead of isolation-schema vocabulary. Wrapper around
  [[call-with-display-context]]."
  [& body]
  `(call-with-display-context (fn [] ~@body)))

(defenterprise canonical-schema+name
  "Inverse of `workspace-remap-schema+name`. Given an isolation-side
  `to-spec` (`{:db :schema :name}` for the workspace destination), return a
  `{:db :schema :name}` map for the canonical table if a `TableRemapping` row
  records that pair as the workspace destination of a canonical table; return
  nil otherwise.

  Use at write-side `:model/Table` lookups where the transform pipeline has
  already mutated `:target.schema` to the workspace output schema, but the
  app-db Table row lives at the canonical schema. OSS fallback is nil so
  callers fall through to the unchanged identity.

  Both input and output are the same `{:db :schema :name}` shape — symmetric
  with `workspace-remap-schema+name` and matches `:model/Table` row vocabulary.
  Slot values are driver-normalized: a string for engines that emit that AST
  position; `nil` for engines that don't. For MySQL, both `:db` and `:schema`
  are `nil` because that's what `:model/Table` rows on MySQL store, and a
  Table-row predicate on `:schema \"\"` will not match a row stored as
  `:schema nil`.

  Caveats (tracked separately):
  - Trusts the active `TableRemapping` row set. If a `WorkspaceDatabase`
    deprovision leaves stale rows behind, this hook will still translate
    against them. See the deprovision-clears-remappings cleanup in
    `workspaces-v2.md` worklog.
  - The H7 second half (cross-DB workspaces on BigQuery) needs
    callers to thread `:db` through the spec end-to-end. Both this hook and
    `add-transform-target-mapping!` now carry the slot."
  metabase-enterprise.workspaces.table-remapping
  [_db-id _to-spec]
  nil)
