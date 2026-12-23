(ns metabase.sql-parsing.mutate-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [are deftest is testing]]
   [metabase.sql-parsing.core :as sql-parsing]
   [metabase.sql-parsing.sqlglot-java.ast :as ast]
   [metabase.sql-parsing.sqlglot-java.mutate :as mutate]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]))

(set! *warn-on-reflection* true)

(defn- change
  "The lines that `diff` removes and the lines it adds, trimmed."
  [diff]
  (let [lines (drop 2 (str/split-lines diff))
        side  (fn [prefix] (into [] (comp (filter #(str/starts-with? % prefix)) (map #(str/trim (subs % 1)))) lines))]
    [(side "-") (side "+")]))

(defn- mutant
  "The mutant of `sql`, in Postgres, with `id`."
  [sql id]
  (some #(when (= id (:id %)) %) (:mutants (sql-parsing/mutants "postgres" sql 100))))

(defn- one-line
  "`sql` with each run of whitespace as one space."
  [sql]
  (str/replace sql #"\s+" " "))

(defn- operator-sqls
  "The SQL of each mutant of `sql` that `operator` makes, in `dialect` or else Postgres, on one line."
  ([operator sql]
   (operator-sqls "postgres" operator sql))
  ([dialect operator sql]
   (into []
         (comp (filter #(= operator (:operator %))) (map (comp one-line :sql)))
         (:mutants (sql-parsing/mutants dialect sql 100)))))

(deftest ^:parallel operators-test
  (testing "each operator makes its one edit, which the diff shows"
    (are [sql id removed added] (= [removed added] (change (:diff (mutant sql id))))
      "SELECT a FROM t WHERE x > 0"           "comparison-boundary@7" ["x > 0"] ["x >= 0"]
      "SELECT a FROM t WHERE x > 0"           "shift-number@10"       ["x > 0"] ["x > 1"]
      "SELECT a FROM t WHERE x > 0"           "drop-where@6"          ["WHERE" "x > 0"] []
      "SELECT a FROM t WHERE x = 1 OR y <> 2" "comparison-flip@8"     ["x = 1 OR y <> 2"] ["x <> 1 OR y <> 2"]
      "SELECT a FROM t WHERE x = 1 OR y <> 2" "or-to-and@7"           ["x = 1 OR y <> 2"] ["x = 1 AND y <> 2"]
      "SELECT a FROM t WHERE x IS NULL AND NOT y" "and-to-or@7"       ["x IS NULL AND NOT y"] ["x IS NULL OR NOT y"]
      "SELECT a FROM t WHERE x IS NULL AND NOT y" "drop-conjunct@7.0" ["x IS NULL AND NOT y"] ["NOT y"]
      "SELECT a FROM t WHERE x IS NULL AND NOT y" "is-null-flip@8"    ["x IS NULL AND NOT y"] ["x IS NOT NULL AND NOT y"]
      "SELECT a FROM t WHERE x IS NULL AND NOT y" "drop-not@12"       ["x IS NULL AND NOT y"] ["x IS NULL AND y"]
      "SELECT a FROM t WHERE x IS NOT NULL"   "is-null-flip@7"        ["x IS NOT NULL"] ["x IS NULL"]
      "SELECT COALESCE(a, 0) + b FROM t"      "drop-coalesce@2"       ["COALESCE(a, 0) + b"] ["a + b"]
      "SELECT COALESCE(a, 0) + b FROM t"      "arithmetic-swap@1"     ["COALESCE(a, 0) + b"] ["COALESCE(a, 0) - b"]
      "SELECT a FROM t LEFT JOIN u ON u.id = t.id AND u.k = t.k" "join-type@6"    ["LEFT JOIN u"] ["JOIN u"]
      "SELECT a FROM t LEFT JOIN u ON u.id = t.id AND u.k = t.k" "widen-join@9.1" ["ON u.id = t.id AND u.k = t.k"] ["ON u.id = t.id"]
      "SELECT a FROM t JOIN u ON u.id = t.id" "join-type@6"           ["JOIN u"] ["LEFT JOIN u"]
      "SELECT MIN(a), SUM(c), COUNT(d) FROM t" "aggregate-swap@1"     ["MIN(a),"] ["MAX(a),"]
      "SELECT MIN(a), SUM(c), COUNT(d) FROM t" "aggregate-swap@4"     ["SUM(c),"] ["AVG(c),"]
      "SELECT MIN(a), SUM(c), COUNT(d) FROM t" "aggregate-swap@7"     ["COUNT(d)"] ["COUNT(DISTINCT d)"]
      "SELECT DISTINCT a FROM t"              "drop-distinct@0"       ["SELECT DISTINCT"] ["SELECT"]
      "SELECT COUNT(DISTINCT e) FROM t"       "drop-distinct@1"       ["COUNT(DISTINCT e)"] ["COUNT(e)"]
      "SELECT k, j FROM t UNION ALL SELECT 1, 2" "union-flip@0"       ["UNION ALL"] ["UNION"]))
  (testing "dropping a GROUP BY key reads its column as MIN of itself, under its own name"
    (is (= (str "SELECT\n  MIN(k) AS k,\n  j,\n  COUNT(*)\nFROM t\nGROUP BY\n  j")
           (:sql (mutant "SELECT k, j, COUNT(*) FROM t GROUP BY k, j" "drop-group-key@10.0")))))
  (testing "a key read by a select-list item that is neither a column nor aliased is not dropped, since the database
            names that column and its MIN would get another name"
    (are [sql ids] (= ids (into [] (comp (filter #(= "drop-group-key" (:operator %))) (map :id))
                                (:mutants (sql-parsing/mutants "postgres" sql 100))))
      "SELECT a, b + 1 FROM t GROUP BY a, b + 1"                                ["drop-group-key@10"]
      ;; The parser names it `YEAR`; Postgres names it `extract`.
      "SELECT EXTRACT(year FROM d), COUNT(*) FROM t GROUP BY EXTRACT(year FROM d)" []
      "SELECT b + 1 AS c, COUNT(*) FROM t GROUP BY b + 1"                       ["drop-group-key@12"])))

(deftest ^:parallel conjunct-chain-test
  (testing "a chain of ANDs drops each conjunct once, whatever the nesting of its ANDs"
    (let [ms (:mutants (sql-parsing/mutants "postgres" "SELECT a FROM t WHERE x = 1 AND y = 2 AND z = 3" 100))]
      (is (= [["x = 1 AND y = 2 AND z = 3"] ["y = 2 AND z = 3"]
              ["x = 1 AND y = 2 AND z = 3"] ["x = 1 AND z = 3"]
              ["x = 1 AND y = 2 AND z = 3"] ["x = 1 AND y = 2"]]
             (into [] (comp (filter #(= "drop-conjunct" (:operator %))) (mapcat (comp change :diff))) ms))))))

(deftest ^:parallel ids-are-stable-test
  (let [sql "SELECT a FROM t LEFT JOIN u ON u.id = t.id WHERE x > 0 AND y IS NULL"
        ids (mapv :id (:mutants (sql-parsing/mutants "postgres" sql 100)))]
    (testing "the same SQL gives the same mutants in the same order"
      (is (= (sql-parsing/mutants "postgres" sql 100) (sql-parsing/mutants "postgres" sql 100))))
    (testing "an id is the operator and the pre-order index of the node it edits"
      (is (every? #(re-matches #"[a-z-]+@\d+(\.\d+)?" %) ids))
      (is (= (count ids) (count (distinct ids)))))))

(deftest ^:parallel cap-test
  (let [sql "SELECT MIN(a), MAX(b), SUM(c) FROM t WHERE x > 0 AND y > 1"
        all (sql-parsing/mutants "postgres" sql 100)
        cap (sql-parsing/mutants "postgres" sql 4)]
    (testing "over the cap, mutants are taken round-robin across operators, in order"
      (is (< 4 (:total all)))
      (is (= (:total all) (:total cap)))
      (is (= 4 (count (:mutants cap))))
      (is (= 4 (count (distinct (map :operator (:mutants cap))))))
      (is (= (take 4 (:mutants all)) (:mutants cap))))))

(deftest ^:parallel render-stops-at-the-cap-test
  (testing "rendering stops once the cap's number of mutants is made, though the query allows more edits"
    (let [renders (atom 0)
          pretty  (dynamic-redefs/original-fn #'ast/pretty-sql)
          sql     "SELECT MIN(a), MAX(b), SUM(c) FROM t WHERE x > 0 AND y > 1 AND z < 2 OR w = 3"]
      (dynamic-redefs/with-dynamic-fn-redefs [ast/pretty-sql (fn [tree dialect]
                                                               (swap! renders inc)
                                                               (pretty tree dialect))]
        (let [{:keys [total mutants]} (mutate/mutants "postgres" sql 3)]
          (is (< 10 total))
          (is (= 3 (count mutants)))
          (testing "the original and the three mutants"
            (is (= 4 @renders))))))))

(deftest ^:parallel unified-diff-test
  (testing "two changes far apart make two hunks, each with one line of context"
    (is (= (str/join "\n" ["--- original" "+++ mutant"
                           "@@ -1,2 +1,2 @@" "-a" "+A" " b"
                           "@@ -4,2 +4,2 @@" " d" "-e" "+E"])
           (mutate/unified-diff "a\nb\nc\nd\ne" "A\nb\nc\nd\nE"))))
  (testing "a removed line"
    (is (= (str/join "\n" ["--- original" "+++ mutant" "@@ -1,3 +1,2 @@" " a" "-b" " c"])
           (mutate/unified-diff "a\nb\nc" "a\nc")))))

(deftest ^:parallel errors-test
  (testing "SQL that does not parse is a parse error"
    (is (sql-parsing/parse-error? (try (sql-parsing/mutants "postgres" "SELECT FROM WHERE (" 30)
                                       (catch Exception e e)))))
  (testing "more than one statement is refused"
    (is (re-find #"one statement" (try (sql-parsing/mutants "postgres" "SELECT 1; SELECT 2" 30)
                                       (catch Exception e (ex-message e)))))))

(deftest ^:parallel statement-type-is-kept-test
  (testing (str "of SQL that changes no database at its top level, the SQL as printed and each mutant are one statement "
                "of the same type, so a data test, which refuses SQL that does by that type, refuses none of them")
    (doseq [[dialect sqls] {"postgres" ["SELECT DISTINCT COALESCE(b, 0) AS c FROM t LEFT JOIN u ON u.id = t.id WHERE a > 1 AND NOT d"
                                        "WITH d AS (DELETE FROM t WHERE x > 0 RETURNING a) SELECT a FROM d WHERE a <> 1"
                                        "(SELECT a FROM t WHERE x > 0) UNION ALL (SELECT 1)"
                                        "(SELECT a FROM t WHERE x > 0)"
                                        "SELECT a INTO made FROM t WHERE x > 0"]
                            "mysql"    ["SELECT a, COUNT(*) FROM t WHERE x > 0 GROUP BY a"]}
            sql            sqls
            :let           [{:keys [original mutants]} (sql-parsing/mutants dialect sql 100)]
            backend        [:sqlglot :sqlglot-java]]
      (testing (str backend " " dialect ": " sql)
        (let [types (partial sql-parsing/statement-types (sql-parsing/parser backend) dialect)]
          (is (seq mutants))
          (is (= #{(types sql)}
                 (into #{(types original)} (map (comp types :sql)) mutants))))))))

(defn- operators-of
  "The operators of the mutants of `sql`, in Postgres."
  [sql]
  (into #{} (map :operator) (:mutants (sql-parsing/mutants "postgres" sql 100))))

(deftest ^:parallel positions-are-not-shifted-test
  (testing "a number that names a select-list position in ORDER BY or GROUP BY is not shifted"
    (are [sql] (not (contains? (operators-of sql) "shift-number"))
      "SELECT a, b FROM t ORDER BY 1"
      "SELECT a, COUNT(*) AS n FROM t GROUP BY 1"
      "SELECT a, b FROM t ORDER BY (1)"
      "SELECT a, COUNT(*) AS n FROM t GROUP BY (1)"
      "SELECT a, b, COUNT(*) AS n FROM t GROUP BY ROLLUP (1, 2)"
      "SELECT a, b, COUNT(*) AS n FROM t GROUP BY CUBE (1, 2)"
      "SELECT a, b, COUNT(*) AS n FROM t GROUP BY GROUPING SETS ((1), (2))"
      "SELECT DISTINCT ON (1) a, b FROM t"))
  (testing "a number in an expression of ORDER BY or GROUP BY is"
    (is (= ["SELECT a FROM t ORDER BY a + 2"] (operator-sqls "shift-number" "SELECT a FROM t ORDER BY a + 1")))))

(deftest ^:parallel long-and-chain-test
  (testing "SQL that parses gets its mutants, however many conditions its WHERE has"
    (doseq [n [100 10000]]
      (testing n
        (is (= 3 (count (:mutants (sql-parsing/mutants
                                   "postgres"
                                   (str "SELECT a FROM t WHERE " (str/join " AND " (map #(str "c" % " > " %)
                                                                                        (range n))))
                                   3)))))))))

(deftest ^:parallel mutation-that-renders-as-the-original-is-left-out-test
  (testing "a mutation that renders as `:original` is counted in `:total` and is not among `:mutants`"
    ;; `drop-where` changes nothing in the WHERE of a FILTER.
    (let [{:keys [original total mutants]}
          (sql-parsing/mutants
           "postgres"
           "SELECT COUNT(*) FILTER (WHERE x > 1 AND y) AS n, SUM(x) FILTER (WHERE y) AS s FROM t"
           100)]
      (is (= 8 total))
      (is (= 6 (count mutants)))
      (is (= [] (filter #(= original (:sql %)) mutants))))))

(deftest ^:parallel original-keeps-string-literals-test
  (testing "`:original` holds each string as the SQL does, of any kind and with any escape"
    (are [literal] (= (str "SELECT " literal " AS a, 'tail' AS b FROM t")
                      (one-line (:original (sql-parsing/mutants
                                            "postgres" (str "SELECT " literal " AS a, 'tail' AS b FROM t") 1))))
      "'it''s'"
      "'a\\\\'"
      "E'\\n'"
      "E'a\\'b'"
      "E'a\\\\'"
      "E'x\\\\y'"
      "E'\\\\d+'"
      "E'\\\\\\\\'"
      "E'\\\\\\''"
      "$$a'b$$"
      "U&'d\\0061t'"
      "U&'d!0061t' UESCAPE '!'"
      "N'abc'"
      ;; A number in Postgres, which the parser would write as a bit string.
      "0x1F"
      ;; After a character outside the Basic Multilingual Plane.
      "'🐦', E'\\\\'"
      ;; The parser rewrites the formats that it knows.
      "TO_CHAR(d, '\"Added\" YYYY')"
      "TO_CHAR(n, 'FM9999.00 \"dollars\"')"
      "TO_CHAR(d, 'iyyy-iw')"
      "TO_CHAR(d, '%Y-%m')"
      "DATE_TRUNC('month', d)"
      "INTERVAL '1 day'"))
  (testing "so does every mutant, for the strings that it keeps"
    (is (= ["SELECT a FROM t WHERE b <> E'x\\\\y' AND c >= 1"]
           (operator-sqls "comparison-boundary" "SELECT a FROM t WHERE b <> E'x\\\\y' AND c > 1")))
    (is (= ["SELECT a FROM t WHERE c = 'y'"]
           (take 1 (operator-sqls "drop-conjunct" "SELECT a FROM t WHERE b = 'x' AND c = 'y'"))))
    (testing "and a key that is written twice is still one key"
      (is (= ["SELECT MIN(TO_CHAR(d, 'yyyy')) AS y, COUNT(*) AS n FROM t"]
             (operator-sqls "drop-group-key"
                            "SELECT TO_CHAR(d, 'yyyy') AS y, COUNT(*) AS n FROM t GROUP BY TO_CHAR(d, 'yyyy')"))))))

(deftest ^:parallel string-that-the-parser-reads-test
  (testing "a string that the parser has to read keeps its meaning, also beside the same string in another place"
    (are [sql rendered] (= rendered (one-line (:original (sql-parsing/mutants "postgres" sql 1))))
      "SELECT date_part('month', d) AS a, date_trunc('month', d) AS b, to_char(d, 'month') AS c FROM t"
      "SELECT EXTRACT(MONTH FROM d) AS a, DATE_TRUNC('month', d) AS b, TO_CHAR(d, 'month') AS c FROM t"
      "SELECT INTERVAL '3' month AS a FROM t"
      "SELECT INTERVAL '3 MONTH' AS a FROM t"))
  (testing "a string that the parser adds is no reason to refuse"
    (are [dialect sql rendered] (= rendered (one-line (:original (sql-parsing/mutants dialect sql 1))))
      "mysql"      "SELECT GROUP_CONCAT(a) AS x, 'y' AS b FROM t"
      "SELECT GROUP_CONCAT(a SEPARATOR ',') AS x, 'y' AS b FROM t"
      "mysql"      "SELECT a AS \"Total\", 'y' AS b FROM t"        "SELECT a AS `Total`, 'y' AS b FROM t"
      "mysql"      "SELECT a FROM \"v\" WHERE b = 'y'"          "SELECT a FROM `v` WHERE b = 'y'"
      "mysql"      "SELECT SPACE(3) AS x, 'y' AS b FROM t"        "SELECT REPEAT(' ', 3) AS x, 'y' AS b FROM t"
      "tsql"       "SELECT SPACE(3) AS x, 'y' AS b FROM t"        "SELECT REPLICATE(' ', 3) AS x, 'y' AS b FROM t"
      "tsql"       "SELECT FORMAT(d, '\"Month\" MM') AS x FROM t" "SELECT FORMAT(d, '\"Month\" MM') AS x FROM t"
      "clickhouse" "SELECT toStartOfMonth(d) AS x, 'y' AS b FROM t" "SELECT dateTrunc('MONTH', d) AS x, 'y' AS b FROM t"
      ;; Date units, as the first argument of a date function.
      "clickhouse" "SELECT dateDiff('day', c, d) AS x FROM t"     "SELECT DATE_DIFF(DAY, c, d) AS x FROM t"
      "postgres"   "SELECT date_part('milliseconds', d) AS x FROM t" "SELECT EXTRACT(MILLISECONDS FROM d) AS x FROM t"
      "clickhouse" "SELECT date_diff('day', c, d) AS x FROM t"    "SELECT DATE_DIFF(DAY, c, d) AS x FROM t"
      "postgres"   "SELECT date_part('months', d) AS x FROM t"    "SELECT EXTRACT(MONTHS FROM d) AS x FROM t"
      "redshift"   "SELECT DATEADD('day', 1, d) AS x FROM t"      "SELECT DATEADD(DAY, 1, d) AS x FROM t"
      "redshift"   "SELECT DATEDIFF('day', c, d) AS x FROM t"     "SELECT DATEDIFF(DAY, c, d) AS x FROM t"
      "mysql"      "SELECT JSON_EXTRACT(a, '$.b') AS x FROM t"    "SELECT JSON_EXTRACT(a, '$.b') AS x FROM t"))
  (testing "the parser may swap the arguments of a function that holds two strings"
    (are [dialect sql] (:original (sql-parsing/mutants dialect sql 1))
      "postgres" "SELECT trim(coalesce(s, ''), '\"') AS a FROM t"
      "postgres" "SELECT strpos(coalesce(s, ''), 'y') AS a FROM t"
      "mysql"    "SELECT INSTR(COALESCE(s, ''), 'a') AS a FROM t"))
  (testing "SQL that the parser would write without one of its strings gets no mutants"
    (are [dialect sql] (thrown-with-msg? Exception #"cannot be written with the same string literals"
                                         (mutate/mutants dialect sql 3))
      ;; The parser writes the second string without its quotes, which makes it a subtraction.
      "postgres" "SELECT date_bin('15 minutes', d, '2001-01-01') AS a FROM t"
      ;; The parser drops the string; the FROM of the query is not it, nor would a unit outside a date function be.
      "postgres" "SELECT INITCAP(a, 'from') AS b FROM t"
      "postgres" "SELECT INITCAP(a, 'day') AS b, DAY FROM t"
      ;; Nor is a quoted name with the text of a dropped flag, wherever the flag stands, or of a string that lost its
      ;; quotes.
      "postgres" "SELECT \"i\".id FROM people AS \"i\" WHERE \"i\".id > 0 AND NOT regexp_like(\"i\".name, 'ANN', 'i')"
      "postgres" "SELECT a FROM t WHERE regexp_like(string => a, pattern => 'X', flags => 'i') ORDER BY \"i\""
      "postgres" "SELECT date_bin('15 minutes', d, '2001-01-01') AS \"2001-01-01\" FROM t"
      ;; Nor is a string that the parser adds.
      "mysql" "SELECT to_char(a, ',') AS v, GROUP_CONCAT(b) AS w FROM t"
      ;; Not a unit of the list, and not a function of the list.
      "postgres" "SELECT date_part('mon', d) AS b FROM t"
      "clickhouse" "SELECT dateSub('day', 1, d) AS b FROM t"
      ;; One escape or bit string on two lines, whose second part the parser takes for a string of its own.
      "postgres" "SELECT E'a'\n'b\\\\c' AS b FROM t"
      "postgres" "SELECT E'a' -- note\n'b\\\\c' AS b FROM t"
      "postgres" "SELECT B'1'\n'0' AS b FROM t"))
  (testing "nor does SQL that holds the character of the placeholders"
    (is (thrown-with-msg? Exception #"U\+E000" (mutate/mutants "postgres" "SELECT '\uE000' AS a FROM t" 3)))))

(deftest ^:parallel recursive-with-is-not-edited-test
  (testing "no edit is made inside a recursive WITH, where it can make a query that never ends"
    (are [dialect sql] (= ["SELECT n FROM s"
                           "SELECT n FROM s WHERE n >= 1"
                           "SELECT n FROM s WHERE n > 2"]
                          (map #(second (re-find #"(?s)5 ?\) (SELECT n.*)" (one-line (:sql %))))
                               (:mutants (sql-parsing/mutants dialect sql 100))))
      "postgres"   "WITH RECURSIVE s AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM s WHERE n < 5) SELECT n FROM s WHERE n > 1"
      "mysql"      "WITH RECURSIVE s AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM s WHERE n < 5) SELECT n FROM s WHERE n > 1"
      "clickhouse" "WITH RECURSIVE s AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM s WHERE n < 5) SELECT n FROM s WHERE n > 1"
      "redshift"   "WITH RECURSIVE s(n) AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM s WHERE n < 5) SELECT n FROM s WHERE n > 1"
      ;; SQL Server has no RECURSIVE: a query that reads its own name is recursive.
      "tsql"       "WITH S AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM s WHERE n < 5) SELECT n FROM s WHERE n > 1"))
  (testing "a plain WITH is edited, also one that has the name of the table it reads"
    (are [dialect sql] (= ["n >= 1" "n > 2"]
                          (keep #(second (re-find #"WHERE (n [^)]*?) ?\)" (one-line (:sql %))))
                                (:mutants (sql-parsing/mutants dialect sql 100))))
      "postgres" "WITH s AS (SELECT n FROM s WHERE n > 1) SELECT n FROM s"
      "tsql"     "WITH s AS (SELECT n FROM dbo.s WHERE n > 1) SELECT n FROM s")))

(deftest ^:parallel one-edit-in-the-text-test
  (testing "a mutant's SQL has the one edit and no other change"
    (are [dialect operator sql mutated] (= mutated (operator-sqls dialect operator sql))
      ;; What leaves a COALESCE keeps its own operands.
      "postgres" "drop-coalesce" "SELECT p - COALESCE(d + c, 0) AS x FROM t"      ["SELECT p - (d + c) AS x FROM t"]
      "postgres" "drop-coalesce" "SELECT NOT COALESCE(a OR b, c) AS x FROM t"     ["SELECT NOT (a OR b) AS x FROM t"]
      "postgres" "drop-coalesce" "SELECT COALESCE(a IN (1), c) = d AS x FROM t"   ["SELECT (a IN (1)) = d AS x FROM t"]
      "postgres" "drop-coalesce" "SELECT COALESCE(NOT a, c) = d AS x FROM t"      ["SELECT (NOT a) = d AS x FROM t"]
      "postgres" "drop-coalesce" "SELECT x || COALESCE(j -> 'a', y) AS x FROM t"  ["SELECT x || (j -> 'a') AS x FROM t"]
      "postgres" "drop-coalesce" "SELECT c - COALESCE(date_add(a, INTERVAL '1 day'), b) AS x FROM t"
      ["SELECT c - (a + INTERVAL '1 day') AS x FROM t"]
      "postgres" "drop-coalesce" "SELECT p - COALESCE(d, 0) AS x FROM t"          ["SELECT p - d AS x FROM t"]
      "postgres" "drop-coalesce" "SELECT p - COALESCE(SUM(d), 0) AS x FROM t"     ["SELECT p - SUM(d) AS x FROM t"]
      "postgres" "drop-coalesce" "SELECT p - COALESCE((d + c), 0) AS x FROM t"    ["SELECT p - (d + c) AS x FROM t"]
      ;; A division is not cast.
      "postgres"   "arithmetic-swap" "SELECT (a * b) % c AS x FROM t"             ["SELECT (a / b) % c AS x FROM t"]
      "redshift"   "arithmetic-swap" "SELECT a * b AS x FROM t"                   ["SELECT a / b AS x FROM t"]
      "tsql"       "arithmetic-swap" "SELECT a * b AS x FROM t"                   ["SELECT a / b AS x FROM t"]
      "mysql"      "arithmetic-swap" "SELECT a * b AS x FROM t"                   ["SELECT a / b AS x FROM t"]
      "clickhouse" "arithmetic-swap" "SELECT a * b AS x FROM t"                   ["SELECT a / b AS x FROM t"]
      "mysql"      "arithmetic-swap" "SELECT CAST(a AS SIGNED) * CAST(b AS SIGNED) AS x FROM t"
      ["SELECT CAST(a AS SIGNED) / CAST(b AS SIGNED) AS x FROM t"]
      "clickhouse" "arithmetic-swap" "SELECT CAST(a AS Int32) * CAST(b AS Int32) AS x FROM t"
      ["SELECT CAST(a AS Int32) / CAST(b AS Int32) AS x FROM t"]
      ;; COUNT_BIG stays one.
      "tsql" "aggregate-swap" "SELECT COUNT_BIG(a) AS x FROM t"          ["SELECT COUNT_BIG(DISTINCT a) AS x FROM t"]
      "tsql" "drop-distinct"  "SELECT COUNT_BIG(DISTINCT a) AS x FROM t" ["SELECT COUNT_BIG(a) AS x FROM t"]
      ;; A join of another kind keeps it, so its side is not edited.
      "clickhouse" "join-type" "SELECT a FROM t LEFT ANTI JOIN u ON u.id = t.id" []
      "clickhouse" "join-type" "SELECT a FROM t LEFT ANY JOIN u ON u.id = t.id"  []
      "clickhouse" "join-type" "SELECT a FROM t ASOF JOIN u ON u.id = t.id AND u.d < t.d" []
      ;; Nor is the only key of a GROUP BY that has more than its keys.
      "mysql"      "drop-group-key" "SELECT a, COUNT(*) AS n FROM t GROUP BY a WITH ROLLUP" []
      "clickhouse" "drop-group-key" "SELECT a, COUNT(*) AS n FROM t GROUP BY a WITH TOTALS" []
      "tsql"       "drop-group-key" "SELECT a, COUNT(*) AS n FROM t GROUP BY a WITH CUBE"   []
      "mysql"      "drop-group-key" "SELECT a, COUNT(*) AS n FROM t GROUP BY a, b WITH ROLLUP"
      ["SELECT MIN(a) AS a, COUNT(*) AS n FROM t GROUP BY b WITH ROLLUP"])))

(deftest ^:parallel edits-of-the-docstring-test
  (testing "an aggregate, a number and a GROUP BY key are edited as the docstring of `mutants` says"
    (are [operator sql mutated] (= mutated (operator-sqls operator sql))
      "aggregate-swap" "SELECT SUM(a) AS v FROM t"                         ["SELECT AVG(a) AS v FROM t"]
      "aggregate-swap" "SELECT AVG(a) AS v, COUNT(*) AS n FROM t"          []
      "shift-number"   "SELECT a FROM t WHERE x > -1"                      ["SELECT a FROM t WHERE x > -2"]
      "drop-group-key" "SELECT COUNT(*) AS n FROM t GROUP BY a"            []
      "drop-group-key" "SELECT a, COUNT(*) AS n FROM t GROUP BY 1"         []
      "drop-group-key" "SELECT a, COUNT(*) AS n FROM t GROUP BY a, b"
      ["SELECT MIN(a) AS a, COUNT(*) AS n FROM t GROUP BY b"])))

(deftest ^:parallel shift-number-exclusions-test
  (testing "a number in a LIMIT, an OFFSET, a FETCH or a type is not shifted"
    (are [sql] (= [] (operator-sqls "shift-number" sql))
      "SELECT a FROM t LIMIT 10"
      "SELECT a FROM t OFFSET 5"
      "SELECT a FROM t FETCH FIRST 5 ROWS ONLY"
      "SELECT CAST(a AS VARCHAR(10)) FROM t"))
  (testing "a number elsewhere in the same query is"
    (is (= ["SELECT CAST(a AS VARCHAR(10)) FROM t WHERE x > 8 LIMIT 10 OFFSET 5"]
           (operator-sqls "shift-number" "SELECT CAST(a AS VARCHAR(10)) FROM t WHERE x > 7 LIMIT 10 OFFSET 5")))))

(deftest ^:parallel join-type-exclusions-test
  (testing "a CROSS join and a join without ON keep their type"
    (are [sql] (= [] (operator-sqls "join-type" sql))
      "SELECT a FROM t CROSS JOIN u"
      ;; MySQL takes an ON here.
      "SELECT a FROM t CROSS JOIN u ON u.id = t.id"
      "SELECT a FROM t JOIN u USING (id)"
      "SELECT a FROM t, u"))
  (testing "a join with ON does not"
    (is (= ["SELECT a FROM t LEFT JOIN u ON u.id = t.id"]
           (operator-sqls "join-type" "SELECT a FROM t JOIN u ON u.id = t.id")))))

(deftest ^:parallel drop-group-key-keeps-quoting-test
  (testing "dropping a GROUP BY key keeps the quoting of the name MIN of it gets"
    (are [sql expected] (str/includes? (:sql (some #(when (= "drop-group-key" (:operator %)) %)
                                                   (:mutants (sql-parsing/mutants "postgres" sql 100))))
                                       expected)
      "SELECT \"UserId\", COUNT(*) AS n FROM t GROUP BY \"UserId\""  "MIN(\"UserId\") AS \"UserId\""
      "SELECT u_id AS \"UserId\", COUNT(*) AS n FROM t GROUP BY u_id" "MIN(u_id) AS \"UserId\"")))

(deftest ^:parallel drop-group-key-keeps-the-query-valid-test
  (testing "a key that the select reads other than as a select-list column or alias of itself is not dropped"
    (are [sql] (not (contains? (operators-of sql) "drop-group-key"))
      "SELECT a + 1, COUNT(*) FROM t GROUP BY a"
      "SELECT k, k + 1 AS k1, COUNT(*) AS n FROM t GROUP BY k"
      "SELECT a AS grp, COUNT(*) FROM t GROUP BY grp"
      "SELECT k, COUNT(*) AS n FROM t GROUP BY k HAVING k > 1"
      ;; Other spellings of the same column.
      "SELECT k, COUNT(*) AS n FROM t GROUP BY k HAVING t.k > 0"
      "SELECT k, \"k\" + 1 AS k1, COUNT(*) AS n FROM t GROUP BY k"
      "SELECT k, COUNT(*) AS n FROM t GROUP BY k HAVING K > 0"
      ;; A window reads the grouped rows, also inside its aggregate.
      "SELECT k, ROW_NUMBER() OVER (ORDER BY k) AS r FROM t GROUP BY k"
      "SELECT k, SUM(k) OVER () AS s FROM t GROUP BY k"))
  (testing "a key also read where its drop keeps the query valid is dropped: in WHERE, a join, a WITH query, a FROM
            subquery or an aggregate"
    (are [sql] (contains? (operators-of sql) "drop-group-key")
      "SELECT k, COUNT(*) AS n FROM t WHERE k > 0 GROUP BY k"
      "SELECT t.k, COUNT(*) AS n FROM t JOIN u ON t.k = u.k GROUP BY t.k"
      "WITH c AS (SELECT k, x FROM t) SELECT k, COUNT(*) AS n FROM c GROUP BY k"
      "SELECT k, COUNT(*) AS n FROM (SELECT k, x FROM t) s GROUP BY k"
      "SELECT k, SUM(k) AS s FROM t GROUP BY k"
      "SELECT k, COUNT(*) AS n FROM t GROUP BY k HAVING SUM(k) > 1")))

(deftest ^:parallel no-equivalent-mutants-test
  (testing "an edit that cannot change the query's rows is not made"
    (are [operator sql] (= [] (operator-sqls operator sql))
      "shift-number"  "SELECT k, COUNT(1) AS n FROM t GROUP BY k"
      "shift-number"  "SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.id = t.a)"
      "union-flip"    "SELECT a FROM t WHERE a IN (SELECT b FROM u UNION SELECT c FROM v)"
      "drop-distinct" "SELECT DISTINCT k, COUNT(*) AS n FROM t GROUP BY k"))
  (testing "the same operator is still applied where its edit can change the rows"
    (are [operator sql mutated] (= [mutated] (operator-sqls operator sql))
      "shift-number"  "SELECT k, SUM(1) AS n FROM t GROUP BY k"
      "SELECT k, SUM(2) AS n FROM t GROUP BY k"
      "shift-number"  "SELECT a FROM t WHERE EXISTS (SELECT b FROM u WHERE u.id = t.a AND u.b > 1)"
      "SELECT a FROM t WHERE EXISTS( SELECT b FROM u WHERE u.id = t.a AND u.b > 2 )"
      "union-flip"    "SELECT b FROM u UNION SELECT c FROM v"
      "SELECT b FROM u UNION ALL SELECT c FROM v"
      "drop-distinct" "SELECT DISTINCT COUNT(*) AS n FROM t GROUP BY k"
      "SELECT COUNT(*) AS n FROM t GROUP BY k"
      "drop-distinct" "SELECT DISTINCT ON (k) k, j FROM t GROUP BY k, j"
      "SELECT k, j FROM t GROUP BY k, j")))

(deftest ^:parallel is-not-null-one-mutant-test
  (testing "`IS NOT NULL` gets one mutant, `IS NULL`, in every dialect"
    (doseq [dialect ["postgres" "mysql" "snowflake" "bigquery" "redshift" "tsql" "spark" "presto" "trino" "clickhouse"
                     "duckdb" "druid" nil]]
      (testing (pr-str dialect)
        (is (= ["SELECT a FROM t WHERE x IS NULL"]
               (into []
                     (comp (remove #(= "drop-where" (:operator %))) (map (comp one-line :sql)))
                     (:mutants (sql-parsing/mutants dialect "SELECT a FROM t WHERE x IS NOT NULL" 100)))))))))
