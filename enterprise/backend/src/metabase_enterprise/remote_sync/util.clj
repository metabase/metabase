(ns metabase-enterprise.remote-sync.util
  "Functions of remote sync that the models and the other namespaces of the module share."
  (:require
   [medley.core :as m]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]))

(mu/defn delete-replacement-tables! :- :nil
  "Drop the replacement tables of `remappings` in their warehouses. A replacement table is the table that the transform
  runs of a remote sync worktree write in place of a target table. Reads the Databases in one statement. Throws when a
  table can't be dropped, so call it in the transaction that deletes the remappings. Throws before it drops any table
  when the schema of one of them is not one that sync leaves out, since no replacement table is in such a schema."
  [remappings :- [:sequential ::remote-sync.schema/table-remapping]]
  (when-let [schema (some #(when-not (driver.u/workspace-isolated-schema? %) %) (map :to_schema remappings))]
    (throw (ex-info (tru "A table in the schema {0} is not a replacement table, so it is not dropped." schema)
                    {:status-code 400})))
  (let [databases (m/index-by :id (remote-sync.db/databases (vec (distinct (map :database_id remappings)))))]
    (doseq [{database-id :database_id, schema :to_schema, table-name :to_table_name} remappings
            :let [database (get databases database-id)]]
      (driver.conn/with-transform-connection
        (driver/drop-transform-target! (driver.u/database->driver database)
                                       (lib-be/instance->metadata database :metadata/database)
                                       {:type :table, :schema schema, :name table-name}))))
  nil)
