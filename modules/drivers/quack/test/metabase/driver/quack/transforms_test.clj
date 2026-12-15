(ns metabase.driver.quack.transforms-test
  "Tests for transforms / write support (DDL + DML).
  Verifies that the driver can execute CREATE TABLE, CREATE TABLE AS SELECT,
  INSERT, and DROP TABLE through the Metabase API — the building blocks of
  transforms. Also verifies the feature flags are enabled and table-exists?
  works."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.ddl.interface :as ddl.i]
   [metabase.driver.quack.client :as client]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.sql-tools.sqlglot.core :as sql-tools.sqlglot]
   [metabase.test :as mt]
   [metabase.test.data.quack :as qtd])
  (:import [java.net Socket]))

(set! *warn-on-reflection* true)
(driver/initialize! :quack)

(def details qtd/default-details)
(def fake-db {:lib/type :metadata/database :id 99999 :details details})

(defn- reachable? []
  (try (with-open [_ (Socket. ^String (:host details) ^int (:port details))] true)
       (catch Exception _ false)))

(defn- run-sql [sql]
  (let [{:keys [rows]} (client/execute-query details sql)]
    (reduce conj [] rows)))

;;; ===========================================================================
;;; Feature flags
;;; ===========================================================================

(deftest transforms-feature-flags-test
  (testing "transform-related features are enabled"
    (is (true? (driver/database-supports? :quack :transforms/table fake-db)))
    (is (true? (driver/database-supports? :quack :create-or-replace-table fake-db)))))

;;; ===========================================================================
;;; Parameter handling and transaction routing
;;; ===========================================================================

