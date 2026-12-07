(ns ^:mb/driver-tests metabase.sql-tools.core-drivers-test
  "The tests from [[metabase.sql-tools.core-test]] that exercise database drivers."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing are]]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.sql-tools.core-test :as core-test]
   [metabase.sql-tools.settings :as sql-tools.settings]
   [metabase.test :as mt]))

;;; ------------------------------------------------ validate-query ------------------------------------------------

(deftest ^:parallel validate-query-syntax-error-test
  (core-test/test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider) "complete nonsense query")]
       (testing "Gibberish SQL returns syntax error"
         (is (= #{(lib/syntax-error)}
                (sql-tools/validate-query driver/*driver* query))))))))

(deftest ^:parallel validate-query-missing-column-test
  (core-test/test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider) "select nonexistent from orders")]
       (testing "Reference to non-existent column returns missing-column error"
         (is (= #{(lib/missing-column-error "NONEXISTENT")}
                (sql-tools/validate-query driver/*driver* query))))))))

(deftest ^:parallel validate-query-valid-test
  (core-test/test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider) "select id, total from orders")]
       (testing "Valid query returns empty error set"
         (is (= #{}
                (sql-tools/validate-query driver/*driver* query))))))))

;;; ---------------------------------------------- referenced-tables -----------------------------------------------

(deftest ^:parallel referenced-tables-basic-test
  (core-test/test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider) "select id from orders")]
       (testing "Single table reference"
         (is (= #{{:table (mt/id :orders)}}
                (sql-tools/referenced-tables driver/*driver* query))))))))

(deftest ^:parallel referenced-tables-join-test
  (core-test/test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider)
                                   "select o.id from orders o join products p on o.product_id = p.id")]
       (testing "Join references both tables"
         (is (= #{{:table (mt/id :orders)}
                  {:table (mt/id :products)}}
                (sql-tools/referenced-tables driver/*driver* query))))))))

(deftest referenced-tables-fetches-only-named-tables-test
  (testing "GHY-4251: referenced-tables looks up only the Tables the SQL names, never the Database's whole catalog.
           Fetching the catalog per entity made dependency analysis scale with warehouse size instead of query size,
           OOM-killing instances with ~20k synced tables."
    (core-test/test-parser-backends
     (mt/test-driver :h2
       (let [catalog-fetches (atom 0)
             ;; capture via `original-fn`: once the var is proxied, a bare symbol ref resolves to the
             ;; proxy and delegating to it would recurse forever.
             all-tables      (mt/original-fn #'lib.metadata/tables)]
         (mt/with-dynamic-fn-redefs [lib.metadata/tables (fn [mp] (swap! catalog-fetches inc) (all-tables mp))]
           (testing "the referenced table still resolves"
             ;; H2 stores table names upper-cased while the query spells them lower-case, so this also covers the
             ;; case-folding that makes an exact name match unusable (the same mismatch Snowflake has).
             (is (= #{{:table (mt/id :orders)}}
                    (sql-tools/referenced-tables driver/*driver*
                                                 (lib/native-query (mt/metadata-provider)
                                                                   "select id from orders")))))
           (testing "and it did so without fetching the catalog"
             (is (zero? @catalog-fetches)))))))))

(deftest ^:parallel validate-executable-stmt-test
  (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
    (let [mp (mt/metadata-provider)
          products (lib.metadata/table mp (mt/id :products))
          product-category (lib.metadata/field mp (mt/id :products :category))
          query (-> (lib/query mp products)
                    (lib/filter (lib/= product-category "Widget")))
          native-query (:query (qp.compile/compile-with-inline-parameters query))]
      (testing "A single SELECT statement returns true and the reconstructed SQL"
        (are [sql] (=? {:verdict :allowed :single-stmt? true :sql string?}
                       (sql-tools/validate-executable-stmt driver/*driver* sql "read"))
          native-query
          "SELECT 1"
          "SELECT * FROM table"
          "WITH x AS (SELECT * FROM foo) SELECT * from x"
          "WITH x AS (SELECT a FROM foo), y AS (SELECT b FROM bar), z AS (SELECT c FROM baz) SELECT x.a, y.b, z.c FROM x, y, z")))
    (testing "All other read queries are rejected"
      (are [sql single-stmt?] (=? {:verdict :disallowed :single-stmt? single-stmt?}
                                  (sql-tools/validate-executable-stmt driver/*driver* sql "read"))
        "SELECT 1; SELECT 2" false
        "SET ROLE NONE" true
        "DROP TABLE table" true
        "SET ROLE NONE; DROP TABLE table" false
        "SELECT set_config('role', 'none', false); DROP TABLE table" false))
    (testing "SQL the dialect cannot parse is :unknown, not :disallowed — nothing was read, so nothing is claimed"
      (is (=? {:verdict :unknown :reason "unparseable"}
              (sql-tools/validate-executable-stmt driver/*driver* "SELECT (" "read"))))
    (testing "a DO block smuggling SET ROLE is refused: one disallowed statement to a dialect that reads PL/pgSQL, unparseable to the rest"
      (is (=? (if (isa? driver/hierarchy driver/*driver* :postgres)
                {:verdict :disallowed :single-stmt? true}
                {:verdict :unknown :reason "unparseable"})
              (sql-tools/validate-executable-stmt
               driver/*driver* "DO $$ BEGIN EXECUTE 'SET ROLE NONE; DROP TABLE table'; END $$;" "read"))))
    (testing "A single insert, update or delete statement returns true and the reconstructed SQL"
      (are [sql] (=? {:verdict :allowed :single-stmt? true :sql string?}
                     (sql-tools/validate-executable-stmt driver/*driver* sql "write"))
        "INSERT INTO table VALUES (1)"
        "UPDATE table SET column = 1"
        "DELETE FROM table WHERE id = 1"))
    (testing "All other write queries are rejected"
      (are [sql single-stmt?] (=? {:verdict :disallowed :single-stmt? single-stmt?}
                                  (sql-tools/validate-executable-stmt driver/*driver* sql "write"))
        "SELECT 1" true
        "INSERT INTO table VALUES (1); SELECT 1" false
        "UPDATE table SET column = 1; SELECT 1" false
        "DELETE FROM table WHERE id = 1; SELECT 1" false
        "SET ROLE NONE; INSERT INTO table VALUES (1)" false
        "SELECT set_config('role', 'none', false); DELETE FROM table WHERE id = 1" false))
    (testing "A single set operation statement returns true and the reconstructed SQL"
      (doseq [op ["UNION ALL" "INTERSECT ALL" "EXCEPT ALL"]
              ts [["foo" "bar"] ["foo" "bar" "baz"]]
              :let [sql (str/join (str " " op " ") (map #(str "SELECT * FROM " %) ts))]]
        (is (=? {:verdict :allowed, :sql string?}
                (sql-tools/validate-executable-stmt driver/*driver* sql "read"))))
      (are [sql] (=? {:verdict :allowed, :single-stmt? true :sql string?}
                     (sql-tools/validate-executable-stmt driver/*driver* sql "read"))
        "SELECT * FROM foo UNION ALL SELECT * FROM bar INTERSECT ALL SELECT * FROM baz"
        "SELECT * FROM foo UNION ALL SELECT * FROM bar EXCEPT ALL SELECT * FROM baz"
        "SELECT * FROM foo INTERSECT ALL SELECT * FROM bar UNION ALL SELECT * FROM baz"
        "SELECT * FROM foo INTERSECT ALL SELECT * FROM bar EXCEPT ALL SELECT * FROM baz"
        "SELECT * FROM foo EXCEPT ALL SELECT * FROM bar UNION ALL SELECT * FROM baz"
        "SELECT * FROM foo EXCEPT ALL SELECT * FROM bar INTERSECT ALL SELECT * FROM baz"))))

(deftest ^:parallel validate-query-union-reads-cte-of-its-with-clause-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (mt/test-driver :h2
      (let [sql   "WITH date_spine AS (
    SELECT generate_series(
        DATE_TRUNC('year', (SELECT MIN(created_at) FROM orders)) - INTERVAL '1 year',
        DATE_TRUNC('year', (SELECT MAX(created_at) FROM orders)) + INTERVAL '1 year',
        INTERVAL '1 day')::date AS date_day)
SELECT 0 AS date_key, NULL::date AS date_day
UNION ALL
SELECT TO_CHAR(date_day, 'YYYYMMDD')::int AS date_key, date_day FROM date_spine ORDER BY date_key"
            query (lib/native-query (mt/metadata-provider) sql)]
        (testing "columns that UNION branch reads from CTE declared before UNION are not missing"
          (is (= #{}
                 (sql-tools/validate-query :postgres query))))))))
