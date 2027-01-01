(ns metabase.sql-tools.core-test
  "Tests for sql-tools that run against both :macaw and :sqlglot backends.

   These tests verify that both parser implementations produce compatible results
   for common operations, ensuring we can switch backends without breaking the app."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing are]]
   [colorize.core :as colorize]
   [environ.core :as env]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.sql-parsing.core :as sql-parsing]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.sql-tools.settings :as sql-tools.settings]
   [metabase.sql-tools.sqlglot.core :as sql-tools.sqlglot]
   [metabase.test :as mt]))

(def ^:private all-backends [:macaw :sqlglot])

(defn- parser-backends-to-test
  "Returns [[all-backends]], or just the one specified by MB_SQL_TOOLS_PARSER_BACKEND."
  []
  (if-let [explicit (env/env :mb-sql-tools-parser-backend)]
    [(keyword explicit)]
    all-backends))

(defmacro ^:private test-parser-backends
  "Run body against both parser backends (or just one if env var is set)."
  {:style/indent 0}
  [& body]
  `(doseq [backend# (parser-backends-to-test)]
     (testing (colorize/magenta (name backend#))
       (binding [sql-tools.settings/*parser-backend-override* backend#]
         ~@body))))

;;; ------------------------------------------------ validate-query ------------------------------------------------

(deftest ^:parallel ^:mb/driver-tests validate-query-syntax-error-test
  (test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider) "complete nonsense query")]
       (testing "Gibberish SQL returns syntax error"
         (is (= #{(lib/syntax-error)}
                (sql-tools/validate-query driver/*driver* query))))))))

(deftest ^:parallel ^:mb/driver-tests validate-query-missing-column-test
  (test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider) "select nonexistent from orders")]
       (testing "Reference to non-existent column returns missing-column error"
         (is (= #{(lib/missing-column-error "NONEXISTENT")}
                (sql-tools/validate-query driver/*driver* query))))))))

(deftest ^:parallel ^:mb/driver-tests validate-query-valid-test
  (test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider) "select id, total from orders")]
       (testing "Valid query returns empty error set"
         (is (= #{}
                (sql-tools/validate-query driver/*driver* query))))))))

;;; ---------------------------------------------- referenced-tables -----------------------------------------------

(deftest ^:parallel ^:mb/driver-tests referenced-tables-basic-test
  (test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider) "select id from orders")]
       (testing "Single table reference"
         (is (= #{{:table (mt/id :orders)}}
                (sql-tools/referenced-tables driver/*driver* query))))))))

(deftest ^:parallel ^:mb/driver-tests referenced-tables-join-test
  (test-parser-backends
   (mt/test-driver :h2
     (let [query (lib/native-query (mt/metadata-provider)
                                   "select o.id from orders o join products p on o.product_id = p.id")]
       (testing "Join references both tables"
         (is (= #{{:table (mt/id :orders)}
                  {:table (mt/id :products)}}
                (sql-tools/referenced-tables driver/*driver* query))))))))

(deftest ^:mb/driver-tests referenced-tables-fetches-only-named-tables-test
  (testing "GHY-4251: referenced-tables looks up only the Tables the SQL names, never the Database's whole catalog.
           Fetching the catalog per entity made dependency analysis scale with warehouse size instead of query size,
           OOM-killing instances with ~20k synced tables."
    (test-parser-backends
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

;;; ------------------------------------------------ replace-names -------------------------------------------------

(deftest ^:parallel replace-names-table-test
  (test-parser-backends
   (testing "Basic table replacement"
     (is (= "SELECT * FROM new_orders"
            (sql-tools/replace-names :h2
                                     "SELECT * FROM orders"
                                     {:tables {{:table "orders"} "new_orders"}}))))))

(deftest ^:parallel replace-names-schema-test
  (test-parser-backends
   (testing "Schema replacement"
     (is (= "SELECT * FROM new_schema.orders"
            (sql-tools/replace-names :h2
                                     "SELECT * FROM old_schema.orders"
                                     {:schemas {"old_schema" "new_schema"}}))))))

;;; ------------------------------------------------- swap-tables --------------------------------------------------

(deftest ^:parallel swap-tables-alias-option-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "a replaced table takes its old name as alias unless :alias? is false"
      (let [sql     "SELECT orders.id FROM orders"
            tables  {{:table "orders"} "orders_v2"}
            aliased {:sql "SELECT orders.id FROM orders_v2 AS orders"}]
        (is (= aliased (sql-tools/swap-tables :postgres sql tables)))
        (is (= aliased (sql-tools/swap-tables :postgres sql tables {})))
        (is (= aliased (sql-tools/swap-tables :postgres sql tables {:alias? true})))
        (is (= {:sql "SELECT orders_v2.id FROM orders_v2"}
               (sql-tools/swap-tables :postgres sql tables {:alias? false})))))))

(deftest ^:parallel swap-tables-rejects-unknown-option-test
  (testing "swap-tables rejects an option it does not know"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid input"
                          (sql-tools/swap-tables :postgres "SELECT id FROM orders" {{:table "orders"} "t2"}
                                                 {:alias false})))))

;;; -------------------------------------------- referenced-tables-raw ---------------------------------------------

(deftest ^:parallel referenced-tables-raw-test
  (test-parser-backends
   (testing "Returns table names without resolving to IDs"
     ;; SQLGlot includes {:schema nil} while Macaw omits it - use =? for partial match
     (is (=? [{:table "orders"}]
             (sql-tools/referenced-tables-raw :h2 "SELECT * FROM orders"))))))

(deftest ^:parallel referenced-tables-raw-with-schema-test
  (test-parser-backends
   (testing "Includes schema when present"
     (is (= [{:schema "public" :table "orders"}]
            (sql-tools/referenced-tables-raw :postgres "SELECT * FROM public.orders"))))))

(deftest ^:parallel referenced-tables-raw-strict-parse-error-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "ordinary callers retain the fail-soft behavior"
      (is (= [] (sql-tools/referenced-tables-raw :postgres "SELECT !!!"))))
    (testing "Guard A can distinguish a parse failure from a query with no table reads"
      (let [e (try
                (sql-tools/referenced-tables-raw :postgres "SELECT !!!" {:fail-on-parse-error? true})
                (catch Exception e e))]
        (is (sql-parsing/parse-error? e))))))

(deftest ^:parallel referenced-tables-raw-with-catalog-test
  (testing "each reference carries the catalog written before its schema, nil when none is written"
    (is (= #{{:db "erp" :schema "dbo" :table "orders"}
             {:db "archive" :schema "dbo" :table "orders"}
             {:db nil :schema "dbo" :table "orders"}
             {:db nil :schema nil :table "items"}}
           (set (sql-tools/referenced-tables-raw-with-catalog
                 :sqlserver
                 "SELECT 1 FROM erp.dbo.orders, [archive].[dbo].[orders], dbo.orders, items")))))
  (testing "on MySQL a two-part name has a schema and no catalog"
    (is (= [{:db nil :schema "erp" :table "orders"}]
           (sql-tools/referenced-tables-raw-with-catalog :mysql "SELECT 1 FROM erp.orders"))))
  (testing "SQL that does not parse throws the parser's error"
    (is (sql-parsing/parse-error? (try
                                    (sql-tools/referenced-tables-raw-with-catalog :postgres "SELECT !!!")
                                    (catch Exception e e)))))
  (testing "referenced-tables-raw gives the same reference without its catalog"
    (test-parser-backends
     (is (= [{:schema "dbo" :table "orders"}]
            (sql-tools/referenced-tables-raw :postgres "SELECT * FROM erp.dbo.orders"))))))

;;; -------------------------------------------- transpile-sql ---------------------------------------------
;; transpile-sql is only implemented for the sqlglot backends, so these tests bind one (GraalPy, or the Java port
;; under MB_SQL_TOOLS_PARSER_BACKEND=sqlglot-java) rather than using test-parser-backends.

(deftest ^:parallel transpile-sql-no-added-quoting-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "unquoted identifiers stay unquoted, so folding dialects resolve them as written"
      (doseq [dialect ["snowflake" "postgres" "mysql"]]
        (testing dialect
          (let [{:keys [status transpiled-sql]} (sql-tools/transpile-sql "SELECT id FROM public.users"
                                                                         dialect dialect)]
            (is (= :success status))
            (is (some? transpiled-sql))
            (is (not (re-find #"[\"`]" transpiled-sql)))))))))