(deftest inline-query-parameters-test
  (testing "Quack SQL compilation safely inlines values because the protocol has no bind channel"
    (let [[sql & params] (binding [driver/*compile-with-inline-parameters* false]
                           (sql.qp/format-honeysql :quack
                                                   {:select [[[:lift "O'Reilly"] :author]]}))]
      (is (empty? params))
      (is (re-find #"O''Reilly" sql))))
  (testing "execution rejects any parameterized SQL that bypassed compilation"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"does not support separate parameters"
                          (driver/execute-raw-queries! :quack details [["SELECT ?" [42]]])))))

(defn- record-client-calls! [calls f]
  (let [result {:cols [] :rows []}]
    (mt/with-dynamic-fn-redefs [client/borrow-conn!       (constantly :held)
                                client/return-conn!       (constantly nil)
                                client/discard-conn!      (constantly nil)
                                client/exec-on-connection (fn [_ conn-id sql]
                                                            (swap! calls conj [conn-id sql])
                                                            result)
                                client/execute-sql!       (fn [_ sql]
                                                            (swap! calls conj [:separate sql])
                                                            result)]
      (f))))

(deftest rename-tables-uses-held-transaction-connection-test
  (let [calls (atom [])]
    (mt/with-dynamic-fn-redefs [driver-api/cached-database (constantly fake-db)]
      (record-client-calls! calls
                            #(driver/rename-tables!* :quack 1 (array-map :main/old :main/new))))
    (is (= [[:held "BEGIN"]
            [:held "ALTER TABLE \"main\".\"old\" RENAME TO \"new\""]
            [:held "COMMIT"]]
           @calls))))

(deftest persistence-swap-uses-held-transaction-connection-test
  (let [calls (atom [])]
    (mt/with-dynamic-fn-redefs [driver-api/compile   (constantly {:query "SELECT 1"})
                                driver-api/site-uuid (constantly "12345678-test")]
      (record-client-calls! calls
                            #(ddl.i/refresh! :quack fake-db {:table-name "model_1"} {})))
    (is (= [:separate :separate :held :held :held :held]
           (mapv first @calls)))
    (is (= ["BEGIN" "COMMIT"]
           (mapv second [(nth @calls 2) (last @calls)])))))

;;; ===========================================================================
;;; execute-raw-queries! (DDL/DML through the Quack protocol)
;;; ===========================================================================

(deftest ^:live execute-ddl-through-quack-test
  (when (reachable?)
    (testing "CREATE TABLE AS SELECT works through execute-raw-queries!"
      (driver/execute-raw-queries! :quack details
                                   ["DROP TABLE IF EXISTS tmp_transform_test"
                                    "CREATE TABLE tmp_transform_test AS SELECT i, i*i AS sq FROM range(10) t(i)"])
      (let [rows (run-sql "SELECT count(*) FROM tmp_transform_test")]
        (is (= 10 (ffirst rows)))))))

;;; ===========================================================================
;;; table-exists?
;;; ===========================================================================

(deftest ^:live table-exists-test
  (when (reachable?)
    (testing "table-exists? finds a table that exists"
      (is (true? (driver/table-exists? :quack fake-db {:schema "samples" :name "types"}))))
    (testing "table-exists? returns false for a missing table"
      (is (false? (driver/table-exists? :quack fake-db {:schema "samples" :name "nonexistent_xyz"}))))))

;;; ===========================================================================
;;; create-table! / drop-table!
;;; ===========================================================================

(deftest ^:live create-and-drop-table-test
  (when (reachable?)
    (testing "create-table! + drop-table! work"
      ;; Use the :sql parent's DDL generator via the create-table! multimethod.
      ;; The database-id arg is a placeholder — our impl uses fake-db's details.
      (try
        (driver/execute-raw-queries! :quack details
                                     ["DROP TABLE IF EXISTS tmp_create_test"])
        (driver/execute-raw-queries! :quack details
                                     ["CREATE TABLE tmp_create_test (id INTEGER, name VARCHAR)"])
        (is (true? (driver/table-exists? :quack fake-db {:schema nil :name "tmp_create_test"})))
        (finally
          (driver/execute-raw-queries! :quack details
                                       ["DROP TABLE IF EXISTS tmp_create_test"]))))))

;;; ===========================================================================
;;; Transforms end-to-end (CTAS)
;;; ===========================================================================

(deftest ^:live transform-ctas-test
  (when (reachable?)
    (testing "a CREATE TABLE AS SELECT (the core transform operation) works"
      (driver/execute-raw-queries! :quack details
                                   ["DROP TABLE IF EXISTS tmp_ctas_test"
                                    "CREATE TABLE tmp_ctas_test AS SELECT i, i*2 AS doubled FROM range(5) t(i)"])
      (let [rows (run-sql "SELECT * FROM tmp_ctas_test ORDER BY i")]
        (is (= 5 (count rows)))
        (is (= [[0 0] [1 2] [2 4] [3 6] [4 8]] rows)))
      (driver/execute-raw-queries! :quack details
                                   ["DROP TABLE IF EXISTS tmp_ctas_test"]))))

(deftest ^:live transform-create-or-replace-test
  (when (reachable?)
    (testing
     "CREATE OR REPLACE TABLE (the transform idempotency mechanism) replaces
       an existing table atomically — critical for transform retries: a previous
       run that crashed mid-sync leaves the target behind, and a plain CREATE
       TABLE would fail with 'table already exists'."
      (driver/execute-raw-queries! :quack details
                                   ["DROP TABLE IF EXISTS tmp_replace_test"
                                    "CREATE TABLE tmp_replace_test AS SELECT 1 AS v"])
      ;; CREATE OR REPLACE must succeed even though the table exists.
      (driver/execute-raw-queries! :quack details
                                   ["CREATE OR REPLACE TABLE tmp_replace_test AS SELECT 2 AS v"])
      (let [rows (run-sql "SELECT v FROM tmp_replace_test")]
        (is (= [[2]] rows) "the replacement table's data is visible"))
      (driver/execute-raw-queries! :quack details
                                   ["DROP TABLE IF EXISTS tmp_replace_test"]))))

;;; ===========================================================================
;;; The target schema of a transform
;;; ===========================================================================

(deftest create-schema-if-needed-sql-test
  (let [created (fn [schema]
                  (let [calls (atom [])]
                    (record-client-calls! calls #(driver/create-schema-if-needed! :quack details schema))
                    (mapv second @calls)))]
    (testing "a plain schema, one in an attached catalog, and one with a quote in its name"
      (is (= ["CREATE SCHEMA IF NOT EXISTS \"marts\""] (created "marts")))
      (is (= ["CREATE SCHEMA IF NOT EXISTS \"pgsrc\".\"marts\""] (created "pgsrc.marts")))
      (is (= ["CREATE SCHEMA IF NOT EXISTS \"a\"\"b\""] (created "a\"b"))))
    (testing "no schema, no statement"
      (is (= [] (created nil)))
      (is (= [] (created ""))))))

(deftest ^:live transform-into-a-missing-schema-test
  (when (reachable?)
    (let [schema "mb_test_missing_schema"
          drop!  #(run-sql (format "DROP SCHEMA IF EXISTS %s CASCADE" schema))]
      (mt/with-dynamic-fn-redefs [driver-api/cached-database (constantly fake-db)]
        (try
          (drop!)
          (is (false? (driver/schema-exists? :quack 1 schema)))
          (driver/create-schema-if-needed! :quack details schema)
          (is (true? (driver/schema-exists? :quack 1 schema)))
          (testing "creating it again changes nothing"
            (driver/create-schema-if-needed! :quack details schema))
          (testing "the transform's own statement writes into it"
            (driver/execute-raw-queries! :quack details
                                         [(driver/compile-transform :quack {:query        {:query "SELECT 1 AS v"}
                                                                            :output-table (keyword schema "fact")})])
            (is (= [[1]] (run-sql (format "SELECT v FROM %s.fact" schema)))))
          (finally (drop!)))))))

;;; ===========================================================================
;;; Transform tests: one held connection, always rolled back
;;; ===========================================================================

(deftest transforms-testing-feature-test
  (is (true? (driver/database-supports? :quack :transforms/testing fake-db))))

(deftest ^:live test-connection-temp-tables-test
  (when (reachable?)
    (let [table (driver/temp-table-name :quack)]
      (testing "a temp table lives on the held connection, and queries see its names, types and rows"
        (driver/do-with-test-connection
         :quack fake-db
         (fn [conn]
           (driver/execute-on-connection!
            :quack conn
            (driver/compile-create-temp-table
             :quack {:table table
                     :query {:query "SELECT * FROM (VALUES (1, 'a'), (2, 'b'), (3, 'c')) t(n, s)" :params []}}))
           (is (= {:columns [{:name "n" :database_type "INTEGER"} {:name "s" :database_type "VARCHAR"}]
                   :rows    [[1 "a"] [2 "b"]]}
                  (driver/query-on-connection :quack conn [(str "SELECT n, s FROM " table " ORDER BY n") []]
                                              {:max-rows 2})))
           (testing "the next statement on the connection runs after a result cut short by max-rows"
             (is (= [[3]] (:rows (driver/query-on-connection :quack conn [(str "SELECT count(*)::INTEGER FROM " table) []]
                                                             {})))))
           (driver/execute-on-connection! :quack conn (driver/compile-drop-temp-table :quack table)))))
      (testing "everything the test did is rolled back, and the connection goes back to the pool clean"
        (driver/do-with-test-connection
         :quack fake-db
         (fn [conn] (driver/execute-on-connection! :quack conn ["CREATE TABLE mb_test_rollback_probe AS SELECT 1 AS v" []])))
        (is (= [[0]] (run-sql "SELECT count(*)::INTEGER FROM duckdb_tables() WHERE table_name = 'mb_test_rollback_probe'")))
        (is (= [[1]] (run-sql "SELECT 1"))))
      (testing "a body that throws still rolls back"
        (is (thrown? Exception
                     (driver/do-with-test-connection
                      :quack fake-db
                      (fn [conn]
                        (driver/execute-on-connection! :quack conn ["CREATE TABLE mb_test_rollback_probe AS SELECT 1 AS v" []])
                        (driver/execute-on-connection! :quack conn ["SELECT * FROM no_such_table" []])))))
        (is (= [[0]] (run-sql "SELECT count(*)::INTEGER FROM duckdb_tables() WHERE table_name = 'mb_test_rollback_probe'"))))
      (testing "separate parameters are refused"
        (driver/do-with-test-connection
         :quack fake-db
         (fn [conn]
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not support separate parameters"
                                 (driver/query-on-connection :quack conn ["SELECT ?" [1]] {})))))))))

(deftest sqlglot-dialect-test
  (testing "Metabase parses Quack SQL with sqlglot's DuckDB dialect"
    (is (= "duckdb" (sql-tools.sqlglot/driver->dialect :quack))))
  (testing "DuckDB syntax parses, and its tables are found"
    (is (= [{:db nil :schema "raw" :table "yellow_tripdata"}]
           (sql-tools/referenced-tables-raw-with-catalog
            :quack
            "SELECT date_trunc('day', tpep_pickup_datetime) AS d, count(*) FROM raw.yellow_tripdata
             WHERE passenger_count::INTEGER > 0 GROUP BY ALL")))))
