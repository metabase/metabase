(ns ^:mb/driver-tests metabase-enterprise.workspaces.default-workspace-test
  "A workspace instance, whose workspace is that of the default worktree, on the warehouse of each SQL driver with
  workspaces, and on H2. A transform run describes the copy that it wrote and changes no stored Table or Field row
  that exists. A full sync describes the real warehouse on the stored rows. Each worktree reads through one workspace,
  also after a full sync. No row of a copy outlives its remapping."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.remapping-cleanup :as ws.remapping-cleanup]
   [metabase-enterprise.workspaces.table-copy :as ws.table-copy]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase-enterprise.workspaces.transform-hooks :as ws.transform-hooks]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.startup.core :as startup]
   [metabase.sync.core :as sync]
   [metabase.sync.metadata-sync.wire :as wire]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.transforms.models.transform-run :as transform-run]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.models.table :as table]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

;;; ------------------------------------------------- The warehouse --------------------------------------------------

(defn- names
  "The names of the warehouse objects of one test on `driver`, in the case that the warehouse gives an unquoted name:
  the tables `:orders` and `:other` in `:home`, the namespace of the test data; `:fresh`, a table that no statement
  makes; the `:namespace` of the workspace; and the `:suffix` that all of these names end with, and no other name."
  [driver]
  (let [suffix (u/lower-case-en (mt/random-name))
        fold   (if (= :h2 driver) u/upper-case-en identity)]
    {:home      (copy.tu/test-data-schema)
     :orders    (fold (str "wsd_orders_" suffix))
     :other     (fold (str "wsd_other_" suffix))
     :fresh     (fold (str "wsd_fresh_" suffix))
     ;; in lower case on every driver: a sync leaves out a schema that has the prefix of the schemas of workspaces
     :namespace (str "mb__isolation_wsd_ns_" suffix)
     :suffix    suffix}))