(deftest ^:parallel transpile-sql-multi-statement-rejected-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "Multiple SQL statements should be rejected"
      (let [{:keys [status reason error-message]} (sql-tools/transpile-sql "SELECT 1; SELECT 2"
                                                                           "postgres" "postgres")]
        (is (= :error status))
        (is (= :multiple-statements reason))
        (is (str/includes? error-message "Multiple SQL statements"))))))

(deftest ^:parallel transpile-sql-counts-statements-like-the-read-only-check-test
  (binding [sql-tools.settings/*parser-backend-override* :sqlglot]
    (testing "a comment after a semicolon, or an empty statement, is not a second statement"
      (doseq [sql ["SELECT 1; -- note" "SELECT 1; /* note */" "SELECT 1;;" "; SELECT 1"]]
        (testing (pr-str sql)
          (is (= :success (:status (sql-tools/transpile-sql sql "postgres" "postgres"))))
          (is (nil? (sql-tools/read-only-select-problem :postgres sql))))))
    (testing "a second query is a second statement for both checks"
      (doseq [sql ["SELECT 1; SELECT 2" "SELECT 1; SELECT 2; -- note"]]
        (testing (pr-str sql)
          (is (= :multiple-statements (:reason (sql-tools/transpile-sql sql "postgres" "postgres"))))
          (is (= :multiple-statements (:reason (sql-tools/read-only-select-problem :postgres sql)))))))))

