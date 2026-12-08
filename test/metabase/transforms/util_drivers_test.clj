(ns ^:mb/driver-tests metabase.transforms.util-drivers-test
  "The tests from [[metabase.transforms.util-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.transforms.util-drivers-test]}}}}}}
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer :all]
   [metabase.api.common :as api]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.test.data.sql :as sql.tx]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.transforms.test-dataset :as transforms-dataset]
   [metabase.transforms.util :as transforms.u]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:parallel temp-table-name-test
  (testing "temp-table-name generates valid table names respecting driver limits"
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (let [driver driver/*driver*]
        (testing "Basic table name generation"
          (let [result (driver.u/temp-table-name driver nil)
                table-name (name result)]
            (is (keyword? result))
            (is (nil? (namespace result)))
            (is (re-matches #"mb_transform_temp_table_[a-f0-9]{8}" table-name))))
        (testing "Table name preserves namespace when present"
          (let [result (driver.u/temp-table-name driver :schema/orders)]
            (is (= "schema" (namespace result)))
            (is (re-matches #"mb_transform_temp_table_[a-f0-9]{8}" (name result)))))))))

(deftest temp-table-name-creates-table-test
  (testing "temp-table-name produces names that can actually create tables"
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/python)
      (mt/dataset transforms-dataset/transforms-test
        (let [driver driver/*driver*
              db-id (mt/id)

              table-name (driver.u/temp-table-name driver :test_table)
              schema-name (when (get-method sql.tx/session-schema driver)
                            (sql.tx/session-schema driver))
              qualified-table-name (if schema-name
                                     (keyword schema-name (name table-name))
                                     table-name)
              column-definitions {"id" (driver/type->database-type driver :type/Integer)}]
          (mt/as-admin
            (try
              (testing "Can create table with generated temp name"
                (driver/create-table! driver db-id qualified-table-name column-definitions {})
                (when-not (= driver :mongo) ;; mongo doesn't actually create tables
                  (is (driver/table-exists? driver (lib.metadata/database (mt/metadata-provider)) {:schema schema-name :name (name table-name)}))))
              (finally
                (try
                  (driver/drop-table! driver db-id qualified-table-name)
                  (catch Exception _e
                    ;; Ignore cleanup errors
                    nil))))))))))

(deftest create-table-from-schema!-test
  (testing "create-table-from-schema! preserves column order from schema definition"
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table
                                                     :test/dynamic-dataset-loading)
      (let [driver driver/*driver*
            db-id (mt/id)
            schema-name (when (get-method sql.tx/session-schema driver)
                          (sql.tx/session-schema driver))
            table-name (keyword (str "test_column_order_" (subs (str (random-uuid)) 0 8)))
            qualified-table-name (if schema-name
                                   (keyword schema-name (name table-name))
                                   table-name)
            table-schema {:name qualified-table-name
                          :columns [{:name "zebra_col" :type :type/Text}
                                    {:name "apple_col" :type :type/Integer}
                                    {:name "mango_col" :type :type/Boolean}]}]
        (mt/as-admin
          (try
            (testing "Creating table with ordered columns"
              (transforms-base.u/create-table-from-schema! driver db-id table-schema)
              (is (driver/table-exists? driver (lib.metadata/database (mt/metadata-provider)) {:schema schema-name :name (name table-name)})))
            (when (get-method driver/describe-table driver)
              (testing "Column order matches schema definition order (not alphabetical)"
                (let [table-metadata {:schema schema-name :name (name table-name)}
                      described-fields (:fields (driver/describe-table driver (lib.metadata/database (mt/metadata-provider)) table-metadata))
                      sorted-fields (sort-by :database-position described-fields)
                      column-names (mapv :name sorted-fields)
                      expected-names ["zebra_col" "apple_col" "mango_col"]]
                  (is (= expected-names column-names)
                      (str "Expected column order " expected-names
                           " but got " column-names)))))
            (finally
              (try
                (driver/drop-table! driver db-id qualified-table-name)
                (catch Exception _e
                  ;; Ignore cleanup errors
                  nil)))))))))

(deftest source-tables-readable?-test
  (testing "source-tables-readable? function"
    (mt/with-premium-features #{:transforms-basic :transforms-python}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/with-temp [:model/Database {db-id :id} {:engine driver/*driver*}
                       :model/Table {table-id :id} {:db_id db-id :name "test_table"}]
          (binding [api/*current-user-id* (mt/user->id :lucky)]
            (mt/with-db-perm-for-group! (perms-group/all-users) db-id :perms/view-data :unrestricted
              (testing "returns true for query transform when user can read database"
                (let [transform {:name "t" :target {:type "table" :name "t"} :source {:type  :query
                                                                                      :query (lib/native-query (lib-be/application-database-metadata-provider db-id) "SELECT 1")}}]
                  (is (true? (transforms.u/source-tables-readable? transform)))))
              (testing "returns true for python transform when user can read all source tables"
                (let [transform {:name "t" :target {:type "table" :name "t"} :source {:type          :python
                                                                                      :body          "pass"
                                                                                      :source-tables [{:alias "t1" :table_id table-id}]}}]
                  (is (true? (transforms.u/source-tables-readable? transform)))))
              (testing "handles source tables with table_id"
                (let [transform {:name "t" :target {:type "table" :name "t"} :source {:type          :python
                                                                                      :body          "pass"
                                                                                      :source-tables [{:alias "t1" :table_id table-id}]}}]
                  (is (true? (transforms.u/source-tables-readable? transform))))))))))))

(deftest source-tables-readable-permissions-test
  (testing "source-tables-readable? with various permission levels"
    (mt/with-premium-features #{:transforms-basic :transforms-python}
      (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
        (mt/with-temp [:model/Database {db-id :id} {:engine driver/*driver*}
                       :model/Table {table1-id :id} {:db_id db-id :name "test_table_1"}
                       :model/Table {table2-id :id} {:db_id db-id :name "test_table_2"}]
          (testing "Query transforms - blocked database access"
            (let [transform {:name "t" :target {:type "table" :name "t"} :source {:type  :query
                                                                                  :query (lib/native-query (lib-be/application-database-metadata-provider db-id) "SELECT 1")}}]
              (mt/with-user-in-groups [group {:name "Blocked Group"}
                                       user [group]]
                (mt/with-db-perm-for-group! (perms-group/all-users) db-id :perms/view-data :blocked
                  (mt/with-db-perm-for-group! group db-id :perms/view-data :blocked
                    (binding [api/*current-user-id* (:id user)]
                      (is (false? (transforms.u/source-tables-readable? transform))
                          "User with blocked database access should not be able to read source database")))))))
          (testing "Python transforms - blocked database access"
            (let [transform {:name "t" :target {:type "table" :name "t"} :source {:type          :python
                                                                                  :body          "pass"
                                                                                  :source-tables [{:alias "t1" :table_id table1-id}]}}]
              (mt/with-user-in-groups [group {:name "Blocked Group"}
                                       user [group]]
                (mt/with-db-perm-for-group! (perms-group/all-users) db-id :perms/view-data :blocked
                  (mt/with-db-perm-for-group! group db-id :perms/view-data :blocked
                    (binding [api/*current-user-id* (:id user)]
                      (is (false? (transforms.u/source-tables-readable? transform))
                          "User with blocked database access should not be able to read source tables")))))))
          (testing "Python transforms - granular access but missing some tables"
            (let [transform {:name "t" :target {:type "table" :name "t"} :source {:type          :python
                                                                                  :body          "pass"
                                                                                  :source-tables [{:alias "t1" :table_id table1-id}
                                                                                                  {:alias "t2" :table_id table2-id}]}}]
              (mt/with-user-in-groups [group {:name "Limited Granular Group"}
                                       user [group]]
                ;; Block all-users from viewing data at database level, then grant specific access via test group
                (mt/with-no-data-perms-for-all-users!
                  (mt/with-db-perm-for-group! group db-id :perms/view-data :unrestricted
                    (mt/with-db-perm-for-group! group db-id :perms/create-queries :query-builder-and-native
                      ;; Block table2 for the test group only
                      (data-perms/set-table-permission! (:id group) table2-id :perms/view-data :blocked)
                      (binding [api/*current-user-id* (:id user)]
                        (is (false? (transforms.u/source-tables-readable? transform))
                            "User who cannot read all source tables should have source_readable=false")))))))))))))

(deftest execute-sets-target-table-id-on-transform-test
  (testing "Executing a query transform sets target_table_id on the transform"
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/with-premium-features #{:transforms-basic}
        (let [target {:type "table" :schema nil :name "test_output_table"}]
          (mt/with-temp [:model/Table {table-id :id} {:db_id  (mt/id)
                                                      :schema nil
                                                      :name   "test_output_table"}
                         :model/Transform {transform-id :id :as transform}
                         {:target target
                          :source {:type  :query
                                   :query (lib/query (mt/metadata-provider) (mt/mbql-query venues))}}]
            ;; Mock execute-base! to return success without actually running a query,
            ;; run-cancelable-transform! to bypass schema creation / cancellation infra,
            ;; and sync-target! to skip driver calls but still return the target table
            ;; so complete-execution! can set target_table_id from it. execute-base! is a multimethod,
            ;; so it needs with-redefs (with-dynamic-fn-redefs refuses to proxy multimethods);
            ;; the plain fns go through with-dynamic-fn-redefs to keep them thread-local.
            (with-redefs [transforms-base.i/execute-base! (constantly {:status :succeeded})]
              (mt/with-dynamic-fn-redefs
                [transforms-base.u/sync-target!         (fn [_target _database]
                                                          (t2/select-one :model/Table :id table-id))
                 transforms.u/run-cancelable-transform! (fn [_run-id _transform _driver _details run-fn & _opts]
                                                          (run-fn (a/promise-chan) nil))]
                (transforms.execute/execute! transform {:run-method :manual})
                (is (= table-id
                       (t2/select-one-fn :target_table_id :model/Transform :id transform-id)))))))))))

(deftest ^:parallel statement-or-prepared-statement-round-trips-query-timeout-test
  (testing "statement-or-prepared-statement creates a Statement whose .getQueryTimeout reflects the currently
            bound *query-timeout-ms*, for every SQL-JDBC driver in CI that supports `:jdbc/set-query-timeout`.
            Drivers that opt out (e.g. SparkSQL — Hive's Thrift transport breaks if setQueryTimeout is called) are
            excluded; we just verify the Statement was created."
    (mt/test-drivers (into #{} (filter #(isa? driver/hierarchy % :sql-jdbc)) (mt/normal-drivers))
      (sql-jdbc.execute/do-with-connection-with-options
       driver/*driver* (mt/id) {:write? false}
       (fn [^java.sql.Connection conn]
         (doseq [minutes [3 90]]
           (binding [driver.settings/*query-timeout-ms* (u/minutes->ms minutes)]
             (with-open [^java.sql.Statement stmt (sql-jdbc.execute/statement-or-prepared-statement
                                                   driver/*driver* conn "SELECT 1" [] nil)]
               (if (driver/database-supports? driver/*driver* :jdbc/set-query-timeout nil)
                 (is (= (* minutes 60) (.getQueryTimeout stmt))
                     (str "driver " driver/*driver* " did not round-trip " minutes "min via setQueryTimeout"))
                 (is (some? stmt)
                     (str "driver " driver/*driver* " opted out of :jdbc/set-query-timeout; just confirming a Statement was returned")))))))))))

(deftest ^:parallel compile-source-no-limit-test
  (testing "compile-source produces SQL without a LIMIT clause"
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/table)
      (mt/with-premium-features #{:transforms-basic}
        (let [transform {:name "t" :target {:type "table" :name "t"} :source {:type  :query
                                                                              :query (lib/query (mt/metadata-provider) (mt/mbql-query venues))}}
              {:keys [query]} (transforms-base.u/compile-source transform (transforms-base.u/get-source-range-params transform))]
          (is (string? query))
          (is (not (re-find #"(?i)\bLIMIT\b" query))
              (str "Expected no LIMIT clause in compiled SQL, got: " query)))))))