(defn- create-statements
  "The statements that make, on `driver`, a table of ten orders and a table of two places in `:home`, and the empty
  namespace of the workspace."
  [driver {:keys [home orders other namespace]}]
  (let [table #(apply sql.u/quote-name driver :table %&)]
    [(str "CREATE TABLE " (table home orders)
          " (id INT PRIMARY KEY, total INT, qty INT, status VARCHAR(20), gone VARCHAR(20))")
     (str "INSERT INTO " (table home orders) " VALUES "
          (str/join ", " (for [i (range 1 11)]
                           (format "(%d, %d, %d, '%s', 'g')" i i i (if (odd? i) "prod-a" "prod-b")))))
     (str "CREATE TABLE " (table home other) " (id INT PRIMARY KEY, city VARCHAR(20))")
     (str "INSERT INTO " (table home other) " VALUES (1, 'Oslo'), (2, 'Rome')")
     (str "CREATE " (copy.tu/namespace-kind driver) " " (table namespace))]))

(defn- drop-statements
  "The statements that drop what [[create-statements]] and the runs of a test made."
  [driver {:keys [home orders other namespace]}]
  (let [table #(apply sql.u/quote-name driver :table %&)
        kind  (copy.tu/namespace-kind driver)]
    (concat
     (if (= :sqlserver driver)
       ;; SQL Server drops only an empty schema
       [(format (str "DECLARE @drop NVARCHAR(MAX) = N''; "
                     "SELECT @drop += N'DROP TABLE ' + QUOTENAME(s.name) + N'.' + QUOTENAME(t.name) + N'; ' "
                     "FROM sys.tables t JOIN sys.schemas s ON s.schema_id = t.schema_id WHERE s.name = N'%s'; "
                     "EXEC sp_executesql @drop")
                namespace)
        (str "DROP SCHEMA " (table namespace))]
       [(str "DROP " kind " " (table namespace) (when (= "SCHEMA" kind) " CASCADE"))])
     [(str "DROP TABLE " (table home orders))
      (str "DROP TABLE " (table home other))])))

(def ^:private copy-query
  "The query of the transforms of these tests. The table that it makes differs from the orders of
  [[create-statements]]: a column more (`extra`), a column less (`gone`), text in `total`, and two other rows."
  (str "SELECT 1 AS id, 'a' AS total, 1001 AS qty, 'copy-a' AS status, 7 AS extra"
       " UNION ALL SELECT 2, 'b', 1002, 'copy-b', 7"))

(defn- write-h2-copy!
  "Write the table that [[copy-query]] makes at `target`, the `:schema` and `:name` that a run writes to, in the H2
  warehouse with connection `details`."
  [details {:keys [schema name]}]
  (let [table (format "\"%s\".\"%s\"" schema name)]
    (copy.tu/exec! details
                   (str "DROP TABLE IF EXISTS " table)
                   (str "CREATE TABLE " table " (ID INT, TOTAL VARCHAR(20), QTY INT, STATUS VARCHAR(20), EXTRA INT)")
                   (str "INSERT INTO " table " VALUES (1, 'a', 1001, 'copy-a', 7), (2, 'b', 1002, 'copy-b', 7)"))))

;;; ---------------------------------------------- The workspace instance ----------------------------------------------

(defn- do-with-workspace-instance!
  "Call `f` with a workspace instance: a map of the `:database` of the warehouse of the driver under test, synced
  before the instance became a workspace, whose workspace namespace is empty; the `:names` of its warehouse objects;
  `:orders`, the Table of its orders, whose `status` lists its values; and `:run-statements!`, a function that runs
  a list of statements in the warehouse."
  [f]
  (let [driver driver/*driver*
        names  (names driver)]
    (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
      (copy.tu/do-with-driver-warehouse!
       (create-statements driver names)
       (drop-statements driver names)
       (fn [{db-id :id} run-statements!]
         (t2/update! :model/Database :id db-id {:settings {:database-workspace-schema (:namespace names)}})
         (sync/sync-database! db-id)
         (let [orders (t2/select-one :model/Table :db_id db-id :name (:orders names))]
           (t2/update! :model/Field :id (:id (get (copy.tu/fields (:id orders)) "status")) {:has_field_values :list})
           (ws.tu/with-workspace-mode
             (try
               (f {:database        (t2/select-one :model/Database :id db-id)
                   :names           names
                   :orders          orders
                   :run-statements! run-statements!})
               (finally
                 (table-remapping/delete-all-table-remappings!))))))))))

(defn- transform-row
  "The row of a transform of the instance that writes the rows of [[copy-query]] to the table `table-name` of the
  namespace of the test data."
  [{:keys [database orders]} table-name]
  {:name   (str "wsd-" table-name)
   :source {:type  :query
            :query (lib/native-query (lib-be/application-database-metadata-provider (:id database)) copy-query)}
   :target {:type :table, :schema (:schema orders), :name table-name}})

(defn- run-transform!
  "Run `transform` on the instance as a user does, and return the status of that run. H2 has no transforms, so there
  the write of the run is a statement that writes the same table at the target of the run; the rest of the run is the
  real one. On MySQL and on SQL Server the table that an earlier run wrote is dropped first, because a later run fails
  there. On MySQL a run does not find a table in the database of a workspace, so its `CREATE TABLE` fails when the
  table exists. On SQL Server a run renames the table that it wrote by its name alone, which names no table outside
  the default schema of the connection."
  [{:keys [database run-statements!]} transform]
  (case driver/*driver*
    :h2
    (with-redefs [driver/schema-exists?           (constantly true)
                  transforms-base.i/execute-base! (fn [transform _opts]
                                                    (write-h2-copy! (:details database) (:target transform))
                                                    {:status :succeeded})]
      (transforms.execute/execute! transform {:run-method :manual}))

    (:mysql :sqlserver)
    (let [{:keys [db schema name]} (ws.transform-hooks/workspace-transform-target (:id database) (:target transform))]
      (run-statements! [(str "DROP TABLE IF EXISTS "
                             (apply sql.u/quote-name driver/*driver* :table (remove nil? [db schema name])))])
      (transforms.execute/execute! transform {:run-method :manual}))

    (transforms.execute/execute! transform {:run-method :manual}))
  (t2/select-one-fn :status :model/TransformRun :transform_id (:id transform) {:order-by [[:id :desc]]}))

(defn- give-workspace!
  "Give the worktree with `worktree-id` a workspace of its own, as readers tell one: a remapping of the table `:other`
  of the instance, to a copy that the warehouse does not have."
  [{:keys [database names]} worktree-id]
  (let [other (t2/select-one :model/Table :db_id (:id database) :name (:other names))
        from  (ws.table-remapping/spec-for-table database other)]
    (mdb/with-worktree-scope worktree-id
      (ws.table-remapping/add-mapping! (:id database)
                                       from
                                       (assoc from
                                              (copy.tu/namespace-slot driver/*driver*) (:namespace names)
                                              :table "wsd_no_such_copy")))))

;;; --------------------------------------------------- The readers ----------------------------------------------------

(def ^:private production
  "What a reader of the orders of [[create-statements]] gets: see [[reads!]]."
  {:columns #{"id" "total" "qty" "status" "gone"}
   :total   :number
   :qty     [1.0 10.0]
   :status  ["prod-a" "prod-b"]
   :rows    10})

(def ^:private copy
  "What a reader of the table that [[copy-query]] makes gets: see [[reads!]]."
  {:columns #{"id" "total" "qty" "status" "extra"}
   :total   :text
   :qty     [1001.0 1002.0]
   :status  ["copy-a" "copy-b"]
   :rows    2})

(defn- copy-after-a-later-sync
  "What a reader of the copy gets after a sync of the copy that found list values of an earlier sync: [[copy]]. On
  MySQL this pins a fault of the rewrite of native SQL: such a sync scans the list values with a native query that
  names the table without its database, and the rewrite sends only a name with its database to the copy, so the
  scan reads the table of production."
  []
  (cond-> copy
    (= :mysql driver/*driver*) (assoc :status (:status production))))

(defn- reads!
  "What this thread reads of the Table with `table-id`: its active `:columns`, whether `:total` is text or a number,
  the least and greatest value in the fingerprint of `:qty`, the values that a filter on `:status` lists, and the
  number of `:rows` that a query returns."
  [database table-id]
  (let [fields (copy.tu/fields table-id)]
    {:columns (into #{} (keep (fn [[column field]] (when (:active field) column))) fields)
     :total   (if (isa? (:base_type (get fields "total")) :type/Text) :text :number)
     :qty     (copy.tu/value-range (get fields "qty"))
     :status  (copy.tu/list-values! (:id (get fields "status")))
     :rows    (copy.tu/row-count database table-id)}))

(defn- comparable
  "The columns of a stored `row` that a sync with nothing to change leaves as they are."
  [row]
  (dissoc (into {} row) :updated_at :last_analyzed :estimated_row_count))

(defn- stored-rows
  "The stored rows that describe the tables of the Database with `db-id` named `table-names`: the Table rows and their
  Field rows by id, and the full list values by Field id."
  [db-id table-names]
  (mdb/with-stored-rows-scope
    (let [tables (t2/select :model/Table :db_id db-id :name [:in table-names])
          fields (when (seq tables)
                   (t2/select :model/Field :table_id [:in (map :id tables)]))]
      {:tables (into {} (map (juxt :id comparable)) tables)
       :fields (into {} (map (juxt :id comparable)) fields)
       :values (if (seq fields)
                 (t2/select-fn->fn :field_id :values :model/FieldValues
                                   :type :full, :field_id [:in (map :id fields)])
                 {})})))

(defn- added-fields
  "The Field rows of `after` that `before`, an earlier result of [[stored-rows]], does not have."
  [before after]
  (vals (apply dissoc (:fields after) (keys (:fields before)))))

(defn- copy-rows
  "The rows of the copies of every worktree in the Database with `db-id`, as they are stored: Table rows, Field rows,
  and the list values by Field id."
  [db-id]
  (mdb/with-all-worktrees-scope
    (let [tables (t2/select :metabase_table :db_id db-id :remapping_worktree_id [:not= nil] {:order-by [[:id :asc]]})
          fields (when (seq tables)
                   (t2/select :metabase_field :table_id [:in (map :id tables)] {:order-by [[:id :asc]]}))]
      {:tables (mapv comparable tables)
       :fields (mapv comparable fields)
       :values (if (seq fields)
                 (t2/select-fn->fn :field_id :values :metabase_fieldvalues :field_id [:in (map :id fields)])
                 {})})))

(defn- remappings
  "The TableRemapping rows of every worktree in the Database with `db-id`, as they are stored."
  [db-id]
  (mdb/with-all-worktrees-scope
    (mapv #(into {} %) (t2/select :table_remapping :database_id db-id {:order-by [[:id :asc]]}))))

(defn- forget-copies!
  "Make the remappings of the Database with `db-id`, which are those of the default worktree, as an instance has them
  that got them before copies were synced: with no linked copy, and with no rows of a copy. Deletes them, which deletes
  the rows of their copies, and adds them again in their order."
  [db-id]
  (let [stored (remappings db-id)]
    (ws.table-remapping/clear-mappings-for-db! db-id)
    (doseq [{:keys [from_db from_schema from_table_name to_db to_schema to_table_name]} stored]
      (ws.table-remapping/add-mapping! db-id
                                       {:db from_db, :schema from_schema, :table from_table_name}
                                       {:db to_db, :schema to_schema, :table to_table_name}))))

;;; ---------------------------------------------------- The tests -----------------------------------------------------

(deftest ^:synchronized a-run-describes-its-copy-and-changes-no-existing-stored-row-test
  (mt/test-drivers (copy.tu/drivers)
    (do-with-workspace-instance!
     (fn [{:keys [database names orders] :as instance}]
       (mt/with-temp [:model/RemoteSyncWorktree {none :id} {:branch "no-workspace"}
                      :model/RemoteSyncWorktree {own :id}  {:branch "a-workspace-of-its-own"}
                      :model/Transform          transform  (transform-row instance (:orders names))]
         (let [db-id    (:id database)
               table-id (:id orders)
               in-none  (fn [f] (mdb/with-worktree-scope none (f)))
               in-own   (fn [f] (mdb/with-worktree-scope own (f)))
               stored   (fn [f] (mdb/with-stored-rows-scope (f)))
               read     #(reads! database table-id)]
           (give-workspace! instance own)
           (testing "premise: before the run, every worktree reads the table of the warehouse"
             (is (= production (read)))
             (is (= production (in-none read)))
             (is (= production (in-own read))))
           (let [before (stored-rows db-id [(:orders names)])]
             (testing "the run succeeds, and its transform names the Table of its target"
               (is (= :succeeded (run-transform! instance transform)))
               (is (= table-id (t2/select-one-fn :target_table_id :model/Transform :id (:id transform)))))
             (testing (str "the run changes no stored row that exists, and adds an inactive Field for the column that "
                           "only the copy has")
               (let [after (stored-rows db-id [(:orders names)])]
                 (is (= (:tables before) (:tables after)))
                 (is (= (:fields before) (select-keys (:fields after) (keys (:fields before)))))
                 (is (=? [{:name #"(?i)extra", :active false, :table_id table-id}] (added-fields before after)))
                 (is (= (:values before) (:values after))))))
           (testing "the default worktree reads the copy: its columns, types, fingerprints, list values and rows"
             (is (= copy (read))))
           (testing "a worktree with no workspace reads the table of the warehouse"
             (is (= production (in-none read))))
           (testing "a worktree with a workspace of its own and no copy of the table reads the table of the warehouse"
             (is (= production (in-own read))))
           (testing "a reader of the stored rows reads the table of the warehouse, and its queries follow no remapping"
             (is (= production (stored read))))))))))

(deftest ^:synchronized a-full-sync-describes-the-warehouse-test
  (mt/test-drivers (copy.tu/drivers)
    (do-with-workspace-instance!
     (fn [{:keys [database names orders] :as instance}]
       (mt/with-temp [:model/RemoteSyncWorktree {none :id} {:branch "no-workspace"}
                      :model/RemoteSyncWorktree {own :id}  {:branch "a-workspace-of-its-own"}
                      :model/Transform          transform  (transform-row instance (:orders names))]
         (let [db-id    (:id database)
               table-id (:id orders)
               read     #(reads! database table-id)]
           (give-workspace! instance own)
           (testing "premise: the instance was synced before it had a workspace"
             (is (= production (read))))
           (let [no-workspace (stored-rows db-id [(:orders names)])
                 field-id     (fn [column] (:id (get (copy.tu/fields table-id) column)))
                 qty-id       (field-id "qty")
                 status-id    (field-id "status")]
             (is (= :succeeded (run-transform! instance transform)))
             (testing "premise: the run synced a copy, which the default worktree reads"
               (is (= copy (read))))
             (let [copy-before (copy-rows db-id)]
               (is (seq (:tables copy-before)))
               ;; make the sync analyze the table again, as after a new version of the fingerprints, and give its
               ;; scan of the list values something to change
               (t2/update! :metabase_field :id qty-id {:fingerprint_version 0, :fingerprint nil})
               (is (= 1 (t2/update! :model/FieldValues :field_id status-id :type :full {:values ["stale"]})))
               (sync/sync-database! db-id)
               (testing "a full sync and its analysis give the stored rows, fingerprints and list values of an
                         instance with no workspace, with an inactive Field for the column that only the copy has"
                 (let [after (stored-rows db-id [(:orders names)])]
                   (is (= (:tables no-workspace) (:tables after)))
                   (is (= (:fields no-workspace) (select-keys (:fields after) (keys (:fields no-workspace)))))
                   (is (=? [{:name #"(?i)extra", :active false}] (added-fields no-workspace after)))
                   (is (= (:values no-workspace) (:values after)))))
               (testing "it changes no row of the copy"
                 (is (= copy-before (copy-rows db-id))))
               (testing "it lists no table of the namespace of the workspace"
                 ;; the tables of this test alone: the warehouse may hold what another test left
                 (is (= #{(:orders names) (:other names)}
                        (mdb/with-stored-rows-scope
                          (t2/select-fn-set :name :model/Table
                                            :db_id db-id
                                            {:where [:like [:lower :name] (str "%" (:suffix names) "%")]})))))
               (testing "after it, each worktree reads as before: the default worktree its copy, the others the
                         table of the warehouse"
                 (is (= copy (read)))
                 (is (= production (mdb/with-worktree-scope none (read))))
                 (is (= production (mdb/with-worktree-scope own (read)))))))))))))

(deftest ^:synchronized a-table-that-only-the-copy-has-test
  (mt/test-drivers (copy.tu/drivers)
    (do-with-workspace-instance!
     (fn [{:keys [database names] :as instance}]
       (mt/with-temp [:model/RemoteSyncWorktree {own :id}  {:branch "a-workspace-of-its-own"}
                      :model/Transform          transform  (transform-row instance (:fresh names))]
         (let [db-id        (:id database)
               stored-fresh #(stored-rows db-id [(:fresh names)])
               listed       #(contains? (t2/select-fn-set :name :model/Table :db_id db-id :active true)
                                        (:fresh names))]
           (give-workspace! instance own)
           (testing "premise: the warehouse has no such table, and no Table row names one"
             (is (= {:tables {}, :fields {}, :values {}} (stored-fresh))))
           (is (= :succeeded (run-transform! instance transform)))
           (let [{:keys [tables fields]} (stored-fresh)
                 table-id                (first (keys tables))]
             (testing "the run stores an inactive row for the table, marked as the output of a transform, with an
                       inactive Field for each column of the copy"
               (is (=? [{:active false, :data_authority :computed, :data_source :metabase-transform}]
                       (vals tables)))
               (is (= {"id" false, "total" false, "qty" false, "status" false, "extra" false}
                      (into {} (map (juxt (comp u/lower-case-en :name) :active)) (vals fields)))))
             (testing "the transform names that Table"
               (is (some? table-id))
               (is (= table-id (t2/select-one-fn :target_table_id :model/Transform :id (:id transform)))))
             (testing "the default worktree lists the table, with the columns, fingerprints, list values and rows of
                       the copy"
               (is (true? (listed)))
               (is (= copy (reads! database table-id))))
             (testing "a worktree with a workspace of its own does not list it, and neither does a reader of the
                       stored rows"
               (is (false? (mdb/with-worktree-scope own (listed))))
               (is (false? (mdb/with-stored-rows-scope (listed)))))
             (testing "a full sync changes neither the stored rows nor the copy"
               (let [stored-before (stored-fresh)
                     copy-before   (copy-rows db-id)]
                 (sync/sync-database! db-id)
                 (is (= stored-before (stored-fresh)))
                 (is (= copy-before (copy-rows db-id)))
                 (is (true? (listed)))
                 (is (= copy (reads! database table-id))))))))))))

(deftest ^:synchronized no-row-of-a-copy-outlives-its-remapping-test
  (mt/test-drivers (copy.tu/drivers)
    (do-with-workspace-instance!
     (fn [{:keys [database names orders] :as instance}]
       (mt/with-temp [:model/Transform transform       (transform-row instance (:orders names))
                      :model/Transform fresh-transform (transform-row instance (:fresh names))]
         (let [db-id      (:id database)
               table-id   (:id orders)
               namespace  (:namespace names)
               read       #(reads! database table-id)
               link-copy! (fn []
                            (is (= :succeeded (run-transform! instance transform)))
                            (testing "premise: the run synced and linked a copy, which the default worktree reads"
                              (is (seq (:tables (copy-rows db-id))))
                              (is (=? [{:from_table_id table-id, :to_table_id pos-int?}] (remappings db-id)))
                              (is (= copy (read)))))
               no-copy?   (fn []
                            (testing "no row of a copy is left"
                              (is (= {:tables [], :fields [], :values {}} (copy-rows db-id)))))]
           (doseq [[path delete! restore!]
                   [["the instance gets another output schema for the Database"
                     #(ws/set-instance-workspace! {db-id "wsd_another_ns"})
                     #(ws/set-instance-workspace! {db-id namespace})]
                    ["an update of the Database changes its output schema"
                     #(ws/delete-stale-table-remappings!
                       [{:previous-object database
                         :object          (assoc-in database [:settings :database-workspace-schema] "wsd_another_ns")}])
                     nil]
                    ["the workspace of the Database is removed"
                     (if (= :mysql driver/*driver*)
                       ;; the function below names the database of the Database as that of the copies, which on
                       ;; MySQL are in the database of the workspace: call what it calls, with that database
                       #(table-remapping/delete-table-remappings-into! db-id namespace "")
                       #(ws.remapping-cleanup/clear-mappings-for-iso!
                         (driver.u/lib-database db-id)
                         db-id
                         namespace))
                     nil]]]
             (testing path
               (link-copy!)
               (delete!)
               (no-copy?)
               (testing "the remapping is gone, and the default worktree reads the stored rows"
                 (is (= [] (remappings db-id)))
                 (is (= production (read))))
               (when restore!
                 (restore!))))
           (doseq [[run link-first?] {"the first run of a transform" false
                                      "a later run, whose copy an earlier run linked" true}]
             (testing (str run ", whose remapping is deleted while it syncs its copy")
               (when link-first?
                 (link-copy!))
               (let [sync-table! (mt/original-fn #'sync/sync-table!)]
                 (mt/with-dynamic-fn-redefs [sync/sync-table! (fn [table]
                                                                (u/prog1 (sync-table! table)
                                                                  (ws.table-remapping/clear-mappings-for-db! db-id)))]
                   (is (= :succeeded (run-transform! instance transform)))))
               (no-copy?)
               (is (= [] (remappings db-id)))
               (is (= production (read)))))
           (testing "a run whose remapping is deleted after it recorded the remapping and before it syncs its copy"
             (let [succeed! (mt/original-fn #'transform-run/succeed-started-run!)
                   deleted? (atom false)]
               (mt/with-dynamic-fn-redefs [transform-run/succeed-started-run!
                                           (fn [& args]
                                             (u/prog1 (apply succeed! args)
                                               ;; one arity calls the other
                                               (when (compare-and-set! deleted? false true)
                                                 (testing "premise: the run has recorded its remapping"
                                                   (is (=? [{:to_table_id nil}] (remappings db-id))))
                                                 (ws.table-remapping/clear-mappings-for-db! db-id))))]
                 (is (= :succeeded (run-transform! instance transform)))))
             (no-copy?)
             (is (= [] (remappings db-id)))
             (is (= production (read))))
           (testing "a run whose sync of its copy throws"
             (let [sync-table! (mt/original-fn #'sync/sync-table!)]
               (mt/with-dynamic-fn-redefs [sync/sync-table! (fn [table]
                                                              (sync-table! table)
                                                              (throw (ex-info "The warehouse does not answer" {})))]
                 (is (= :succeeded (run-transform! instance transform))
                     "like the sync of a target outside a workspace, the sync of a copy does not fail the run")))
             (testing "the rows that the sync wrote stay for the next sync of the copy, where no reader gets them"
               (is (=? [{:remapping_worktree_id mdb/default-worktree-id, :remapping_target_table_id nil}]
                       (:tables (copy-rows db-id))))
               (is (= [table-id] (t2/select-pks-vec :model/Table :db_id db-id :name (:orders names)))))
             (testing "the remapping stays, not linked, and the step after the start links it"
               (is (=? [{:from_table_id nil, :to_table_id nil}] (remappings db-id)))
               (ws.table-copy/sync-unlinked-copies!)
               (is (=? [{:from_table_id table-id, :to_table_id pos-int?}] (remappings db-id)))
               (is (= copy (read))))
             (ws.table-remapping/clear-mappings-for-db! db-id)
             (no-copy?))
           (testing "the Table of the target is deleted"
             (is (= :succeeded (run-transform! instance fresh-transform)))
             (let [fresh-id (t2/select-one-pk :model/Table :db_id db-id :name (:fresh names))]
               (testing "premise: the run stored a Table for its target, and synced a copy"
                 (is (some? fresh-id))
                 (is (=? [{:remapping_target_table_id fresh-id}] (:tables (copy-rows db-id)))))
               (table/delete-tables! [fresh-id])
               (no-copy?)))
           (testing "a worktree is deleted"
             (let [doomed (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch "doomed"})
                   other  (t2/select-one :model/Table :db_id db-id :name (:other names))
                   from   (ws.table-remapping/spec-for-table database other)
                   ;; the table that the runs above wrote, as the copy of another table in that worktree
                   place  (ws.transform-hooks/workspace-transform-target
                           db-id {:type :table, :schema (:schema orders), :name (:name orders)})]
               (mdb/with-worktree-scope doomed
                 (ws.table-remapping/add-mapping! db-id from (assoc from
                                                                    (copy.tu/namespace-slot driver/*driver*) namespace
                                                                    :table (:name place)))
                 (copy.tu/sync-copy! database other))
               (testing "premise: the worktree has a copy"
                 (is (=? [{:remapping_worktree_id doomed, :remapping_target_table_id (:id other)}]
                         (:tables (copy-rows db-id)))))
               (remote-sync-worktree/delete-remote-sync-worktrees! [doomed])
               (no-copy?)))))))))

(deftest ^:synchronized the-delete-of-the-table-of-a-transform-deactivates-its-copy-test
  (mt/test-drivers (copy.tu/drivers)
    (do-with-workspace-instance!
     (fn [{:keys [database names orders] :as instance}]
       (mt/with-temp [:model/RemoteSyncWorktree {own :id}  {:branch "a-workspace-of-its-own"}
                      :model/Transform          transform (transform-row instance (:orders names))]
         (let [db-id    (:id database)
               table-id (:id orders)
               active?  #(t2/select-one-fn :active :model/Table :id table-id)]
           (is (= :succeeded (run-transform! instance transform)))
           (give-workspace! instance own)
           (let [stored            (stored-rows db-id [(:orders names)])
                 remappings-before (remappings db-id)]
             (testing "premise: the default worktree lists the table, as the copy"
               (is (true? (active?)))
               (is (= copy (reads! database table-id))))
             ;; what the delete of the table of a transform does: it drops the copy in the warehouse
             (if (= :h2 driver/*driver*)
               (with-redefs [driver/drop-transform-target! (constantly nil)]
                 (transforms-base.u/delete-target-table! transform))
               (transforms-base.u/delete-target-table! transform))
             (testing "the stored rows, which describe the table of production, do not change"
               (is (= stored (stored-rows db-id [(:orders names)]))))
             (testing "the copy is inactive, and stays linked for the next run"
               (is (=? [{:active false, :remapping_target_table_id table-id}] (:tables (copy-rows db-id))))
               (is (= remappings-before (remappings db-id))))
             (testing "the default worktree, which reads the copy, does not list the table"
               (is (false? (active?))))
             (testing "a worktree with a workspace of its own and no copy of the table lists the table of production"
               (is (true? (mdb/with-worktree-scope own (active?)))))
             (testing "the next run lists it again"
               (is (= :succeeded (run-transform! instance transform)))
               (is (true? (active?)))
               (is (= (copy-after-a-later-sync) (reads! database table-id)))))))))))

(deftest ^:synchronized unlinked-copies-are-synced-after-the-start-test
  (mt/test-drivers (copy.tu/drivers)
    (do-with-workspace-instance!
     (fn [{:keys [database names orders] :as instance}]
       (mt/with-temp [:model/Transform transform (transform-row instance (:orders names))]
         (let [db-id    (:id database)
               table-id (:id orders)
               read     #(reads! database table-id)]
           (is (= :succeeded (run-transform! instance transform)))
           ;; as an instance that got its remappings before copies were synced
           (forget-copies! db-id)
           (testing "premise: the default worktree has a remapping with no linked copy"
             (is (=? [{:worktree_id 1, :from_table_id nil, :to_table_id nil}] (remappings db-id)))
             (is (= {:tables [], :fields [], :values {}} (copy-rows db-id))))
           (testing "the step syncs and links the copy"
             (ws.table-copy/sync-unlinked-copies!)
             (is (=? [{:from_table_id table-id, :to_table_id pos-int?}] (remappings db-id)))
             (is (= copy (read))))
           (testing "a second start changes nothing"
             (let [copy-before       (copy-rows db-id)
                   remappings-before (remappings db-id)]
               (ws.table-copy/sync-unlinked-copies!)
               (is (= copy-before (copy-rows db-id)))
               (is (= remappings-before (remappings db-id)))))
           (testing "a copy that the warehouse does not have is logged and skipped, and the others are synced"
             (forget-copies! db-id)
             (give-workspace! instance mdb/default-worktree-id)
             (mt/with-log-messages-for-level [messages [metabase-enterprise.workspaces.table-copy :warn]]
               (ws.table-copy/sync-unlinked-copies!)
               (is (some #(str/includes? (:message %) (:other names)) (messages))))
             (is (=? [{:from_table_name (:orders names), :from_table_id table-id, :to_table_id pos-int?}
                      {:from_table_name (:other names), :from_table_id nil, :to_table_id nil}]
                     (remappings db-id)))
             (is (= copy (read))))
           (testing "the start hands the step to another thread, and does not wait for a warehouse"
             (forget-copies! db-id)
             (let [submitted (atom [])]
               (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task]
                                                                     (swap! submitted conj task)
                                                                     nil)]
                 ;; what the start of the instance calls
                 (startup/def-startup-logic! :metabase-enterprise.workspaces.table-copy/SyncUnlinkedCopies))
               (is (= 1 (count @submitted)))
               (is (=? [{:from_table_name (:orders names), :to_table_id nil} {}] (remappings db-id))
                   "nothing is synced on the thread of the start")
               ((first @submitted))
               (is (=? [{:from_table_name (:orders names), :to_table_id pos-int?} {}] (remappings db-id)))))))))))

(deftest ^:synchronized an-interrupt-stops-the-sync-of-unlinked-copies-test
  (mt/test-drivers (copy.tu/drivers)
    (do-with-workspace-instance!
     (fn [{:keys [database names] :as instance}]
       (mt/with-temp [:model/Transform transform       (transform-row instance (:orders names))
                      :model/Transform fresh-transform (transform-row instance (:fresh names))]
         (let [db-id       (:id database)
               linked      (fn [] (mapv (comp some? :to_table_id) (remappings db-id)))
               sync-table! (mt/original-fn #'sync/sync-table!)
               started     (atom [])
               syncing     (promise)
               ended       (promise)]
           (is (= :succeeded (run-transform! instance transform)))
           (is (= :succeeded (run-transform! instance fresh-transform)))
           (forget-copies! db-id)
           (testing "premise: the default worktree has two remappings with no linked copy"
             (is (= [false false] (linked))))
           (mt/with-dynamic-fn-redefs [sync/sync-table! (fn [table]
                                                          (when (= 1 (count (swap! started conj (:id table))))
                                                            (deliver syncing true)
                                                            ;; a warehouse that does not answer
                                                            (deref (promise) 60000 nil))
                                                          (sync-table! table))]
             (let [step (future
                          (try
                            (ws.table-copy/sync-unlinked-copies!)
                            (finally
                              (deliver ended true))))]
               (testing "premise: the step syncs the first copy"
                 (is (true? (deref syncing 60000 false))))
               ;; what the timeout of quick tasks does to the thread of a task
               (future-cancel step)
               (testing "premise: the thread of the step ends"
                 (is (true? (deref ended 120000 false))))))
           (testing "a step whose thread is interrupted while it syncs a copy syncs no other copy"
             (is (= 1 (count @started)))
             (is (= [false false] (linked))))
           (testing "control: a step that is not interrupted links both"
             (ws.table-copy/sync-unlinked-copies!)
             (is (= [true true] (linked))))))))))

(deftest ^:synchronized the-metadata-copy-sends-the-stored-columns-test
  (mt/test-drivers (copy.tu/drivers)
    (do-with-workspace-instance!
     (fn [{:keys [database names orders] :as instance}]
       (mt/with-temp [:model/Transform transform (transform-row instance (:orders names))]
         (let [sent (fn []
                      (into {}
                            (for [{:keys [tables]} (:batches (mt/user-http-request
                                                              :crowberto :post 200 "warehouse/metadata/changes"
                                                              {:database             (:name database)
                                                               :engine               (name driver/*driver*)
                                                               :receiver_database_id 1
                                                               :format_versions      [wire/format-version]}))
                                  table            tables
                                  :when            (= (:orders names) (:name table))
                                  field            (:fields table)]
                              [(mapv u/lower-case-en (:path field)) (:base_type field)])))
               before (sent)]
           (testing "premise: the columns of the table of the warehouse are sent"
             (is (= #{["id"] ["total"] ["qty"] ["status"] ["gone"]} (set (keys before)))))
           (is (= :succeeded (run-transform! instance transform)))
           (testing "premise: the default worktree reads the copy"
             (is (= copy (reads! database (:id orders)))))
           (testing "after a run, and after a full sync, the columns of the table of the warehouse are sent"
             (is (= before (sent)))
             (sync/sync-database! (:id database))
             (is (= before (sent))))))))))

(deftest ^:synchronized an-edit-of-a-copied-field-is-kept-test
  (mt/test-drivers (copy.tu/drivers)
    (do-with-workspace-instance!
     (fn [{:keys [database names orders] :as instance}]
       (mt/with-temp [:model/Transform transform (transform-row instance (:orders names))]
         (is (= :succeeded (run-transform! instance transform)))
         (let [fields  (copy.tu/fields (:id orders))
               edits   {"status" "type/Category", "total" "type/Title", "extra" "type/Quantity"}
               edited  (fn []
                         (into {}
                               (for [column (keys edits)]
                                 [column ((juxt :display_name :semantic_type)
                                          (mt/user-http-request :crowberto :get 200
                                                                (str "field/" (:id (get fields column)))))])))
               expected (into {} (for [[column semantic-type] edits]
                                   [column [(str "Edited " column) semantic-type]]))]
           (testing "premise: the default worktree reads the copy"
             (is (= copy (reads! database (:id orders)))))
           (doseq [[column semantic-type] edits]
             (mt/user-http-request :crowberto :put 200 (str "field/" (:id (get fields column)))
                                   {:display_name (str "Edited " column), :semantic_type semantic-type}))
           (testing "the name and the semantic type that a user gives a Field of a copied table are read back: a
                     column of both tables, a column whose type the copy changed, and a column that only the copy has"
             (is (= expected (edited))))
           (testing "also after the next run, and after a full sync"
             (is (= :succeeded (run-transform! instance transform)))
             (is (= expected (edited)))
             (sync/sync-database! (:id database))
             (is (= expected (edited))))))))))