(deftest ^:parallel transpile-sql-parse-error-message-test
  (binding [sql-tools.settings/*parser-backend-override* :sqlglot]
    (testing "a parse error names the token and its place, without the parser's internals or terminal escapes"
      (is (= {:status        :error
              :error-message (str "Expected table name but got 'where'. Line 1, Col: 17.\n"
                                  "  select from where venues\n"
                                  "              ^^^^^")}
             (sql-tools/transpile-sql "select from where venues" "postgres" "postgres"))))))

(deftest ^:parallel transpile-sql-preserves-query-structure-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "Transpilation preserves query structure"
      (let [{:keys [status transpiled-sql]} (sql-tools/transpile-sql
                                             "SELECT a, b FROM t WHERE x > 1 ORDER BY a"
                                             "snowflake" "snowflake")]
        (is (= :success status))
        (is (str/includes? transpiled-sql "SELECT"))
        (is (str/includes? transpiled-sql "FROM"))
        (is (str/includes? transpiled-sql "WHERE"))
        (is (str/includes? transpiled-sql "ORDER BY"))))))

(deftest ^:parallel transpile-sql-pretty-formatting-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "Transpilation applies pretty formatting (newlines)"
      (let [{:keys [status transpiled-sql]} (sql-tools/transpile-sql "SELECT a,b,c FROM users WHERE id=1"
                                                                     "postgres" "postgres")]
        (is (= :success status))
        (is (str/includes? transpiled-sql "\n"))))))

(deftest ^:parallel transpile-sql-template-tags-skipped-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "SQL with Metabase template tags is skipped"
      (let [{:keys [status reason]} (sql-tools/transpile-sql "SELECT * FROM {{#42}} WHERE id = {{user_id}}"
                                                             "postgres" "postgres")]
        (is (= :skipped status))
        (is (= :contains-templates reason))))
    (testing "SQL with optional clause brackets is skipped"
      (let [{:keys [status reason]} (sql-tools/transpile-sql "SELECT * FROM users [[WHERE active = true]]"
                                                             "mysql" "mysql")]
        (is (= :skipped status))
        (is (= :contains-templates reason))))))

(deftest ^:parallel transpile-sql-missing-dialect-skipped-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "Nil dialects are skipped"
      (let [{:keys [status reason]} (sql-tools/transpile-sql "SELECT 1" nil nil)]
        (is (= :skipped status))
        (is (= :missing-dialect reason))))))

(deftest ^:parallel ^:mb/driver-tests validate-executable-stmt-test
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

(defn- placeholder-count
  [sql]
  (count (re-seq #"\?" sql)))

(deftest ^:parallel validate-executable-stmt-placeholder-cast-test
  (testing "queries with `?::` are parsed correctly"
    (doseq [sql ["SELECT ?::date"
                 "SELECT (?::date - x::date)"
                 "SELECT ?::text, ?::integer, ?::boolean FROM t WHERE x = ?"
                 "SELECT (?::date - CURRENT_DATE) AS diff"]]
      (let [{out-sql :sql :as result} (sql-tools/validate-executable-stmt :postgres sql "read")]
        (is (=? {:verdict :allowed :single-stmt? true :sql string?} result))
        (is (= (placeholder-count sql) (placeholder-count out-sql))))))
  (testing "a query with `?::` inside string literals are left untouched"
    (is (= {:verdict :allowed :single-stmt? true :sql "SELECT '?::date'"}
           (sql-tools/validate-executable-stmt :postgres "select '?::date'" "read"))))
  (testing "multi-statement queries with placeholder casts are still rejected"
    (are [sql] (=? {:verdict :disallowed :single-stmt? false}
                   (sql-tools/validate-executable-stmt :postgres sql "read"))
      "SELECT ?::date; DROP TABLE t"
      "SET ROLE NONE; SELECT ?::date")))

(deftest ^:parallel validate-executable-stmt-qdcolon-dialects-test
  (testing "databricks' native `expr?::type` try-cast operator is not split apart"
    (is (=? {:verdict :allowed :single-stmt? true :sql #"(?i).*TRY_CAST\(x AS DATE\).*"}
            (sql-tools/validate-executable-stmt :databricks "SELECT x?::date FROM t" "read")))))

(deftest ^:parallel validate-executable-stmt-large-literal-lists-test
  ;; A classification reads the ORIGINAL SQL, never a collapsed rewrite of it. A large but
  ;; ordinary literal list — the values a Number variable inlines for `IN ({{ids}})` — validates normally,
  ;; and a second statement nested in such a list is counted as a second statement however it is written,
  ;; because the parser sees the real input. Collapsing only guards, at a much higher threshold, against a
  ;; list so huge it would OOM GraalPy — those are refused outright rather than substituted.
  (testing "a large-but-under-ceiling literal list validates normally (the IN ({{ids}}) idiom)"
    (are [sql] (=? {:verdict :allowed :single-stmt? true :sql string?}
                   (sql-tools/validate-executable-stmt :postgres sql "read"))
      (str "SELECT x FROM (VALUES " (str/join ", " (repeat 105 "(1)")) ") AS t(x)")
      (str "SELECT x FROM t WHERE x IN (" (str/join ", " (range 105)) ")")
      (str "SELECT x FROM t WHERE (x, y) IN (" (str/join ", " (map #(format "(%d, %d)" % %) (range 105))) ")")
      (str "SELECT x FROM t WHERE x = ANY(ARRAY[" (str/join ", " (range 105)) "])")))
  (testing "a second statement alongside such a list is counted as a second statement"
    (let [base (str "SELECT x FROM t WHERE x IN (" (str/join ", " (range 105)) ")")]
      (are [sql] (=? {:verdict :disallowed}
                     (sql-tools/validate-executable-stmt :postgres sql "read"))
        (str "SELECT 1; " base)
        (str "SET ROLE none; " base)
        (str base "; SELECT 1")
        (str base "; SET ROLE none"))))
  (testing "a statement separator nested in a comment inside an oversized VALUES list is still counted"
    ;; a `--` comment can unbalance the JVM-side paren scan that decides whether to collapse a list; parsing
    ;; the original rather than the collapsed form, sqlglot counts two statements either way
    (let [sql (str "SELECT * FROM (VALUES " (str/join "," (repeat 101 "(1)"))
                   ",( -- ((\n 1 )) t ; SELECT 2 --)) t")]
      (is (=? {:verdict :disallowed}
              (sql-tools/validate-executable-stmt :postgres sql "read")))))
  (testing "a literal list beyond the ceiling comes back unchecked (memory guard), not parsed"
    (let [huge (str "SELECT x FROM t WHERE x IN (" (str/join "," (range 2500)) ")")]
      (is (= {:verdict :unknown, :reason "large-literal-list", :sql huge}
             (sql-tools/validate-executable-stmt :postgres huge "read")))
      (testing "and the gate, whose ceiling is far lower, says the same of a list over its own"
        (is (= {:verdict :unknown, :reason "large-literal-list", :sql huge}
               (sql-tools/classify-stmt :postgres huge "read"))))))
  (testing "a driver with no SQLGlot dialect cannot be validated for execution"
    ;; sqlglot would otherwise parse in its generic dialect and hand back a confident verdict plus a
    ;; generically-regenerated `:sql` string, which a caller that executes the `:sql` would go on to run.
    (is (= {:verdict :unknown, :reason "unknown-dialect", :sql "SELECT 1"}
           (sql-tools/validate-executable-stmt :h2 "SELECT 1" "read")))
    (testing "while the gate, which executes nothing, accepts the generic dialect"
      (is (=? {:verdict :allowed} (sql-tools/classify-stmt :h2 "SELECT 1" "read")))
      (is (true? (sql-tools/read-only-select? :h2 "SELECT 1"))))))

(deftest ^:parallel classify-stmt-length-cap-test
  (testing "the gate stops reading SQL past its length cap, however harmless"
    (let [padded (fn [n] (str "SELECT 1" (str/join (repeat (- n 8) " "))))
          limit  (* 16 1024)]
      (is (=? {:verdict :allowed} (sql-tools/classify-stmt :postgres (padded limit) "read")))
      (is (= {:verdict :unknown, :reason "too-long", :sql (padded (inc limit))}
             (sql-tools/classify-stmt :postgres (padded (inc limit)) "read")))))
  (testing "a caller that will execute the SQL has no length cap: long native queries are legitimate"
    (let [long-sql (str "SELECT 1 FROM t WHERE x = '" (str/join (repeat (* 32 1024) "a")) "'")]
      (is (=? {:verdict :allowed} (sql-tools/validate-executable-stmt :postgres long-sql "read"))))))

(deftest ^:parallel read-only-select?-test
  (doseq [driver [:postgres :mysql :h2]]
    (testing driver
      (testing "a single plain query is read-only"
        (are [sql] (true? (sql-tools/read-only-select? driver sql))
          "SELECT * FROM t"
          "WITH x AS (SELECT a FROM t) SELECT a, ROW_NUMBER() OVER (ORDER BY a) FROM x"
          "SELECT a FROM t UNION SELECT a FROM u INTERSECT SELECT a FROM v EXCEPT SELECT a FROM w"
          "SELECT * FROM (SELECT 1) s WHERE a IN (SELECT b FROM u)"
          "(SELECT 1)"
          "((SELECT a FROM t))"
          "SELECT 1;"
          "-- leading\nSELECT 1 -- trailing"
          "/* leading */ SELECT 1; -- trailing"))
      (testing "anything else is not"
        (are [sql] (false? (sql-tools/read-only-select? driver sql))
          "SELECT 1; DROP TABLE t"
          "SELECT 1; SELECT 2"
          "INSERT INTO t VALUES (1)"
          "UPDATE t SET a = 1"
          "DELETE FROM t"
          "MERGE INTO t USING u ON t.id = u.id WHEN MATCHED THEN UPDATE SET a = u.a"
          "TRUNCATE TABLE t"
          "CREATE TABLE t (a INT)"
          "DROP TABLE t"
          "ALTER TABLE t ADD COLUMN b INT"
          "GRANT SELECT ON t TO u"
          "CALL p()"
          "EXEC p"
          "EXECUTE p"
          "SET search_path TO x"
          "COPY t TO '/tmp/t'"
          "SELECT * INTO t2 FROM t"
          "WITH d AS (DELETE FROM t RETURNING *) SELECT * FROM d"
          "SELECT * FROM t FOR UPDATE"
          "SELECT * FROM t FOR SHARE"
          "SELECT ("
          ""
          ";")))))

