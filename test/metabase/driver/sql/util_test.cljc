(ns metabase.driver.sql.util-test
  (:require
   #?@(:clj
       ([clojure.string :as str]
        [metabase.driver :as driver]
        [metabase.util :as u]))
   [clojure.test :refer [deftest is testing #?(:clj are)]]
   [metabase.driver.sql.util :as sql.u]
   [metabase.util.honey-sql-2 :as h2x]))

;;; Ok to hardcode driver names here because it's for a general util function and not something that needs to be run
;;; against all supported drivers [kondo-keep]
#?(:clj
   #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
   (deftest ^:parallel quote-name-test
     (are [driver expected] (= expected
                               (sql.u/quote-name driver :field "wow"))
       :mysql    "`wow`"
       :h2       "\"wow\""
       :postgres "\"wow\"")))

(deftest ^:parallel select-clause-alias-everything-test
  (testing "first column is just <identifer>, wrap it like [<identifier> <alias>]"
    (is (= [[(h2x/identifier :field "A" "B" "C" "D") (h2x/identifier :field-alias "D")]
            [(h2x/identifier :field "F")             (h2x/identifier :field-alias "G")]]
           (sql.u/select-clause-alias-everything
            [(h2x/identifier :field "A" "B" "C" "D")
             [(h2x/identifier :field "F")            (h2x/identifier :field-alias "G")]])))))

(deftest ^:parallel select-clause-deduplicate-aliases
  (testing 'select-clause-deduplicate-aliases
    (testing "should use the last component of an identifier as the alias if it does not already have one"
      (is (= [[(h2x/identifier :field "A" "B" "C" "D") (h2x/identifier :field-alias "D")]
              [(h2x/identifier :field "F")             (h2x/identifier :field-alias "G")]]
             (sql.u/select-clause-deduplicate-aliases
              [(h2x/identifier :field "A" "B" "C" "D")
               [(h2x/identifier :field "F")            (h2x/identifier :field-alias "G")]]))))))

(deftest ^:parallel select-clause-deduplicate-aliases-2
  (testing 'select-clause-deduplicate-aliases
    (testing "should append numeric suffixes to duplicate aliases"
      (is (= [[(h2x/identifier :field "A" "B" "C" "D") (h2x/identifier :field-alias "D")]
              [(h2x/identifier :field "E" "D")         (h2x/identifier :field-alias "D_2")]
              [(h2x/identifier :field "F")             (h2x/identifier :field-alias "G")]]
             (sql.u/select-clause-deduplicate-aliases
              [(h2x/identifier :field "A" "B" "C" "D")
               (h2x/identifier :field "E" "D")
               [(h2x/identifier :field "F")            (h2x/identifier :field-alias "G")]]))))))

(deftest ^:parallel select-clause-deduplicate-aliases-3
  (testing 'select-clause-deduplicate-aliases
    (testing "should handle aliases that are already suffixed gracefully"
      (is (= [[(h2x/identifier :field "A" "B" "C" "D") (h2x/identifier :field-alias "D")]
              [(h2x/identifier :field "E" "D")         (h2x/identifier :field-alias "D_2")]
              [(h2x/identifier :field "F")             (h2x/identifier :field-alias "D_3")]]
             (sql.u/select-clause-deduplicate-aliases
              [(h2x/identifier :field "A" "B" "C" "D")
               (h2x/identifier :field "E" "D")
               [(h2x/identifier :field "F")            (h2x/identifier :field-alias "D_2")]]))))))

(deftest ^:parallel select-clause-deduplicate-aliases-4
  (testing 'select-clause-deduplicate-aliases
    (testing "should handle literal values from custom expressions"
      (is (= [[nil                                     (h2x/identifier :field-alias "Expr")]
              [""                                      (h2x/identifier :field-alias "Expr_2")]
              [123                                     (h2x/identifier :field-alias "Expr_3")]]
             (sql.u/select-clause-deduplicate-aliases
              [[nil                                    (h2x/identifier :field-alias "Expr")]
               [""                                     (h2x/identifier :field-alias "Expr")]
               [123                                    (h2x/identifier :field-alias "Expr")]]))))))

(deftest ^:parallel select-clause-deduplicate-aliases-5
  (testing 'select-clause-deduplicate-aliases
    (testing "should increment a suffix that is greater than the largest int"
      (is (= [[(h2x/identifier :field "A" "D_2147483648") (h2x/identifier :field-alias "D_2147483648")]
              [(h2x/identifier :field "B" "D_2147483648") (h2x/identifier :field-alias "D_2147483649")]]
             (sql.u/select-clause-deduplicate-aliases
              [(h2x/identifier :field "A" "D_2147483648")
               (h2x/identifier :field "B" "D_2147483648")]))))
    (testing "a suffix that is too large a number to increment is an error that names the alias"
      (is (= {:message "Cannot increment the suffix of \"D_99999999999999999999\": the number is too large."
              :data    {:identifier "D_99999999999999999999"}}
             (try
               (sql.u/select-clause-deduplicate-aliases
                [(h2x/identifier :field "A" "D_99999999999999999999")
                 (h2x/identifier :field "B" "D_99999999999999999999")])
               (catch #?(:clj Throwable :cljs :default) e
                 {:message (ex-message e), :data (ex-data e)})))))))

