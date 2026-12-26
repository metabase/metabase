(ns metabase.sql-tools.sqlglot.core-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.test :as mt]))

;;;; validate-query

(deftest validate-query-syntax-error-test
  (mt/test-driver
    :postgres
    (let [mp (mt/metadata-provider)
          query (lib/native-query mp "complete nonsense query")]
      (testing "Gibberish SQL returns syntax error"
        (is (= #{(lib/syntax-error)}
               (sql-tools/validate-query-impl (sql-tools/sqlglot-backend) driver/*driver* query)))))))

(deftest validate-query-missing-table-alias-wildcard-test
  (mt/test-driver
    :postgres
    (let [mp (mt/metadata-provider)
          query (lib/native-query mp "select foo.* from (select id from orders)")]
      (testing "Wildcard with unknown table alias returns missing-table-alias error"
        (is (= #{(lib/missing-table-alias-error "foo")}
               (sql-tools/validate-query-impl (sql-tools/sqlglot-backend) driver/*driver* query)))))))

(deftest validate-query-missing-table-alias-column-test
  (mt/test-driver
    :postgres
    (let [mp (mt/metadata-provider)
          query (lib/native-query mp "select bad.id from products")]
      (sql-tools/validate-query-impl (sql-tools/sqlglot-backend) :postgres query)
      (testing "Column with unknown table qualifier returns missing-table-alias error"
        (sql-tools/validate-query-impl (sql-tools/sqlglot-backend) :postgres query)))))

(deftest validate-query-missing-column-test
  (mt/test-driver
    :postgres
    (let [mp (mt/metadata-provider)
          query (lib/native-query mp "select nonexistent from orders")]
      (testing "Reference to non-existent column returns missing-column error"
        (is (= #{(lib/missing-column-error "nonexistent")}
               (sql-tools/validate-query-impl (sql-tools/sqlglot-backend) driver/*driver* query)))))))

(deftest validate-query-valid-test
  (mt/test-driver
    :postgres
    (let [mp (mt/metadata-provider)
          query (lib/native-query mp "select id, total from orders")]
      (testing "Valid query returns empty error set"
        (is (= #{}
               (sql-tools/validate-query-impl (sql-tools/sqlglot-backend) driver/*driver* query)))))))

;;;; table name case per driver

(defn- replaced
  "`sql` after [[sql-tools/replace-names]] on the SQLGlot backend for `driver` replaced `dbo.orders` with `copy`."
  [driver sql]
  (sql-tools/replace-names-impl (sql-tools/sqlglot-backend) driver sql
                                {:tables {{:schema "dbo" :table "orders"} {:schema "ws" :table "copy"}}}
                                {:allow-unused? true}))

(defn- swapped
  "`sql` after [[sql-tools/swap-tables]] for `driver` replaced `dbo.orders` with `copy`."
  [driver sql]
  (:sql (sql-tools/swap-tables driver sql {{:schema "dbo" :table "orders"} {:schema "ws" :table "copy"}})))

(deftest ^:parallel quoted-table-name-case-by-driver-test
  (testing "a database that ignores case in a quoted name by default matches a quoted name in any case"
    (doseq [[driver sql] [[:sqlserver "SELECT * FROM [Dbo].[Orders]"]
                          [:redshift "SELECT * FROM \"Dbo\".\"Orders\""]]]
      (testing driver
        (is (re-find #"copy" (replaced driver sql)))
        (is (re-find #"copy" (swapped driver sql))))))
  (testing "a database that keeps the case of a quoted name matches a quoted name only as written"
    (doseq [[driver sql] [[:h2 "SELECT * FROM \"Dbo\".\"Orders\""]
                          [:snowflake "SELECT * FROM \"Dbo\".\"Orders\""]
                          [:mysql "SELECT * FROM `Dbo`.`Orders`"]]]
      (testing driver
        (is (not (re-find #"copy" (replaced driver sql))))
        (is (not (re-find #"copy" (swapped driver sql)))))))
  (testing "an unquoted name matches in any case on every driver"
    (doseq [driver [:sqlserver :redshift :h2 :snowflake :mysql]]
      (testing driver
        (is (re-find #"copy" (replaced driver "SELECT * FROM DBO.ORDERS")))
        (is (re-find #"copy" (swapped driver "SELECT * FROM DBO.ORDERS")))))))
