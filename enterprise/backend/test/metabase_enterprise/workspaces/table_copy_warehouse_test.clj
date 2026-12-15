(ns ^:mb/driver-tests metabase-enterprise.workspaces.table-copy-warehouse-test
  "The sync of the copy of a table in a workspace on the warehouse of each SQL driver with workspaces, and on H2. The
  copy is where the driver puts the tables of a workspace: in another schema, or in another database of the warehouse.
  Its TableRemapping alone says where: the Table of the copy has the schema and the name of its table."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.table-copy :as ws.table-copy]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.query-processor :as qp]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copies-read]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces}
      (thunk))))

(defn- drivers
  "The drivers under test: the SQL drivers with workspaces, whose warehouse takes the statements below, and H2, whose
  remappings the tests of copies write themselves."
  []
  (conj (into #{} (filter #(isa? driver/hierarchy % :sql-jdbc)) (mt/normal-drivers-with-feature :workspace))
        :h2))

(defn- namespace-slot
  "The level of a TableRemapping that names the namespace of a workspace on `driver`: the last level that its
  identifiers have, a database on MySQL and a schema on PostgreSQL."
  [driver]
  (last (driver/qualified-name-components driver)))

(defn- namespace-kind
  "What the namespace of a workspace is in the DDL of `driver`."
  [driver]
  (if (#{:mysql :clickhouse} driver) "DATABASE" "SCHEMA"))

(defn- names
  "The names of the warehouse objects of one run on `driver`, in the case that the warehouse gives an unquoted name:
  the tables `:orders` and `:people` in `:home`, the namespace of the test data, the `:namespace` of the workspace,
  and in it `:copy`, the copy of orders, and `:people-copy`, the copy of people."
  [driver]
  (let [suffix (u/lower-case-en (mt/random-name))
        fold   (if (= :h2 driver) u/upper-case-en identity)]
    ;; the schema of a table of the test data, and the database on a driver whose tables have no schema
    {:home        (or (t2/select-one-fn :schema :model/Table :id (mt/id :orders))
                      (:db (:details (mt/db))))
     :orders      (fold (str "wsc_orders_" suffix))
     :people      (fold (str "wsc_people_" suffix))
     :namespace   (fold (str "wsc_ns_" suffix))
     :copy        (fold (str "wsc_copy_" suffix))
     :people-copy (fold (str "wsc_pcopy_" suffix))}))

(defn- create-statements
  "The statements that make, on `driver`, as `:home` a table of orders and a table of people; as `:copy`, in the
  namespace of a workspace, a copy of orders that has a column more (`extra`), a column less (`gone`), other rows, and
  a foreign key to a table that has no copy; and as `:people-copy`, in that namespace, a copy of people with one other
  row."
  [driver {:keys [home orders people namespace copy people-copy]}]
  (let [table   #(apply sql.u/quote-name driver :table %&)
        orders  (table home orders)
        people  (table home people)
        space   (table namespace)
        copy    (table namespace copy)
        pcopy   (table namespace people-copy)
        tail    (if (= :clickhouse driver) " ENGINE = MergeTree() ORDER BY id" "")
        ;; a constraint of the table: MySQL ignores one that is written on the column
        fk      (if (driver/database-supports? driver :metadata/key-constraints nil)
                  (str ", FOREIGN KEY (person_id) REFERENCES " people " (id)")
                  "")
        values  (fn [rows]
                  (transduce (comp (map (fn [row] (str "(" (transduce (interpose ", ") str row) ")")))
                                   (interpose ", "))
                             str rows))]
    {:home [(str "CREATE TABLE " people " (id INT PRIMARY KEY, city VARCHAR(20))" tail)
            (str "INSERT INTO " people " VALUES (1, 'Oslo'), (2, 'Rome')")
            (str "CREATE TABLE " orders
                 " (id INT PRIMARY KEY, total INT, status VARCHAR(20), gone VARCHAR(20), person_id INT" fk ")" tail)
            (str "INSERT INTO " orders " VALUES "
                 (values (for [i (range 1 11)]
                           [i i (if (odd? i) "'prod-a'" "'prod-b'") "'g'" 1])))]
     :copy [(str "CREATE " (namespace-kind driver) " " space)
            (str "CREATE TABLE " copy
                 " (id INT PRIMARY KEY, total INT, status VARCHAR(20), extra INT, person_id INT" fk ")" tail)
            (str "INSERT INTO " copy " VALUES "
                 (values (for [i (range 1 6)]
                           [i (+ 1000 i) (str "'copy-" (nth "abc" (mod i 3)) "'") 7 2])))]
     :people-copy [(str "CREATE TABLE " pcopy " (id INT PRIMARY KEY, city VARCHAR(20))" tail)
                   (str "INSERT INTO " pcopy " VALUES (3, 'Lima')")]}))

(defn- drop-statements
  "The statements that drop what [[create-statements]] made."
  [driver {:keys [home orders people namespace copy people-copy]}]
  (let [table #(apply sql.u/quote-name driver :table %&)]
    [(str "DROP TABLE " (table namespace people-copy))
     (str "DROP TABLE " (table namespace copy))
     (str "DROP " (namespace-kind driver) " " (table namespace))
     (str "DROP TABLE " (table home orders))
     (str "DROP TABLE " (table home people))]))

(defn- do-with-warehouse!
  "Call `f` with a Database of the warehouse of the driver under test in which the `:home` [[create-statements]] ran,
  their [[names]], and a function that writes a copy, as a run does: with no argument the `:copy` of
  [[create-statements]], which makes the namespace of the workspace, or the statements of the key that it gets. The
  Database is a row of its own, so that its Tables are no Tables of the test data. No remapping is linked when `f`
  starts."
  [f]
  (let [driver     driver/*driver*
        names      (names driver)
        statements (create-statements driver names)]
    (if (= :h2 driver)
      (copy.tu/do-with-warehouse!
       (:home statements)
       (fn [database]
         (f database names (fn write-copy!
                             ([] (write-copy! :copy))
                             ([k] (apply copy.tu/exec! (:details database) (get statements k)))))))
      (let [details (:details (mt/db))
            spec    (sql-jdbc.conn/connection-details->spec driver details)
            exec!   (fn [statements]
                      (doseq [statement statements]
                        (jdbc/execute! spec [statement] {:transaction? false})))]
        (try
          (exec! (:home statements))
          (with-copies-read
            (mt/with-temp [:model/Database database {:engine driver :details details}]
              (try
                ;; the tables of these tests do not have the names of tables of the test data
                (ws.tu/with-redshift-describe-filter-disabled
                  (fn []
                    (f database names (fn write-copy!
                                        ([] (write-copy! :copy))
                                        ([k] (exec! (get statements k)))))))
                (finally
                  (sql-jdbc.conn/invalidate-pool-for-db! (:id database))))))
          (finally
            (doseq [statement (drop-statements driver names)]
              (u/ignore-exceptions (exec! [statement])))))))))

(defn- fields
  "The top-level Fields of the Table with `table-id` by name in lower case, as this thread reads them."
  [table-id]
  (t2/select-fn->fn (comp u/lower-case-en :name) identity :model/Field :table_id table-id :parent_id nil))

(defn- value-range [field]
  ((juxt :min :max) (get-in field [:fingerprint :type :type/Number])))

(defn- list-values!
  "The values that a filter on the Field with `field-id` lists for this thread."
  [field-id]
  (mt/with-current-user (mt/user->id :crowberto)
    (let [field (t2/select-one :model/Field :id field-id)]
      (->> (get (params.field-values/get-or-create-field-values-by-field-id! [field]) field-id)
           :values
           (mapv #(cond-> % (sequential? %) first))))))

(defn- totals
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

(defn- row-count
  "The number of rows of the Table with `table-id`, as a query of this thread returns it."
  [database table-id]
  (let [mp (lib-be/application-database-metadata-provider (:id database))]
    (->> (-> (lib/query mp (lib.metadata/table mp table-id))
             (lib/aggregate (lib/count)))
         qp/process-query
         mt/rows
         ffirst
         long)))

(defn- sync-copy!
  "What a run in the worktree of this thread does after it wrote the copy of `table`, a Table of `database`."
  [database table]
  (ws.table-copy/sync-copy! (lib.metadata/database (lib-be/application-database-metadata-provider (:id database)))
                            (select-keys table [:schema :name])
                            (fn [link!]
                              (link!)
                              true)))

(deftest ^:synchronized a-copy-in-the-namespace-of-a-workspace-test
  (mt/test-drivers (drivers)
    (do-with-warehouse!
     (fn [database {:keys [orders people namespace copy]} write-copy!]
       (mt/with-temp [:model/RemoteSyncWorktree {w :id}     {:branch "copies"}
                      :model/RemoteSyncWorktree {other :id} {:branch "no-copies"}]
         (sync/sync-database! (:id database))
         (let [driver        driver/*driver*
               db-id         (:id database)
               table         (t2/select-one :model/Table :db_id db-id :name orders)
               table-id      (:id table)
               in-w          (fn [f] (mdb/with-worktree-scope w (f)))
               in-other      (fn [f] (mdb/with-worktree-scope other (f)))
               stored        (fn [f] (mdb/with-stored-rows-scope (f)))
               active        #(update-vals (fields table-id) :active)
               ids           #(update-vals (fields table-id) :id)
               ids-before    (ids)
               status-id     (get ids-before "status")
               total-id      (get ids-before "total")
               table-count   (t2/count :model/Table :db_id db-id)
               fk-target     #(:fk_target_field_id (get (fields table-id) "person_id"))
               fk-before     (fk-target)
               from-spec     (ws.table-remapping/spec-for-table database table)
               to-spec       (assoc from-spec (namespace-slot driver) namespace :table copy)
               raw-tables    (fn []
                               (mdb/with-all-worktrees-scope
                                 (t2/select-fn-set (juxt :schema :name :remapping_worktree_id :remapping_target_table_id)
                                                   (t2/table-name :model/Table)
                                                   :db_id db-id
                                                   {:where [:or
                                                            [:in :name [orders copy]]
                                                            [:= :schema namespace]
                                                            [:not= :remapping_worktree_id nil]]})))]
           (t2/update! :model/Field :id status-id {:has_field_values :list})
           (testing "premise: before the copy, each worktree reads the table of the warehouse"
             (is (= {"id" true, "total" true, "status" true, "gone" true, "person_id" true}
                    (active)
                    (in-w active)))
             (is (= [10 1 10] (totals database table-id total-id) (in-w #(totals database table-id total-id))))
             (is (= ["prod-a" "prod-b"] (list-values! status-id)))
             (is (= #{[(:schema table) orders nil nil]} (raw-tables)))
             (when (driver/database-supports? driver :metadata/key-constraints nil)
               (is (= (t2/select-one-pk :model/Field
                                        :table_id (t2/select-one-pk :model/Table :db_id db-id :name people)
                                        :name     (:name (get (fields table-id) "id")))
                      fk-before))))
           ;; as a run in a workspace: the remapping, then the copy, which no sync has listed
           (in-w #(ws.table-remapping/add-mapping! db-id from-spec to-spec))
           (write-copy!)
           (testing "premise: the copy is in another namespace of the warehouse than the table, which only the
                     remapping of the worktree names"
             (is (not= (get from-spec (namespace-slot driver)) namespace))
             (is (=? [{:worktree_id w, :to_table_name copy, :from_table_name orders}]
                     (mdb/with-all-worktrees-scope
                       (t2/select (t2/table-name :model/TableRemapping) :database_id db-id)))))
           (testing "a run in the worktree syncs and links the copy, and returns the Table of the table"
             (is (= table-id
                    (:id (in-w #(ws.table-copy/sync-copy! (lib.metadata/database
                                                           (lib-be/application-database-metadata-provider db-id))
                                                          (select-keys table [:schema :name])
                                                          (fn [link!]
                                                            (link!)
                                                            true)))))))
           (testing "the worktree reads the columns of the copy under the ids of the Table and of its Fields"
             (is (= {"id" true, "total" true, "status" true, "gone" false, "person_id" true, "extra" true}
                    (in-w active)))
             (is (= ids-before (select-keys (in-w ids) (keys ids-before))))
             (is (= [table-id] (in-w #(t2/select-pks-vec :model/Table :db_id db-id :name orders)))))
           (testing "the default worktree, and a worktree with no workspace, read the stored rows, with an inactive
                     Field for the column that only the copy has"
             (doseq [in [#(%) in-other stored]]
               (is (= {"id" true, "total" true, "status" true, "gone" true, "person_id" true, "extra" false}
                      (in active)))
               (is (= (in-w ids) (in ids)))))
           (testing "the fingerprint of a Field is of the rows of the copy in the worktree, and of the table elsewhere"
             (is (= [1001.0 1005.0] (value-range (get (in-w #(fields table-id)) "total"))))
             (is (= [7.0 7.0] (value-range (get (in-w #(fields table-id)) "extra"))))
             (is (= [1.0 10.0] (value-range (get (fields table-id) "total"))))
             (is (nil? (:fingerprint (get (fields table-id) "extra")))))
           (testing "a query on the table returns the rows of the copy in the worktree, and of the table elsewhere"
             (is (= [5 1001 1005] (in-w #(totals database table-id total-id))))
             (is (= [5 7 7] (in-w #(totals database table-id (get (ids) "extra")))))
             (is (= [10 1 10] (totals database table-id total-id)))
             (is (= [10 1 10] (in-other #(totals database table-id total-id)))))
           (testing "the list of values of a Field is of the rows of the copy in the worktree, and of the table
                     elsewhere"
             (is (= ["copy-a" "copy-b" "copy-c"] (in-w #(list-values! status-id))))
             (is (= ["prod-a" "prod-b"] (list-values! status-id)))
             (is (= ["prod-a" "prod-b"] (in-other #(list-values! status-id)))))
           (testing "no reader lists the copy as a Table of its own"
             (doseq [in [#(%) in-w in-other stored]]
               (is (= table-count (in #(t2/count :model/Table :db_id db-id))))
               (is (= [table-id] (in #(t2/select-pks-vec :model/Table :db_id db-id :name orders))))
               (is (empty? (in #(t2/select-pks-vec :model/Table :db_id db-id :name copy))))))
           (testing "the row of the copy has the schema and the name of the table, and names the worktree and the
                     Table; no row names the place of the copy in the warehouse"
             (is (= #{[(:schema table) orders nil nil]
                      [(:schema table) orders w table-id]}
                    (raw-tables))))
           (let [copy-fields (mdb/with-copy-rows-scope w
                               (fields (t2/select-one-pk :model/Table :db_id db-id :name orders)))]
             (testing "the Fields of the copy have its columns, and the fingerprints and list values of its rows"
               (is (= {"id" true, "total" true, "status" true, "gone" false, "person_id" true, "extra" true}
                      (update-vals copy-fields :active)))
               (is (= [1001.0 1005.0] (value-range (get copy-fields "total"))))
               (is (= ["copy-a" "copy-b" "copy-c"]
                      (t2/select-one-fn :values :model/FieldValues
                                        :field_id (:id (get copy-fields "status")) :type :full)))
               (is (= ["prod-a" "prod-b"]
                      (t2/select-one-fn :values :model/FieldValues :field_id status-id :type :full))))
             (when (driver/database-supports? driver :metadata/key-constraints nil)
               (testing "a foreign key of the copy to a table that has no copy in the worktree: the Field of the copy
                         has no target, since the scope of the copies has no row of that table, and the worktree
                         reads the target that the stored Field of the table has"
                 (is (nil? (:fk_target_field_id (get copy-fields "person_id"))))
                 (is (= fk-before (fk-target)))
                 (is (= fk-before (in-w fk-target))))))))))))

(deftest ^:synchronized a-worktree-reads-through-one-workspace-test
  (mt/test-drivers (drivers)
    (do-with-warehouse!
     (fn [database {:keys [orders people namespace copy people-copy]} write-copy!]
       (mt/with-temp [:model/RemoteSyncWorktree {none :id}  {:branch "no-remapping"}
                      :model/RemoteSyncWorktree {same :id}  {:branch "a-copy-of-another-table"}
                      :model/RemoteSyncWorktree {other :id} {:branch "a-remapping-in-another-database"}
                      ;; a second Database of the same warehouse, in which `other` has its only remapping
                      :model/Database           other-db    {:engine  driver/*driver*
                                                             :details (:details database)}]
         (sync/sync-database! (:id database))
         (let [driver      driver/*driver*
               db-id       (:id database)
               table       (t2/select-one :model/Table :db_id db-id :name orders)
               table-id    (:id table)
               people-tbl  (t2/select-one :model/Table :db_id db-id :name people)
               status-id   (:id (get (fields table-id) "status"))
               total-id    (:id (get (fields table-id) "total"))
               in          (fn [worktree-id] (fn [f] (mdb/with-worktree-scope worktree-id (f))))
               to-spec     (fn [of-table copy-name]
                             (assoc (ws.table-remapping/spec-for-table database of-table)
                                    (namespace-slot driver) namespace
                                    :table copy-name))
               ;; what a reader of orders gets: the active columns, the fingerprint of `total`, the list of
               ;; `status`, and the count, least and greatest `total` of a query
               reads       (fn []
                             {:active (update-vals (fields table-id) :active)
                              :range  (value-range (get (fields table-id) "total"))
                              :list   (list-values! status-id)
                              :query  (totals database table-id total-id)})
               of-table    {:active {"id" true, "total" true, "status" true, "gone" true, "person_id" true,
                                     "extra" false}
                            :range  [1.0 10.0]
                            :list   ["prod-a" "prod-b"]
                            :query  [10 1 10]}
               of-copy     {:active {"id" true, "total" true, "status" true, "gone" false, "person_id" true,
                                     "extra" true}
                            :range  [1001.0 1005.0]
                            :list   ["copy-a" "copy-b" "copy-c"]
                            :query  [5 1001 1005]}]
           (t2/update! :model/Field :id status-id {:has_field_values :list})
           (testing "premise: before a copy, a reader gets the table of the warehouse"
             (is (= (assoc-in of-table [:active "extra"] nil)
                    (assoc-in (reads) [:active "extra"] nil)))
             (is (= 2 (row-count database (:id people-tbl)))))
           ;; the default worktree runs in its workspace: the remapping, the copy of orders, its sync and link
           (ws.table-remapping/add-mapping! db-id
                                            (ws.table-remapping/spec-for-table database table)
                                            (to-spec table copy))
           (write-copy!)
           (is (= table-id (:id (sync-copy! database table))))
           ;; `same` has a workspace of its own, with a copy of another table of the Database
           ((in same) #(ws.table-remapping/add-mapping! db-id
                                                        (ws.table-remapping/spec-for-table database people-tbl)
                                                        (to-spec people-tbl people-copy)))
           (write-copy! :people-copy)
           (is (= (:id people-tbl) (:id ((in same) #(sync-copy! database people-tbl)))))
           ;; `other` has a workspace of its own, with a remapping in another Database only
           ((in other) #(ws.table-remapping/add-mapping! (:id other-db)
                                                         (ws.table-remapping/spec-for-table database table)
                                                         (to-spec table copy)))
           (testing "premise: each worktree has the remappings that it made, and no other"
             (is (= #{[mdb/default-worktree-id db-id orders] [same db-id people] [other (:id other-db) orders]}
                    (mdb/with-all-worktrees-scope
                      (t2/select-fn-set (juxt :worktree_id :database_id :from_table_name)
                                        (t2/table-name :model/TableRemapping)
                                        :database_id [:in [db-id (:id other-db)]])))))
           (testing "the default worktree reads its copy of orders"
             (is (= of-copy (reads))))
           (testing "a worktree with no remapping reads the table of the warehouse"
             (is (= of-table ((in none) reads))))
           (testing "premise: the worktree with a copy of people reads that copy, and no other worktree does"
             (is (= 1 ((in same) #(row-count database (:id people-tbl)))))
             (is (= [2 2 2] [(row-count database (:id people-tbl))
                             ((in none) #(row-count database (:id people-tbl)))
                             ((in other) #(row-count database (:id people-tbl)))])))
           (testing "a worktree with remappings of its own reads the table of the warehouse where it has no copy, and
                     never the copy of the default worktree:"
             (testing "with a copy of another table of the Database"
               (is (= of-table ((in same) reads))))
             (testing "with a remapping in another Database only"
               (is (= of-table ((in other) reads)))))
           (testing "and the default worktree still reads its own copy"
             (is (= of-copy (reads))))))))))