(deftest ^:parallel escape-sql-test
  (doseq [[escape-strategy s->expected]
          {:ansi
           {"Tito's Tacos"          "Tito''s Tacos"
            "\\\\\\\\' OR 1 = 1 --" "\\\\\\\\'' OR 1 = 1 --"
            "\\\\' OR 1 = 1 --"     "\\\\'' OR 1 = 1 --"
            "\\' OR 1 = 1 --"       "\\'' OR 1 = 1 --"
            "' OR 1 = 1 --"         "'' OR 1 = 1 --"}

           :backslashes
           {"Tito's Tacos"          "Tito\\'s Tacos"
            "\\\\\\\\' OR 1 = 1 --" "\\\\\\\\\\\\\\\\\\' OR 1 = 1 --"
            "\\\\' OR 1 = 1 --"     "\\\\\\\\\\' OR 1 = 1 --"
            "\\' OR 1 = 1 --"       "\\\\\\' OR 1 = 1 --"
            "' OR 1 = 1 --"         "\\' OR 1 = 1 --"}

           ;; doubles the backslash *and* the quote, so the literal terminates where we intended whether or not
           ;; the engine treats `\` as an escape character
           :ansi+backslashes
           {"Tito's Tacos"          "Tito''s Tacos"
            "\\\\\\\\' OR 1 = 1 --" "\\\\\\\\\\\\\\\\'' OR 1 = 1 --"
            "\\\\' OR 1 = 1 --"     "\\\\\\\\'' OR 1 = 1 --"
            "\\' OR 1 = 1 --"       "\\\\'' OR 1 = 1 --"
            "' OR 1 = 1 --"         "'' OR 1 = 1 --"}}

          [s expected] s->expected]
    (testing escape-strategy
      (testing (pr-str s)
        (is (= expected
               (sql.u/escape-sql s escape-strategy)))))))

(deftest ^:parallel quote-literal-test
  (testing "wraps in single quotes and escapes, defaulting to :ansi"
    (is (= "'Tito''s Tacos'"
           (sql.u/quote-literal "Tito's Tacos" :ansi))))
  (testing ":backslashes escape style"
    (is (= "'Tito\\'s Tacos'"
           (sql.u/quote-literal "Tito's Tacos" :backslashes))))
  (testing ":ansi+backslashes escape style"
    (is (= "'Tito''s Tacos'"
           (sql.u/quote-literal "Tito's Tacos" :ansi+backslashes)))
    (is (= "'a\\\\'' OR 1 = 1 --'"
           (sql.u/quote-literal "a\\' OR 1 = 1 --" :ansi+backslashes))))
  (testing "empty string"
    (is (= "''" (sql.u/quote-literal "" :ansi)))))

(deftest ^:parallel escape-identifier-test
  (doseq [[escape-strategy s->expected]
          {:ansi
           {"role"                "role"
            "a\"b"                "a\"\"b"
            "trailing\\"          "trailing\\"
            "a\\\"b"               "a\\\"\"b"}

           ;; doubles the backslash *and* the quote, so the identifier terminates where we intended whether or not
           ;; the engine treats `\` as an escape character. This is what ClickHouse needs.
           :ansi+backslashes
           {"role"                "role"
            "a\"b"                "a\"\"b"
            "trailing\\"          "trailing\\\\"
            "a\\\"b"               "a\\\\\"\"b"}}

          [s expected] s->expected]
    (testing escape-strategy
      (testing (pr-str s)
        (is (= expected
               (sql.u/escape-identifier s escape-strategy)))))))

(deftest ^:parallel quote-identifier-test
  (testing "wraps in double quotes and doubles interior quotes"
    (is (= "\"role\"" (sql.u/quote-identifier "role" :ansi)))
    (is (= "\"a\"\"b\"" (sql.u/quote-identifier "a\"b" :ansi))))
  (testing ":ansi+backslashes also escapes backslashes"
    (testing "a trailing backslash cannot escape our closing quote"
      (is (= "\"trailing\\\\\"" (sql.u/quote-identifier "trailing\\" :ansi+backslashes))))
    (is (= "\"a\\\\\"\"b\"" (sql.u/quote-identifier "a\\\"b" :ansi+backslashes))))
  (testing "empty string"
    (is (= "\"\"" (sql.u/quote-identifier "" :ansi))))
  (testing "nil"
    (is (nil? (sql.u/quote-identifier nil :ansi)))))

;;; Ok to hardcode driver names in the tests below because they're for general util functions and not something that
;;; needs to be run against all supported drivers

;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#?(:clj
   #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
   (deftest ^:parallel format-sql-with-params-test
     (testing "Baseline: format-sql expands metabase params, which is not desired."
       (is (= "SELECT\n  *\nFROM\n  { { # 1234 } }"
              (sql.u/format-sql :postgres "SELECT * FROM {{#1234}}")))
       (is (= "SELECT\n  *\nFROM\n  { { #1234}}"
              (sql.u/format-sql :mysql "SELECT * FROM {{#1234}}"))))))

;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#?(:clj
   #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
   (deftest ^:parallel format-sql-with-params-test-2
     (testing "A compact representation should remain compact (and inner spaces removed, if any)."
       (is (= "SELECT\n  *\nFROM\n  {{#1234}}"
              (sql.u/format-sql-and-fix-params :postgres "SELECT * FROM {{ #1234 }}")))
       (is (= "SELECT\n  *\nFROM\n  {{#1234}}"
              (sql.u/format-sql-and-fix-params :postgres "SELECT * FROM {{#1234}}"))))))

;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#?(:clj
   #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
   (deftest ^:parallel format-sql-with-params-test-3
     (testing "Symbolic params should also have spaces removed."
       (is (= "SELECT\n  *\nFROM\n  {{FOO_BAR}}"
              (sql.u/format-sql-and-fix-params :postgres "SELECT * FROM {{FOO_BAR}}")))
       (is (= "SELECT\n  *\nFROM\n  {{FOO_BAR}}"
              (sql.u/format-sql-and-fix-params :postgres "SELECT * FROM {{ FOO_BAR }}"))))))

;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#?(:clj
   #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
   (deftest ^:parallel format-sql-with-params-test-4
     (testing "Dialect-specific versions should work"
       (is (= "SELECT\n  A\nFROM\n  {{#1234}} WHERE {{STATE}}"
              (sql.u/format-sql-and-fix-params :mysql "SELECT A FROM { { #1234}} WHERE {{ STATE}  }")))
       (is (= "SELECT\n  A\nFROM\n  {{#1234}}\nWHERE\n  {{STATE}}"
              (sql.u/format-sql-and-fix-params :postgres "SELECT A FROM { { #1234}} WHERE {{ STATE}  }"))))))

#?(:clj
   (deftest ^:parallel fix-sql-params-no-catastrophic-backtracking-test
     (testing "An unclosed `{ {` followed by a long run of whitespace must not trigger polynomial regex backtracking"
       (let [payload (str "{ {" (apply str (repeat 20000 " ")))
             timer   (u/start-timer)
             result  (sql.u/fix-sql-params payload)
             ms      (u/since-ms timer)]
         (is (= payload result))
         (is (< ms 1000) (format "fix-sql-params took %.0fms" ms))))
     (testing "A brace payload inside a string literal survives formatting untouched and quickly"
       (let [sql    (str "SELECT '{{" (apply str (repeat 20000 " ")) "' AS x")
             timer  (u/start-timer)
             result (sql.u/format-sql-and-fix-params :standardsql sql)
             ms     (u/since-ms timer)]
         (is (string? result))
         (is (< ms 5000) (format "format-sql-and-fix-params took %.0fms" ms))))
     (testing "Ordinary tags still get their whitespace collapsed"
       (is (= "SELECT {{#1234}} {{STATE}}"
              (sql.u/fix-sql-params "SELECT { { #1234 } } {{ STATE}  }"))))))

#?(:clj
   (defmulti pound-sign-is-special-word-char?
     {:arglists '([driver-or-dialect])}
     keyword))

#?(:clj
   (defmethod pound-sign-is-special-word-char? :default
     [_driver-or-dialect]
     false))

;;; the formatter includes # in specialWordChars for :db2, :plsql, :redshift, and :tsql
#?(:clj
   (doseq [driver-or-dialect [:db2 :plsql :redshift :tsql]]
     (defmethod pound-sign-is-special-word-char? driver-or-dialect
       [_driver-or-dialect]
       true)))

#?(:clj
   (deftest ^:parallel format-sql-with-additional-operators
     (testing "Should not split additional operators (#36175)"
       (doseq [op @#'sql.u/additional-operators
               :let [q (str "SELECT a FROM t WHERE x " op " 12")]]
         (testing (str "operator " op)
           (doseq [driver-or-dialect (into #{} cat [(descendants driver/hierarchy :sql) (keys sql.u/dialects)])
                   :when (not (and (str/includes? op "#")
                                   (pound-sign-is-special-word-char? driver-or-dialect)))]
             (testing (str "driver or dialect " driver-or-dialect)
               (is (str/includes? (sql.u/format-sql-and-fix-params driver-or-dialect q) op)))))))))

#?(:clj
   (deftest ^:parallel format-sql-pipe-operator-test
     (testing "Should not split pipe operator |> (#70447)"
       (let [sql "SELECT * FROM UNNEST(['a', 'b', 'c']) as text |> WHERE text = 'a'"
             formatted (sql.u/format-sql-and-fix-params :standardsql sql)]
         (is (str/includes? formatted "|>"))
         (is (not (str/includes? formatted "| >")))))))