(deftest ^:parallel read-only-select?-side-effects-test
  (testing "a SELECT that advances a sequence or takes locks through a table hint is not read-only"
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      :sqlserver "SELECT NEXT VALUE FOR dbo.seq"
      :sqlserver "SELECT * FROM t WITH (UPDLOCK)"
      :sqlserver "SELECT * FROM t WITH (ROWLOCK, XLOCK)"
      :postgres  "SELECT nextval('seq')"
      :postgres  "SELECT SETVAL('seq', 1)"
      :sqlserver "SELECT * FROM t (TABLOCKX)"
      :oracle    "SELECT seq.NEXTVAL FROM dual"
      :snowflake "SELECT seq.nextval"
      :snowflake "SELECT 1 FROM TABLE(GETNEXTVAL(seq))"))
  (testing "a SELECT that pipes rows through a program on the cluster is not read-only"
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      :sparksql   "SELECT TRANSFORM (a) USING 'cat' FROM t"
      :sparksql   "SELECT TRANSFORM (a, b) USING 'rm -rf /tmp/x' AS (c) FROM t"
      :databricks "SELECT TRANSFORM (a) USING 'cat' FROM t"
      :hive       "SELECT TRANSFORM (a) USING 'cat' FROM t"
      :sparksql   "SELECT * FROM (SELECT TRANSFORM (a) USING 'cat' FROM t) x"))
  (testing "a SELECT that calls a built-in function which locks, waits or changes the session is not read-only"
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      :postgres "SELECT pg_advisory_lock(42)"
      :postgres "SELECT pg_try_advisory_lock(42)"
      :postgres "SELECT pg_advisory_xact_lock_shared(42)"
      :postgres "SELECT pg_catalog.pg_advisory_unlock_all()"
      :postgres "SELECT set_config('search_path', 'x', false)"
      :postgres "SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
      :postgres "SELECT 1 WHERE pg_sleep(10) IS NULL"
      :postgres "SELECT dblink_connect('c', 'dbname=x')"
      :mysql    "SELECT GET_LOCK('x', 10)"
      :mysql    "SELECT RELEASE_ALL_LOCKS()"
      :mysql    "SELECT SLEEP(10)"
      :mysql    "SELECT BENCHMARK(1000000, MD5('x'))"
      :mysql    "SELECT SOURCE_POS_WAIT('binlog.000001', 4, 10)"))
  (testing "a SELECT that assigns a user variable changes the session, so it is not read-only"
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      :mysql "SELECT @x := 1"
      :mysql "SELECT @total := @total + a FROM t"
      :mysql "SELECT @x.y := 1"
      :mysql "(SELECT @x.y := 1)"))
  (testing "reading a sequence or a user variable, hinting a plain read, or naming a function argument is read-only"
    (are [driver sql] (true? (sql-tools/read-only-select? driver sql))
      :sqlserver "SELECT * FROM t WITH (NOLOCK)"
      :sqlserver "SELECT * FROM dbo.fn(1)"
      :postgres  "SELECT currval('seq')"
      :postgres  "SELECT lo_get(16384)"
      :mysql     "SELECT a FROM t WHERE b = @x"
      :postgres  "SELECT make_interval(days := 1)")))

