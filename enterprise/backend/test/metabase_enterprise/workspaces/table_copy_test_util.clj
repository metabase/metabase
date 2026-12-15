(ns metabase-enterprise.workspaces.table-copy-test-util
  "Helpers for tests of tables that a transform run wrote a copy of into a workspace, in an H2 warehouse."
  (:require
   [clojure.java.jdbc :as jdbc]
   [metabase-enterprise.workspaces.table-copy :as ws.table-copy]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copies-read]]
   [toucan2.core :as t2]))

(defn exec!
  "Run the SQL `statements` in the H2 warehouse with connection `details`, each on a plain connection of its own, which
  may create the warehouse: the connections of the H2 driver refuse to."
  [details & statements]
  (doseq [statement statements]
    (jdbc/execute! {:classname "org.h2.Driver" :subprotocol "h2" :subname (:db details)}
                   [statement]
                   {:transaction? false})))

(defn do-with-warehouse!
  "Call `f` with a new Database of an in-memory H2 warehouse in which `statements` ran, and drop the warehouse after. No
  remapping is linked when `f` starts, and the default worktree has copies while it has a remapping."
  [statements f]
  (let [details {:db (str "mem:ws_copy_" (u/generate-nano-id) ";DB_CLOSE_DELAY=-1")}]
    (apply exec! details statements)
    (try
      (with-copies-read
        (mt/with-temp [:model/Database database {:engine :h2 :details details}]
          (try
            (f database)
            (finally
              (sql-jdbc.conn/invalidate-pool-for-db! (:id database))))))
      (finally
        (exec! details "SHUTDOWN")))))

(defn remap!
  "Remap `PUBLIC.<table-name>` of `database` to its copy, `WS.PUBLIC__<table-name>`."
  [database table-name]
  (ws.table-remapping/add-mapping! (:id database)
                                   {:db "" :schema "PUBLIC" :table table-name}
                                   {:db "" :schema "WS" :table (str "PUBLIC__" table-name)}))

(defn test-data-schema
  "The schema of the tables of the test data of the current driver, or its database on a driver whose tables have no
  schema."
  []
  (or (t2/select-one-fn :schema :model/Table :id (mt/id :orders))
      (:db (:details (mt/db)))))

(defn sync-copy!
  "What a run in the worktree of this thread does after it wrote the copy of `target` of `database`: of
  `PUBLIC.<target>` for a table name, or of the table with the `:schema` and `:name` of a map."
  [database target]
  (ws.table-copy/sync-copy! (driver.u/lib-database (:id database))
                            (if (string? target)
                              {:schema "PUBLIC" :name target}
                              (select-keys target [:schema :name]))))

(defn copy-table-id
  "The id of the Table of the copy of `PUBLIC.<table-name>` of `database` that the worktree of this thread has, or nil."
  [database table-name]
  (t2/select-one-fn :to_table_id :table_remapping :database_id (:id database) :from_table_name table-name))

(defn do-with-copied-table!
  "Call `f` with a Database, synced, of the warehouse that `statements` make, in which a run has synced and linked the
  copy of the table `table-name`, and the id of the Table."
  [statements table-name f]
  (do-with-warehouse!
   statements
   (fn [database]
     ;; before the remapping, which a sync follows
     (sync/sync-database! (:id database))
     ;; a workspace has its remapping before a run writes the copy, and a sync then leaves the copy out of its list of
     ;; warehouse tables: drop the Tables that this sync listed in the schemas of the copies
     (t2/delete! :model/Table :db_id (:id database) :schema [:in ["WS" "WS2"]])
     (remap! database table-name)
     (f database (:id (sync-copy! database table-name))))))

(defn statement-count
  "The number of app DB statements that `thunk` runs: the least of three calls, since a cache that expires by time, such
  as that of the driver of a Database, adds some to a call now and then."
  [thunk]
  (apply min (repeatedly 3 #(t2/with-call-count [call-count]
                              (thunk)
                              (call-count)))))
