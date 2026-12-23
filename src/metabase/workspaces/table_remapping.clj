(ns metabase.workspaces.table-remapping
  "The OSS namespace for workspace table remapping."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise workspace-remap-schema+name
  "The `{:schema :name}` of the workspace copy that a `TableRemapping` row records for the
  canonical table `from-spec`, or nil when there is no such row. OSS fallback is nil.

  Both input and output are the same `{:schema :name}` shape — symmetric so
  call sites don't have to translate between vector tuples and maps. The schema is
  `nil` for a table without one, as on its `:model/Table` row."
  metabase-enterprise.workspaces.table-remapping
  [_db-id _from-spec]
  nil)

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
  `to-spec` (`{:schema :name}` for the workspace destination), return a
  `{:schema :name}` map for the canonical table if a `TableRemapping` row
  records that pair as the workspace destination of a canonical table; return
  nil otherwise.

  Use at write-side `:model/Table` lookups where the transform pipeline has
  already mutated `:target.schema` to the workspace output schema, but the
  app-db Table row lives at the canonical schema. OSS fallback is nil so
  callers fall through to the unchanged identity.

  Both input and output are the same `{:schema :name}` shape — symmetric
  with `workspace-remap-schema+name` and matches `:model/Table` row vocabulary.
  The schema is `nil` for a table without one, since a Table-row predicate on
  `:schema \"\"` will not match a row stored as `:schema nil`."
  metabase-enterprise.workspaces.table-remapping
  [_db-id _to-spec]
  nil)