(deftest ^:parallel read-only-select?-side-effect-function-test
  (testing "a SELECT that writes a Postgres large object is not read-only"
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      :postgres "SELECT lo_from_bytea(0, 'x')"
      :postgres "SELECT lo_put(16384, 0, 'x')"
      :postgres "SELECT lo_unlink(16384)"
      :postgres "SELECT lo_export(16384, '/tmp/x')"))
  (testing "a SELECT that waits or stops another session's work is not read-only"
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      :clickhouse "SELECT sleepEachRow(1) FROM numbers(100)"
      :snowflake  "SELECT SYSTEM$WAIT(10)"
      :snowflake  "SELECT SYSTEM$CANCEL_QUERY('01a2b3c4-0000-0000-0000-000000000000')"
      :snowflake  "SELECT SYSTEM$ABORT_SESSION(1234)"))
  (testing "a SELECT that runs a program, Java code or a request outside the database is not read-only"
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      :clickhouse "SELECT * FROM executable('script.sh', CSV, 'a Int32')"
      :sparksql   "SELECT reflect('java.lang.Thread', 'sleep', 10000L)"
      :databricks "SELECT java_method('java.lang.Thread', 'sleep', 10000L)"
      :databricks "SELECT http_request(conn => 'c', method => 'POST', path => '/')"
      :snowflake  "SELECT SYSTEM$SEND_EMAIL('i', 'a@b.c', 's', 'b')")))

(deftest ^:parallel read-only-select?-transaction-id-and-admin-function-test
  (testing "a SELECT that assigns a Postgres transaction id or writes to the write-ahead log is not read-only"
    (are [sql] (= {:reason :writes-or-locks, :detail nil} (sql-tools/read-only-select-problem :postgres sql))
      "SELECT txid_current()"
      "SELECT pg_current_xact_id()"
      "SELECT pg_logical_emit_message(true, 'p', 'x')"))
  (testing "a SELECT that administers the Postgres server or runs a MySQL UDF program is not read-only"
    (are [driver function sql] (= {:reason :session-function, :detail function}
                                  (sql-tools/read-only-select-problem driver sql))
      :postgres "pg_switch_wal"                     "SELECT pg_switch_wal()"
      :postgres "pg_create_logical_replication_slot" "SELECT pg_create_logical_replication_slot('s', 'pgoutput')"
      :postgres "pg_promote"                        "SELECT pg_promote()"
      :mysql    "sys_exec"                          "SELECT sys_exec('id')"
      :mysql    "sys_eval"                          "SELECT sys_eval('id')"
      :postgres "pg_export_snapshot"                "SELECT pg_export_snapshot()"
      :mysql    "load_file"                         "SELECT load_file('/etc/passwd')")))

(deftest ^:parallel read-only-select?-outside-the-database-test
  (testing "a SELECT that reads another server, a URL or a file through a table function is not read-only"
    (are [driver function sql] (= {:reason :session-function, :detail function}
                                  (sql-tools/read-only-select-problem driver sql))
      :clickhouse "url"              "SELECT * FROM url('http://h/x', CSV, 'a String')"
      :clickhouse "s3"               "SELECT * FROM s3('http://h/x', 'CSV')"
      :clickhouse "remote"           "SELECT * FROM remote('h:9000', db.t)"
      :clickhouse "remotesecure"     "SELECT * FROM remoteSecure('h:9440', db.t)"
      :clickhouse "mysql"            "SELECT * FROM mysql('h:3306', 'db', 't', 'u', 'p')"
      :clickhouse "postgresql"       "SELECT * FROM postgresql('h:5432', 'db', 't', 'u', 'p')"
      :clickhouse "file"             "SELECT * FROM file('x.csv', CSV)"
      :clickhouse "hdfs"             "SELECT * FROM hdfs('hdfs://h/x', 'CSV')"
      :clickhouse "azureblobstorage" "SELECT * FROM azureBlobStorage('c', 'x')"
      :clickhouse "jdbc"             "SELECT * FROM jdbc('ds', 't')"
      :clickhouse "odbc"             "SELECT * FROM odbc('ds', 't')"
      :clickhouse "cosn"             "SELECT * FROM cosn('http://h/x', 'CSV')"
      :clickhouse "oss"              "SELECT * FROM oss('http://h/x', 'CSV')"
      :clickhouse "hive"             "SELECT * FROM hive('thrift://h:9083', 'db', 't', 'a String', 'a')"
      :clickhouse "cluster"          "SELECT * FROM cluster('c', db.t)"
      :clickhouse "clusterallreplicas" "SELECT * FROM clusterAllReplicas('c', db.t)"))
  (testing "the same names are ordinary elsewhere"
    (are [driver sql] (true? (sql-tools/read-only-select? driver sql))
      :clickhouse "SELECT url FROM t"
      :postgres   "SELECT url('x')"
      :postgres   "SELECT * FROM \"x.csv\"")))

