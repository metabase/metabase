(ns metabase-enterprise.remote-sync.replacement-tables
  "Deleting replacement tables, the tables that the transform runs of a remote sync worktree write in place of the
  target tables."
  (:require
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(set! *warn-on-reflection* true)

(mu/defn delete-replacement-tables! :- :nil
  "Drop the stored Tables `tables` in their warehouses and delete their rows, except those that are still the
  replacement of a table in some worktree. A table that can't be dropped is logged, and its row is deleted anyway."
  [tables :- [:sequential ::warehouse-schema.schema/table]]
  (let [in-use (remote-sync.db/replacement-table-ids (mapv :id tables))
        tables (into [] (remove (comp in-use :id)) tables)]
    (doseq [{database-id :db_id, :keys [schema], table-name :name} tables]
      (try
        (driver.conn/with-write-connection :replacement-deletion
          (driver/drop-transform-target! (driver.u/database->driver database-id)
                                         (driver.u/lib-database database-id)
                                         {:type :table, :schema schema, :name table-name}))
        (catch Throwable e
          (log/warnf e "Could not drop the replacement table %s.%s of the database %d" schema table-name database-id))))
    (mdb/with-default-worktree-scope
      (table/delete-tables! (mapv :id tables)))
    nil))
