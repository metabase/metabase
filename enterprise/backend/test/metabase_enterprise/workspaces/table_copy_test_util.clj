(ns metabase-enterprise.workspaces.table-copy-test-util
  "Helpers for tests of tables that a transform run wrote a copy of into a workspace, in an H2 warehouse."
  (:require
   [clojure.java.jdbc :as jdbc]
   [metabase-enterprise.workspaces.table-copy :as ws.table-copy]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copy-worktrees]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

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
  worktree has a copy record when `f` starts."
  [statements f]
  (let [details {:db (str "mem:ws_copy_" (u/generate-nano-id) ";DB_CLOSE_DELAY=-1")}]
    (apply exec! details statements)
    (try
      (with-copy-worktrees []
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

(defn record-copy!
  "What a run does after it wrote the copy of `PUBLIC.<table-name>` of `database`, in the worktree this thread works in."
  [database table-name]
  (ws.table-copy/record-table-copy! (lib.metadata/database (lib-be/application-database-metadata-provider (:id database)))
                                    {:schema "PUBLIC" :name table-name}
                                    (fn [save-records!]
                                      (save-records!)
                                      true)))

(defn do-with-copied-table!
  "Call `f` with a Database, synced, of the warehouse that `statements` make, in which the default worktree has recorded
  its copy of the table `table-name`, and the id of the Table."
  [statements table-name f]
  (do-with-warehouse!
   statements
   (fn [database]
     ;; before the remapping, which a sync follows
     (sync/sync-database! (:id database))
     (remap! database table-name)
     (f database (:id (record-copy! database table-name))))))

(defn statement-count
  "The number of app DB statements that `thunk` runs: the least of three calls, since a cache that expires by time, such
  as that of the driver of a Database, adds some to a call now and then."
  [thunk]
  (apply min (repeatedly 3 #(t2/with-call-count [call-count]
                              (thunk)
                              (call-count)))))