(deftest ^:parallel read-only-select?-sql-executing-function-test
  (testing "a SELECT that calls a function taking a SQL string to run is not read-only, whatever the string holds"
    ;; The parser reads the inner SQL as an opaque literal, so a write, a lock or a session change hidden in it
    ;; would otherwise pass. Refuse the wrapper itself.
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      :postgres  "SELECT query_to_xml('SELECT nextval(''s'')', true, false, '')"
      :postgres  "SELECT query_to_xml('SELECT pg_advisory_lock(4242)', true, false, '')"
      :postgres  "SELECT query_to_xml('SELECT set_config(''application_name'', ''x'', false)', true, false, '')"
      :postgres  "SELECT ts_stat('SELECT to_tsvector(nextval(''s'')::text)')"
      :postgres  "SELECT ts_rewrite('a'::tsquery, 'SELECT ''a''::tsquery, (''b''||nextval(''s''))::tsquery')"
      :postgres  "SELECT * FROM crosstab('DELETE FROM t RETURNING 1, 2') AS c(a int, b int)"
      :postgres  "SELECT dblink_exec('dbname=x', 'DELETE FROM t')"
      :postgres  "SELECT * FROM dblink('dbname=x', 'DELETE FROM t RETURNING id') AS r(id int)"
      :sqlserver "SELECT * FROM OPENQUERY(loop, 'DELETE FROM t')"
      :sqlserver "SELECT * FROM OPENROWSET('P', 's', 'DELETE FROM t')"
      :bigquery  "SELECT * FROM EXTERNAL_QUERY('c', 'DELETE FROM t')"
      :snowflake "SELECT * FROM TABLE(TO_QUERY('SELECT seq.NEXTVAL'))"
      :starburst "SELECT * FROM TABLE(system.query(query => 'SELECT pg_advisory_lock(1)'))"
      :starburst "SELECT * FROM TABLE(pg.system.query(query => 'DELETE FROM t'))"
      :athena    "SELECT * FROM TABLE(system.query(query => 'DELETE FROM t'))"))
  (testing "an ordinary read is still read-only"
    (are [driver sql] (true? (sql-tools/read-only-select? driver sql))
      :postgres  "SELECT id, name FROM t WHERE id = 5"
      :postgres  "SELECT * FROM generate_series(1, 10) g"
      :starburst "SELECT query FROM system.runtime.queries")))

(deftest ^:parallel read-only-select?-dynamic-function-call-test
  (testing "a SELECT that calls a function named through Snowflake's IDENTIFIER is not read-only, whatever it names"
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      :snowflake "SELECT IDENTIFIER('SYSTEM$CANCEL_QUERY')('01b2')"
      :snowflake "SELECT IDENTIFIER('SYSTEM$ABORT_SESSION')()"
      :snowflake "SELECT * FROM TABLE(IDENTIFIER('TO_QUERY')('SELECT seq.NEXTVAL'))"
      :snowflake "SELECT * FROM TABLE(IDENTIFIER('GETNEXTVAL')(seq))"
      :snowflake "SELECT a FROM t WHERE b IN (SELECT IDENTIFIER($fn)(1))"
      :snowflake "SELECT IDENTIFIER('my_udf')(a) FROM t"))
  (testing "IDENTIFIER used as a table or column name is still read-only"
    (are [driver sql] (true? (sql-tools/read-only-select? driver sql))
      :snowflake "SELECT * FROM IDENTIFIER('db.schema.t')"
      :snowflake "SELECT * FROM IDENTIFIER($t)"
      :snowflake "SELECT IDENTIFIER('a') FROM t WHERE IDENTIFIER('b') = 1")))

(deftest ^:parallel read-only-select?-hidden-sql-test
  (testing "SQL the database would run and the parser reads as something else is not read-only"
    (are [driver sql] (false? (sql-tools/read-only-select? driver sql))
      ;; SQL Server ends the SELECT at a statement word, with no semicolon
      :sqlserver "SELECT 1 FROM t EXEC('DROP TABLE x')"
      :sqlserver "SELECT * FROM t SHUTDOWN"
      :sqlserver "SELECT * FROM t WAITFOR DELAY '00:00:10'"
      :sqlserver "SELECT * FROM t REVERT"
      ;; MySQL runs the body of an executable comment, and reads -- as a comment only before whitespace
      :mysql     "SELECT * FROM t /*! FOR UPDATE */"
      :mysql     "SELECT 1 /*!50000 INTO OUTFILE '/tmp/x' */"
      :mysql     "SELECT id --1 FROM t FOR UPDATE"
      ;; both marks are refused inside a string literal too: MySQL can end a literal where the parser does not
      :mysql     "SELECT '--draft' FROM t"
      :mysql     "SELECT 'x\\' FROM t FOR UPDATE # '"
      :mysql     "SELECT 'it\\'s' FROM t"
      :mysql     "SELECT 'x\\' /*!50000 INTO OUTFILE \"/tmp/x\" */ -- '"))
  (testing "the same words and marks are allowed where the database reads them as the parser does"
    (are [driver sql] (true? (sql-tools/read-only-select? driver sql))
      :sqlserver "SELECT [update], 'drop it' FROM t ORDER BY 1 OFFSET 0 ROWS FETCH NEXT 5 ROWS ONLY"
      :sqlserver "SELECT CASE WHEN x = 1 THEN 'a' ELSE 'b' END FROM t"
      :mysql     "SELECT a - -1 FROM t"
      :mysql     "SELECT 'it''s', 'a\\\\b' FROM t"
      :postgres  "SELECT E'it\\'s'"
      :mysql     "SELECT a /* plain */ FROM t -- trailing"
      :postgres  "SELECT a --no space\n FROM t"
      :postgres  "SELECT 1 AS exec")))

