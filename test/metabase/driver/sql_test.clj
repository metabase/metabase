(ns ^:mb/driver-tests metabase.driver.sql-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver.sql :as driver.sql]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.test :as mt]))

(deftest ^:parallel is-single-stmt-of-type?-test
  (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
    (let [mp (mt/metadata-provider)
          products (lib.metadata/table mp (mt/id :products))
          product-category (lib.metadata/field mp (mt/id :products :category))
          query (-> (lib/query mp products)
                    (lib/filter (lib/= product-category "Widget")))
          native-query (:query (qp.compile/compile-with-inline-parameters query))]
      (testing "A single SELECT statement returns true and the reconstructed SQL"
        (are [sql] (=? {:is-single-stmt? true, :sql string?}
                       (#'driver.sql/is-single-stmt-of-type? sql :read))
          native-query
          "SELECT 1"
          "SELECT * FROM table"
          "WITH x AS (SELECT * FROM foo) SELECT * from x"
          "WITH x AS (SELECT a FROM foo), y AS (SELECT b FROM bar), z AS (SELECT c FROM baz) SELECT x.a, y.b, z.c FROM x, y, z")))
    (testing "All other read queries are rejected"
      (are [sql] (=? {:is-single-stmt? false}
                     (#'driver.sql/is-single-stmt-of-type? sql :read))
        "SELECT ("
        "SELECT 1; SELECT 2"
        "SET ROLE NONE"
        "DROP TABLE table"
        "SET ROLE NONE; DROP TABLE table"
        "SELECT set_config('role', 'none', false); DROP TABLE table"
        "DO $$ BEGIN EXECUTE 'SET ROLE NONE; DROP TABLE table'; END $$;"))
    (testing "A single insert, update or delete statement returns true and the reconstructed SQL"
      (are [sql] (=? {:is-single-stmt? true, :sql string?}
                     (#'driver.sql/is-single-stmt-of-type? sql :write))
        "INSERT INTO table VALUES (1)"
        "UPDATE table SET column = 1"
        "DELETE FROM table WHERE id = 1"))
    (testing "All other write queries are rejected"
      (are [sql] (=? {:is-single-stmt? false}
                     (#'driver.sql/is-single-stmt-of-type? sql :write))
        "SELECT 1"
        "INSERT INTO table VALUES (1); SELECT 1"
        "UPDATE table SET column = 1; SELECT 1"
        "DELETE FROM table WHERE id = 1; SELECT 1"
        "SET ROLE NONE; INSERT INTO table VALUES (1)"
        "SELECT set_config('role', 'none', false); DELETE FROM table WHERE id = 1"))))
