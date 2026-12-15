(ns metabase-enterprise.workspaces.table-copy-test-util
  "Helpers for tests of tables that a transform run wrote a copy of into a workspace."
  (:require
   [clojure.java.jdbc :as jdbc]
   [metabase-enterprise.workspaces.table-copy :as ws.table-copy]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.query-processor :as qp]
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
  "Remap `PUBLIC.<table-name>` of `database` to its copy, `PUBLIC__<table-name>` in the schema `mb__isolation_ws`,
  which has the prefix of the schemas of workspaces, so that no sync of the Database lists it."
  [database table-name]
  (ws.table-remapping/add-mapping! (:id database)
                                   {:db "" :schema "PUBLIC" :table table-name}
                                   {:db "" :schema "mb__isolation_ws" :table (str "PUBLIC__" table-name)}))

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
     (sync/sync-database! (:id database))
     (remap! database table-name)
     (f database (:id (sync-copy! database table-name))))))

(defn statement-count
  "The number of app DB statements that `thunk` runs: the least of three calls, since a cache that expires by time, such
  as that of the driver of a Database, adds some to a call now and then."
  [thunk]
  (apply min (repeatedly 3 #(t2/with-call-count [call-count]
                              (thunk)
                              (call-count)))))

;;; ------------------------------------- The warehouse of each driver under test --------------------------------------

(defn do-with-driver-warehouse!
  "Call `f` with a Database of the warehouse of the driver under test in which `statements` ran, and a function that
  runs a list of statements in that warehouse. Run each of `cleanup` after, whether or not it fails; an H2 warehouse
  is in memory, and is dropped. The Database is a row of its own, so that its Tables are no Tables of the test data.
  No remapping is linked when `f` starts, and the default worktree has copies while it has a remapping."
  [statements cleanup f]
  (let [driver driver/*driver*]
    (if (= :h2 driver)
      (do-with-warehouse! statements (fn [database]
                                       (f database #(apply exec! (:details database) %))))
      (let [details (:details (mt/db))
            spec    (sql-jdbc.conn/connection-details->spec driver details)
            run!    (fn [statements]
                      (doseq [statement statements]
                        (jdbc/execute! spec [statement] {:transaction? false})))]
        (try
          (run! statements)
          (with-copies-read
            (mt/with-temp [:model/Database database {:engine driver :details details}]
              (try
                ;; the tables of these tests do not have the names of tables of the test data
                (ws.tu/with-redshift-describe-filter-disabled #(f database run!))
                (finally
                  (sql-jdbc.conn/invalidate-pool-for-db! (:id database))))))
          (finally
            (doseq [statement cleanup]
              (u/ignore-exceptions (run! [statement])))))))))

(defn drivers
  "The drivers under test: the SQL drivers with workspaces, whose warehouse takes the statements of these tests, and H2, whose
  remappings the tests of copies write themselves."
  []
  (conj (into #{} (filter #(isa? driver/hierarchy % :sql-jdbc)) (mt/normal-drivers-with-feature :workspace))
        :h2))

(defn namespace-slot
  "The level of a TableRemapping that names the namespace of a workspace on `driver`: the last level that its
  identifiers have, a database on MySQL and a schema on PostgreSQL."
  [driver]
  (last (driver/qualified-name-components driver)))

(defn namespace-kind
  "What the namespace of a workspace is in the DDL of `driver`."
  [driver]
  (if (#{:mysql :clickhouse} driver) "DATABASE" "SCHEMA"))

(defn fields
  "The top-level Fields of the Table with `table-id` by name in lower case, as this thread reads them."
  [table-id]
  (t2/select-fn->fn (comp u/lower-case-en :name) identity :model/Field :table_id table-id :parent_id nil))

(defn value-range [field]
  ((juxt :min :max) (get-in field [:fingerprint :type :type/Number])))

(defn list-values!
  "The values that a filter on the Field with `field-id` lists for this thread."
  [field-id]
  (mt/with-current-user (mt/user->id :crowberto)
    (let [field (t2/select-one :model/Field :id field-id)]
      (->> (get (params.field-values/get-or-create-field-values-by-field-id! [field]) field-id)
           :values
           (mapv #(cond-> % (sequential? %) first))))))

(defn totals
  "The number of rows of the Table with `table-id` and the least and greatest value of its Field with `total-id`, as a
  query of this thread returns them."
  [database table-id total-id]
  (let [mp    (lib-be/application-database-metadata-provider (:id database))
        total (lib.metadata/field mp total-id)]
    (->> (-> (lib/query mp (lib.metadata/table mp table-id))
             (lib/aggregate (lib/count))
             (lib/aggregate (lib/min total))
             (lib/aggregate (lib/max total)))
         qp/process-query
         mt/rows
         first
         (mapv long))))

(defn row-count
  "The number of rows of the Table with `table-id`, as a query of this thread returns it."
  [database table-id]
  (let [mp (lib-be/application-database-metadata-provider (:id database))]
    (->> (-> (lib/query mp (lib.metadata/table mp table-id))
             (lib/aggregate (lib/count)))
         qp/process-query
         mt/rows
         ffirst
         long)))