(deftest ^:parallel read-only-select?-dash-comment-unicode-space-test
  (testing "-- before a non-ASCII space is not a comment on MySQL, so the text after it is refused"
    (doseq [space ["\u00a0" "\u2000" "\u2003" "\u200a" "\u3000" "\u0085" "\u2028"]]
      (testing (format "U+%04X" (int (first space)))
        (is (= {:reason :bare-dash-comment, :detail nil}
               (sql-tools/read-only-select-problem
                :mysql (str "select 1 --" space ", sleep(5)\nfrom (select 1 as `" space "`) t")))))))
  (testing "-- before ASCII whitespace or at the end of the text is a comment, and allowed"
    (are [sql] (true? (sql-tools/read-only-select? :mysql sql))
      "select 1 -- note\nfrom t"
      "select 1 --\nfrom t"
      "select 1 --\tnote\nfrom t"
      "select 1 -- note\r\nfrom t\r\n"
      "select 1 --")))

(deftest ^:parallel read-only-select?-lone-carriage-return-test
  (testing "a carriage return with no newline after it is refused: the parser ends a comment there, MySQL does not"
    (are [sql] (= {:reason :lone-carriage-return, :detail nil}
                  (sql-tools/read-only-select-problem :mysql sql))
      "select 1 -- x\r'\n, sleep(5) -- '"
      "select 1 # x\r'\n, sleep(5) -- '"
      "select 1\rfrom t")
    (doseq [driver [:postgres :sqlserver :h2 :snowflake :oracle]]
      (testing driver
        (are [sql] (false? (sql-tools/read-only-select? driver sql))
          "select 1 -- x\r'\n, sleep(5) -- '"
          "select 1\rfrom t"))))
  (testing "\\r\\n line endings are allowed"
    (doseq [driver [:mysql :postgres :sqlserver :h2]]
      (testing driver
        (is (true? (sql-tools/read-only-select? driver "select 1 -- note\r\nfrom t\r\nwhere 1 = 1\r\n")))))))

(deftest ^:parallel read-only-select?-tsql-alias-lock-hint-test
  (testing "a locking hint after a table alias, without WITH, is not read-only"
    (are [sql] (= {:reason :writes-or-locks, :detail nil}
                  (sql-tools/read-only-select-problem :sqlserver sql))
      "select * from dbo.t a (tablockx, holdlock)"
      "select * from t as a (xlock)"
      "select * from t join u b (updlock) on 1=1"
      "select * from t a (paglock)"
      "select * from t a (nolock, xlock)"
      "select * from t (rowlock)"
      "select * from t (paglock)"))
  (testing "a non-locking hint, and a derived table's column list, are read-only"
    (are [sql] (true? (sql-tools/read-only-select? :sqlserver sql))
      "select * from t a (nolock)"
      "select * from t as a (nolock)"
      "select * from t with (nolock)"
      "select * from t a with (nolock)"
      "select * from (select 1 as a) d(a)"
      "select * from (select 1 as xlock) d(xlock)"
      "select top 10 a.id, b.name from dbo.t a join dbo.u b on a.id = b.id where a.x > 1 order by a.id")))

(deftest ^:parallel read-only-select?-tsql-statement-word-in-token-test
  (testing "a statement word glued to a name by a character that is not part of a word is refused"
    (doseq [glue ["\u200b" "\u200c" "\u2060" "\ufeff"]]
      (testing (format "U+%04X" (int (first glue)))
        (is (= {:reason :statement-word, :detail "EXEC"}
               (sql-tools/read-only-select-problem :sqlserver (str "select * from t" glue "EXEC('select 1')")))))))
  (testing "a statement word inside a longer name is allowed"
    (are [sql] (true? (sql-tools/read-only-select? :sqlserver sql))
      "select executed_at, @exec_count, updated_by from t"
      "select [exec] from #temp_exec")))

(deftest ^:parallel read-only-select-problem-test
  (testing "SQL that is a read-only select has no problem"
    (is (nil? (sql-tools/read-only-select-problem :postgres "SELECT 1"))))
  (testing "SQL that is not one names the reason"
    (are [driver reason detail sql] (= {:reason reason, :detail detail}
                                       (sql-tools/read-only-select-problem driver sql))
      :postgres  :multiple-statements nil                "SELECT 1; SELECT 2"
      :postgres  :not-a-select        nil                "DELETE FROM t"
      :postgres  :writes-or-locks     nil                "SELECT * FROM t FOR UPDATE"
      :sparksql  :writes-or-locks     nil                "SELECT TRANSFORM (a) USING 'cat' FROM t"
      :postgres  :session-function    "pg_advisory_lock" "SELECT pg_advisory_lock(42)"
      :mysql     :session-function    "get_lock"         "SELECT GET_LOCK('x', 10)"
      :postgres  :sql-executing-function "query_to_xml"  "SELECT query_to_xml('SELECT pg_advisory_lock(1)', true, false, '')"
      :starburst :sql-executing-function "system.query"  "SELECT * FROM TABLE(system.query(query => 'SELECT 1'))"
      :snowflake :dynamic-function-call nil              "SELECT IDENTIFIER('f')(1)"
      :postgres  :unparseable         nil                "SELECT ("
      :sqlserver :statement-word      "EXEC"             "SELECT 1 FROM t exec('DROP TABLE x')"
      :mysql     :executable-comment  nil                "SELECT * FROM t /*! FOR UPDATE */"
      :mysql     :bare-dash-comment   nil                "SELECT id --1 FROM t"
      :mysql     :lone-carriage-return nil               "SELECT 1\rFROM t"
      :mysql     :backslash-quote     nil                "SELECT 'it\\'s' FROM t"
      :postgres  :unicode-identifier  nil                "SELECT U&\"pg_\\0073leep\"(10)"
      :postgres  :not-a-select        nil                "-- nothing here"
      :postgres  :large-literal-list  nil                (str "SELECT * FROM t WHERE id IN ("
                                                              (str/join "," (range 200)) ")"))))

