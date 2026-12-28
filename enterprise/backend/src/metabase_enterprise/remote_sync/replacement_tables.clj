(ns metabase-enterprise.remote-sync.replacement-tables
  "Deleting replacement tables, the tables that the transform runs of a remote sync worktree write in place of the
  target tables."
  (:require
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.models.table :as table]))

(mu/defn delete-replacement-tables! :- :nil
  "Drop the replacement tables of `remappings`, deleted remappings, in their warehouses, and delete the Tables of those
  that have one. Throws when a table can't be dropped, so call it in the transaction that deletes the remappings."
  [remappings :- [:sequential ::remote-sync.schema/table-remapping]]
  (doseq [{database-id :database_id, schema :to_schema, table-name :to_table_name} remappings]
    (driver.conn/with-transform-connection
      (driver/drop-transform-target! (driver.u/database->driver database-id)
                                     (driver.u/lib-database database-id)
                                     {:type :table, :schema schema, :name table-name}))
    (when-let [{table-id :id} (remote-sync.db/stored-table
                               {:database_id database-id :schema schema :name table-name})]
      (remote-sync.db/forget-target-table! table-id)
      (mdb/with-default-worktree-scope
        (table/delete-tables! [table-id]))))
  nil)
