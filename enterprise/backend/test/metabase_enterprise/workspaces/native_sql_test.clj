(ns metabase-enterprise.workspaces.native-sql-test
  "Which table native SQL reads in a workspace, with each way the SQL can name it, on real warehouses."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.query-processor :as qp]
   [metabase.sync.sync-metadata.default-schema :as sync-default-schema]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- warehouses
  "The connection details to test for the current driver, each with the namespace that a name without one resolves to."
  []
  (case driver/*driver*
    :h2       [{:details {:db (str "mem:" (random-uuid) ";DB_CLOSE_DELAY=-1")} :default "PUBLIC"}]
    :postgres [{:details (:details (mt/db)) :default "public"}]
    ;; the connection uses only `:dbname`
    :clickhouse (let [{:keys [db] :as details} (:details (mt/db))]
                  [{:details (-> details (dissoc :db) (assoc :dbname db)) :default db}])
    ;; the admin form stores the name of a MySQL database as `:dbname`
    :mysql    (let [{:keys [db] :as details} (:details (mt/db))]
                [{:details details :default db}
                 {:details (-> details (dissoc :db) (assoc :dbname db)) :default db}])))

(defn- quoted [& parts]
  (apply sql.u/quote-name driver/*driver* :table parts))

(defn- do-with-namesakes!
  "Call `f` with a Database and the names `{:default :other :copy}` of three warehouse namespaces and `:table` of the
  table. The table holds 1 in the default namespace and 2 in the other one. The copy of the default one holds 3."
  [{:keys [details default]} f]
  (let [suffix   (u/lower-case-en (mt/random-name))
        table    (str "kpi_" suffix)
        other    (str "other_" suffix)
        copy     (str "ws_" suffix)
        spec     (if (= :h2 driver/*driver*)
                   ;; Metabase's own spec opens no H2 database that does not exist yet
                   {:classname "org.h2.Driver" :subprotocol "h2" :subname (:db details)}
                   (sql-jdbc.conn/connection-details->spec driver/*driver* details))
        execute! (fn [& sql] (jdbc/execute! spec [(apply str sql)]))
        schema   (if (= :clickhouse driver/*driver*) "DATABASE " "SCHEMA ")
        columns  (str " (v INTEGER)" (when (= :clickhouse driver/*driver*) " ENGINE = MergeTree ORDER BY tuple()"))]
    (try
      (execute! "CREATE " schema (quoted other))
      (execute! "CREATE " schema (quoted copy))
      (doseq [[table-schema value] [[default 1] [other 2]]]
        (execute! "CREATE TABLE " (quoted table-schema table) columns)
        (execute! "INSERT INTO " (quoted table-schema table) " VALUES (" value ")"))
      (mt/with-temp [:model/Database {db-id :id :as database} {:engine driver/*driver* :details details}]
        (sync-default-schema/sync-default-schema! (driver.u/lib-database db-id))
        (workspaces.tu/with-workspace-db! db-id copy
          (fn []
            (let [copied (ws.table-remapping/add-transform-target-mapping!
                          db-id {:type :table :schema (when-not (= :mysql driver/*driver*) default) :name table})]
              (execute! "CREATE TABLE " (quoted copy (:name copied)) columns)
              (execute! "INSERT INTO " (quoted copy (:name copied)) " VALUES (3)")
              (f database {:default default :other other :copy copy :table table})))))
      (finally
        (doseq [sql (if (= :h2 driver/*driver*)
                      [["SHUTDOWN"]]
                      (let [cascade (when-not (#{:mysql :clickhouse} driver/*driver*) " CASCADE")]
                        [["DROP TABLE IF EXISTS " (quoted default table)]
                         ["DROP " schema "IF EXISTS " (quoted other) cascade]
                         ["DROP " schema "IF EXISTS " (quoted copy) cascade]]))]
          ;; one that fails must neither stop the others nor hide the failure of the test
          (u/ignore-exceptions (apply execute! sql)))))))

(defn- native-value
  "The one value that `sql`, run as a native query on `database`, returns."
  [database sql]
  (mt/with-current-user (mt/user->id :crowberto)
    (-> (lib-be/application-database-metadata-provider (:id database))
        (lib/native-query sql)
        qp/process-query
        mt/rows
        ffirst)))

(defn- test-native-sql-reads-the-copy!
  "Test on the current driver that native SQL reads the copy of a table, however it names the table."
  []
  (mt/with-premium-features #{:workspaces}
    (binding [driver.settings/*allow-testing-h2-connections* true]
      (doseq [warehouse (warehouses)]
        (testing (str "details with " (filterv (:details warehouse) [:db :dbname]))
          (do-with-namesakes!
           warehouse
           (fn [database {:keys [default other table]}]
             (let [value #(native-value database (apply str %&))]
               (testing "with its namespace"
                 (is (= 3 (value "SELECT v FROM " (quoted default table)))))
               (testing "without its namespace"
                 (is (= 3 (value "SELECT v FROM " (quoted table))))
                 (is (= 3 (value "SELECT " (quoted table) ".v FROM " (quoted table)))))
               (testing "as an unquoted name"
                 ;; H2 folds the name to upper case, where no table has it
                 (when-not (= :h2 driver/*driver*)
                   (is (= 3 (value "SELECT v FROM " table)))))
               (testing "a CTE of that name is not the table"
                 ;; H2 itself reads the table there
                 (when-not (= :h2 driver/*driver*)
                   (is (= 4 (value "WITH " (quoted table) " AS (SELECT 4 AS v) SELECT v FROM " (quoted table))))))
               (testing "the table of that name in another namespace is not replaced"
                 (is (= 2 (value "SELECT v FROM " (quoted other table))))
                 (is (= 2 (value "SELECT " (quoted table) ".v FROM " (quoted other table)))))
               (testing "a column qualifier means the table of its own query"
                 (is (= 3 (value "SELECT " (quoted table) ".v FROM " (quoted table)
                                 " WHERE EXISTS (SELECT 1 FROM " (quoted other table)
                                 " WHERE " (quoted table) ".v = 2)")))
                 (is (= 3 (value "SELECT (SELECT MAX(" (quoted table) ".v) FROM " (quoted table) ")"
                                 " FROM " (quoted other table))))
                 (is (== 6 (value "SELECT SUM(u.v) FROM ("
                                  "SELECT " (quoted table) ".v FROM " (quoted table) " UNION ALL "
                                  "SELECT " (quoted table) ".v FROM " (quoted default table) ") u"))))))))))))

(deftest ^:synchronized native-sql-reads-the-copy-however-it-names-the-table-test
  (mt/test-drivers #{:h2 :postgres :mysql}
    (test-native-sql-reads-the-copy!)))

;; Only the job of the ClickHouse driver runs ClickHouse, and it runs only the tests with this tag.
(deftest ^:mb/driver-tests ^:synchronized native-sql-reads-the-copy-on-clickhouse-test
  (mt/test-drivers #{:clickhouse}
    (test-native-sql-reads-the-copy!)))

(deftest ^:synchronized native-sql-without-a-schema-is-refused-when-it-may-name-a-copied-table-test
  (mt/test-drivers #{:h2 :postgres}
    (mt/with-premium-features #{:workspaces}
      (binding [driver.settings/*allow-testing-h2-connections* true]
        (doseq [warehouse (warehouses)]
          (do-with-namesakes!
           warehouse
           (fn [database {:keys [default other table]}]
             (ws.table-remapping/clear-mappings-for-db! (:id database))
             (ws.table-remapping/add-transform-target-mapping! (:id database) {:type :table :schema other :name table})
             (let [sql (str "SELECT v FROM " (quoted table))]
               (testing "the table of the other schema is copied, and Metabase knows none in the default schema"
                 (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                       (re-pattern (str "without its schema.*" (Pattern/quote (str other "." table))))
                                       (native-value database sql))))
               (testing "the table of the default schema is known, so the SQL names that one"
                 (mt/with-temp [:model/Table _ {:db_id (:id database) :schema default :name table :active true}]
                   (is (= 1 (native-value database sql)))))
               (testing "the default schema is not known"
                 (t2/update! :model/Database :id (:id database) {:default_schema nil})
                 (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema" (native-value database sql))))
               (testing "other names, with or without a schema, still run"
                 (is (= 5 (native-value database "SELECT 5 AS v")))
                 (is (= 1 (native-value database (str "SELECT v FROM " (quoted default table))))))))))))))

(deftest ^:mb/driver-tests ^:synchronized native-sql-without-a-schema-runs-on-clickhouse-test
  (mt/test-drivers #{:clickhouse}
    (mt/with-premium-features #{:workspaces}
      (doseq [warehouse (warehouses)]
        (do-with-namesakes!
         warehouse
         (fn [database {:keys [other table]}]
           (ws.table-remapping/clear-mappings-for-db! (:id database))
           (ws.table-remapping/add-transform-target-mapping! (:id database) {:type :table :schema other :name table})
           (let [sql (str "SELECT v FROM " (quoted table))]
             (testing "only the table of the other schema is copied, and Metabase knows none in the default schema"
               (is (= 1 (native-value database sql))))
             (testing "the default schema is not known"
               (t2/update! :model/Database :id (:id database) {:default_schema nil})
               (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema"
                                     (native-value database sql)))))))))))

(deftest ^:synchronized native-sql-does-not-read-the-copy-of-a-table-whose-name-differs-in-case-test
  (mt/test-drivers #{:postgres}
    (mt/with-premium-features #{:workspaces}
      (doseq [warehouse (warehouses)]
        (do-with-namesakes!
         warehouse
         (fn [database {:keys [default table]}]
           (ws.table-remapping/clear-mappings-for-db! (:id database))
           (ws.table-remapping/add-transform-target-mapping!
            (:id database) {:type :table :schema default :name (u/upper-case-en table)})
           (doseq [written [table (u/upper-case-en table) (str default "." table) (quoted default table)]]
             (testing written
               (is (= 1 (native-value database (str "SELECT v FROM " written))))))))))))