(deftest ^:parallel read-only-select?-too-long-test
  (let [limit  (* 16 1024)
        padded (fn [length] (str "SELECT 1" (str/join (repeat (- length 8) " "))))
        nulls  (fn [n] (str "SELECT 1 FROM t WHERE x IN (" (str/join ", " (repeat n "NULL")) ")"))]
    (testing "SQL as long as the limit is checked"
      (is (nil? (sql-tools/read-only-select-problem :postgres (padded limit)))))
    (testing "SQL one character longer is refused, however harmless"
      (is (= {:reason :too-long, :detail nil}
             (sql-tools/read-only-select-problem :postgres (padded (inc limit))))))
    (testing "a list of NULLs is judged by its length alone"
      (is (true? (sql-tools/read-only-select? :postgres (nulls 150))))
      (is (= {:reason :too-long, :detail nil}
             (sql-tools/read-only-select-problem :postgres (nulls 20000)))))))

(deftest ^:parallel read-only-select?-large-literal-list-test
  (let [tuples (str/join ", " (repeat 105 "(1)"))]
    (testing "a second statement that literal-list stripping would fold into a comment is not missed"
      (is (false? (sql-tools/read-only-select?
                   :postgres
                   (str "SELECT 1 /* VALUES ( */; DROP TABLE t; /* ), " tuples " */")))))
    (testing "a literal list too large to parse whole is refused rather than parsed stripped"
      (is (false? (sql-tools/read-only-select? :postgres (str "SELECT x FROM (VALUES " tuples ") AS v(x)")))))))

(deftest ^:parallel read-only-select?-druid-test
  (testing "a Druid SELECT is read in the dialect sqlglot registers for Druid"
    (is (true? (sql-tools/read-only-select? :druid-jdbc "SELECT __time, COUNT(*) FROM wikipedia GROUP BY 1")))))

(deftest ^:parallel ^:mb/driver-tests validate-query-union-reads-cte-of-its-with-clause-test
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

;;; -------------------------------------------------- join-steps --------------------------------------------------

(deftest join-steps-names-sources-test
  (mt/test-driver :h2
    (binding [sql-tools.settings/*parser-backend-override* :sqlglot]
      (testing "a table source is named for the driver, and any other source has no table"
        (let [query (lib/native-query (mt/metadata-provider)
                                      (str "with c as (select 1 as id) select o.id from orders o "
                                           "left join people p on p.id = o.user_id "
                                           "join c on c.id = o.id"))]
          (is (=? {:from  {:source :table, :table "ORDERS", :alias "O"}
                   :steps [{:source :table, :table "PEOPLE", :alias "P", :strategy :left-join}
                           {:source :cte, :table nil, :alias "C", :strategy :inner-join}]}
                  (sql-tools/join-steps driver/*driver* query))))))))

(deftest join-steps-with-the-macaw-backend-test
  (mt/test-driver :h2
    (binding [sql-tools.settings/*parser-backend-override* :macaw]
      (let [steps #(sql-tools/join-steps driver/*driver* (lib/native-query (mt/metadata-provider) %))]
        (testing "the steps are built from Macaw's AST, with the matched count of an outer join from its condition"
          (is (=? {:from  {:source :table, :table "ORDERS", :alias "O"}
                   :steps [{:source   :table
                            :table    "PEOPLE"
                            :alias    "P"
                            :strategy :left-join
                            :sql      #"(?i)SELECT COUNT\(\*\), COUNT\(CASE WHEN .* THEN 1 END\) FROM .*LEFT JOIN.*"}]}
                  (steps "select o.id from orders o left join people p on p.id = o.user_id"))))
        (testing "a subquery source is refused"
          (is (= {:unsupported :unsupported-source}
                 (steps "select 1 from orders o join (select 1 as id) d on d.id = o.id"))))
        (testing "SQL Macaw cannot parse is refused"
          (is (= {:unsupported :unparseable}
                 (steps "select from where"))))))))

(deftest join-steps-without-a-sqlglot-dialect-test
  (mt/test-driver :h2
    (binding [sql-tools.settings/*parser-backend-override* :sqlglot]
      (testing "a driver whose name is no sqlglot dialect is read in the default dialect"
        (mt/with-dynamic-fn-redefs [sql-tools.sqlglot/driver->dialect (constantly "not-a-dialect")]
          (let [query (lib/native-query (mt/metadata-provider)
                                        "select o.id from orders o join people p on p.id = o.user_id")]
            (is (=? {:steps [{:strategy :inner-join
                              :sql      "SELECT COUNT(*) AS n FROM orders AS o JOIN people AS p ON p.id = o.user_id"}]}
                    (sql-tools/join-steps :h2 query)))))))))

(deftest join-steps-parser-failure-is-not-retried-test
  (mt/test-driver :h2
    (binding [sql-tools.settings/*parser-backend-override* :sqlglot]
      (testing "a failure other than an unknown dialect propagates, with no second call in the default dialect"
        (let [dialects (atom [])]
          (mt/with-dynamic-fn-redefs [sql-tools.sqlglot/driver->dialect (constantly "postgres")
                                      sql-parsing/join-steps            (fn [_parser dialect _sql]
                                                                          (swap! dialects conj dialect)
                                                                          (throw (ex-info "timed out" {})))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"timed out"
                                  (sql-tools/join-steps :h2 (lib/native-query (mt/metadata-provider) "select 1"))))
            (is (= ["postgres"] @dialects))))))))
