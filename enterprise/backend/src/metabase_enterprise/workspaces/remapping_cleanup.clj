(ns metabase-enterprise.workspaces.remapping-cleanup
  "Lifecycle hook: clear `TableRemapping` rows when a `WorkspaceDatabase` is
   deprovisioned.

   Lives as a leaf to break a `provisioning` -> `table-remapping` -> `core` ->
   `provisioning` require cycle: the deprovision path needs to delete remapping
   rows scoped to the workspace's iso namespace, but `table-remapping` reaches
   back through `workspaces.core` which loads `provisioning`. The `:db`-slot
   derivation goes through [[metabase.driver.sql/db-slot-value]] so this ns
   has no workspace deps beyond the model registration."
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase.app-db.core :as app-db]
   [metabase.driver.sql :as driver.sql]))

(defn- iso-db-slot
  "Value of the `:db` AST slot a `TableRemapping.to_db` carries for `database`'s
   engine. Empty string for drivers that don't populate the `:db` slot
   (Postgres, Redshift, H2, ClickHouse) — the storage sentinel. For drivers
   that do (MySQL, SQL Server, BigQuery), consults
   [[metabase.driver.sql/db-slot-value]]."
  [database]
  (or (driver.sql/db-slot-value (:engine database) database) ""))

(defn clear-mappings-for-iso!
  "Delete every `TableRemapping` row on `database`'s id whose `to_*` slots match
   the iso namespace `(iso-db, iso-schema)` for this workspace_database row.

   Idempotent — 0 rows deleted is a valid outcome when nothing was registered
   (e.g. a workspace_database that was provisioned but never had a transform run).

   Deletes only remappings of the worktree of this thread: another worktree can remap
   the same canonical table of the same metabase_database, and its rows stay.

   Returns the count of rows deleted."
  [database database-id output-namespace]
  (long
   (table-remapping/delete-table-remappings-into! database-id (iso-db-slot database) (or output-namespace ""))))

(defn clear-mappings-of-workspace-database!
  "[[clear-mappings-for-iso!]] for the WorkspaceDatabase `wsd` of `database`, whose output namespace is
   `output-namespace`, in the remote sync worktree whose workspace it is: that of its Workspace, which a teardown in
   another scope must not miss, or the worktree of this thread for a Workspace that has none."
  [database wsd output-namespace]
  (if-let [worktree-id (ws.db/workspace-worktree-id (:workspace_id wsd))]
    (app-db/with-worktree-scope worktree-id
      (clear-mappings-for-iso! database (:database_id wsd) output-namespace))
    (clear-mappings-for-iso! database (:database_id wsd) output-namespace)))
