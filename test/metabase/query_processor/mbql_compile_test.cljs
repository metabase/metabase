(ns metabase.query-processor.mbql-compile-test
  "Tests for the `mbql-compile` command-line tool. They run in Node, and call the tool as a function."
  (:require
   ["fs" :as fs]
   ["os" :as os]
   ["path" :as path]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.walk :as walk]
   [metabase.query-processor.mbql-compile :as mbql-compile]
   [metabase.test-runner.assert-exprs.approximately-equal]))

(comment metabase.test-runner.assert-exprs.approximately-equal/keep-me)

(def ^:private examples-directory
  "The example queries that come with the tool. The path is relative to the root of the repository, which is where the
  tests run."
  "test_resources/mbql_compile/examples")

(defn- example [file-name]
  (path/join examples-directory file-name))

(defn- example-argv
  "The command-line arguments that compile the example `file-name`: its query; its barebones metadata, when a file of
  the same name in the directory `metadata` has some; and the arguments that a file of the same name in the directory
  `arguments` gives, as an object with the name of each argument and its value, such as
  `{\"timezone\": \"America/New_York\"}`."
  [file-name]
  (let [metadata-file  (path/join examples-directory ".." "metadata" file-name)
        arguments-file (path/join examples-directory ".." "arguments" file-name)]
    (cond-> ["--query" (example file-name)]
      (fs/existsSync metadata-file)  (into ["--metadata" metadata-file])
      (fs/existsSync arguments-file) (into (mapcat (fn [[argument value]]
                                                     [(str "--" argument) value]))
                                           (js->clj (js/JSON.parse (fs/readFileSync arguments-file "utf8")))))))

(defn- expected-output
  "What the JVM prints for the example `file-name` and `driver`: the regular query processor compiled the example to
  the SQL in this file, and [[metabase.query-processor.named-references-test]] checks that it still does."
  [driver file-name]
  (js->clj (js/JSON.parse (fs/readFileSync (path/join examples-directory ".." "expected" driver file-name) "utf8"))))

(defn- run
  "Run the tool with the command-line arguments `argv`. Returns its exit code and its output, parsed from JSON."
  [& argv]
  (let [{:keys [exit-code output]} (mbql-compile/run (vec argv))]
    {:exit-code exit-code
     :output    (js->clj (js/JSON.parse output))}))

(defn- with-query-file
  "Call `f` with the path of a file that contains `text`, and return what it returns."
  [text f]
  (let [directory (fs/mkdtempSync (path/join (os/tmpdir) "mbql-compile-test-"))
        file      (path/join directory "query.json")]
    (try
      (fs/writeFileSync file text)
      (f file)
      (finally
        (fs/rmSync directory #js {:recursive true})))))

(defn- run-on-text
  "Run the tool on a file that contains `text`. `argv` are more command-line arguments."
  [text & argv]
  (with-query-file text #(apply run "--query" % argv)))

(defn- run-on-query
  "Run the tool on `query`, written to a file as JSON. `argv` are more command-line arguments."
  [query & argv]
  (apply run-on-text (js/JSON.stringify (clj->js query)) argv))

(defn- run-on-query-and-metadata
  "Run the tool on `query` and the barebones metadata `metadata`, each written to a file as JSON. `argv` are more
  command-line arguments."
  [query metadata & argv]
  (with-query-file (js/JSON.stringify (clj->js metadata))
    (fn [metadata-file]
      (apply run-on-query query "--metadata" metadata-file argv))))

(defn- sql
  "`parts` as one line of SQL."
  [& parts]
  (str/join " " parts))

(def ^:private generic-sql
  "The command-line arguments for the SQL of the generic SQL driver, in place of that of PostgreSQL."
  ["--driver" "sql"])

(deftest ^:parallel examples-test
  (let [file-names (filter #(str/ends-with? % ".json") (fs/readdirSync examples-directory))]
    (testing "sanity check: the examples are there, valid ones and ones that are not"
      (is (some #(str/starts-with? % "invalid-") file-names))
      (is (some #(not (str/starts-with? % "invalid-")) file-names))
      (testing "and so are examples with arguments: a report timezone, a start of the week, a pinned clock"
        (is (= #{"--query" "--metadata" "--timezone" "--start-of-week" "--now"}
               (into #{} (comp (mapcat example-argv) (filter #(str/starts-with? % "--"))) file-names)))))
    (doseq [file-name file-names]
      (testing file-name
        (if (str/starts-with? file-name "invalid-")
          (doseq [argv [[] ["--validate"]]]
            (is (=? {:exit-code 1, :output {"stage" "validate", "error" string?}}
                    (apply run "--query" (example file-name) argv))))
          (testing "the tool prints what the JVM prints for the example"
            (is (= {:exit-code 0
                    :output    (expected-output "postgres" file-name)}
                   (apply run (example-argv file-name))))))
        (when-not (str/starts-with? file-name "invalid-")
          (testing "--validate"
            (let [{:keys [exit-code output], :as result} (apply run (conj (example-argv file-name) "--validate"))]
              (is (= 0 exit-code))
              (is (= ["query"] (keys output)))
              (is (= "public"
                     (get-in output ["query" "stages" 0 "source-table" 0])))
              (testing "the query that the tool prints is one that it takes, and prints again unchanged"
                (is (= result
                       (apply run-on-query (get output "query") (conj (subvec (example-argv file-name) 2)
                                                                      "--validate"))))))))))))

(deftest ^:parallel examples-output-test
  (testing "a valid example is printed back as it is written, apart from the :lib/type keys that normalization adds"
    (doseq [file-name (fs/readdirSync examples-directory)
            :when     (and (str/ends-with? file-name ".json")
                           (not (str/starts-with? file-name "invalid-")))]
      (testing file-name
        (is (= (js->clj (js/JSON.parse (fs/readFileSync (example file-name) "utf8")))
               (walk/postwalk #(cond-> % (map? %) (dissoc "lib/type"))
                              (get-in (apply run (conj (example-argv file-name) "--validate"))
                                      [:output "query"]))))))))

(deftest ^:parallel examples-sql-test
  (testing "the SQL of the examples, for the generic SQL driver, which --driver sql selects"
    (doseq [[file-name expected]
            {"filter-order-limit.json"
             {"sql"    (sql "SELECT * FROM \"public\".\"orders\""
                            "WHERE \"public\".\"orders\".\"total\" > 100"
                            "ORDER BY \"public\".\"orders\".\"created_at\" DESC"
                            "LIMIT 10")
              "params" []}

             "order-by-aggregation.json"
             {"sql"    (sql "SELECT \"public\".\"orders\".\"status\" AS \"status\", COUNT(*) AS \"count\""
                            "FROM \"public\".\"orders\""
                            "GROUP BY \"public\".\"orders\".\"status\""
                            "ORDER BY \"count\" DESC, \"public\".\"orders\".\"status\" ASC"
                            "LIMIT 5")
              "params" []}

             "join-and-breakout.json"
             {"sql"    (sql "SELECT \"p\".\"category\" AS \"p__category\", COUNT(*) AS \"count\","
                            "SUM(\"public\".\"orders\".\"total\") AS \"sum\""
                            "FROM \"public\".\"orders\""
                            "LEFT JOIN (SELECT * FROM \"public\".\"products\") AS \"p\""
                            "ON \"public\".\"orders\".\"product_id\" = \"p\".\"id\""
                            "WHERE \"public\".\"orders\".\"total\" > 100"
                            "GROUP BY \"p\".\"category\""
                            "ORDER BY \"p\".\"category\" ASC")
              "params" []}

             "expression.json"
             {"sql"    (sql "SELECT \"public\".\"orders\".\"id\" AS \"id\","
                            "\"public\".\"orders\".\"total\" * 1.2 AS \"total_with_tax\""
                            "FROM \"public\".\"orders\""
                            "LIMIT 1048575")
              "params" []}

             "two-stages.json"
             {"sql"    (sql "SELECT \"__mb_source\".\"product_id\" AS \"product_id\","
                            "\"__mb_source\".\"revenue\" AS \"revenue\""
                            "FROM (SELECT \"public\".\"orders\".\"product_id\" AS \"product_id\","
                            "SUM(\"public\".\"orders\".\"total\") AS \"revenue\""
                            "FROM \"public\".\"orders\""
                            "GROUP BY \"public\".\"orders\".\"product_id\""
                            "ORDER BY \"public\".\"orders\".\"product_id\" ASC) AS \"__mb_source\""
                            "WHERE \"__mb_source\".\"revenue\" > 1000")
              "params" []}

             "string-filters.json"
             {"sql"    (sql "SELECT \"public\".\"products\".\"id\" AS \"id\","
                            "\"public\".\"products\".\"title\" AS \"title\""
                            "FROM \"public\".\"products\""
                            "WHERE (LOWER(\"public\".\"products\".\"title\") LIKE ? ESCAPE '\\')"
                            "AND ((\"public\".\"products\".\"category\" = ?)"
                            "OR (\"public\".\"products\".\"category\" = ?))"
                            "AND (\"public\".\"products\".\"rating\" IS NOT NULL)"
                            "ORDER BY \"public\".\"products\".\"title\" ASC"
                            "LIMIT 20")
              "params" ["%widget%" "Gadget" "Gizmo"]}

             "expression-aggregation.json"
             {"sql"    (sql "SELECT \"__mb_source\".\"user_id\" AS \"user_id\","
                            "AVG(\"__mb_source\".\"net\") AS \"avg_net\","
                            "CAST(SUM(\"__mb_source\".\"discount\") AS double)"
                            "/ NULLIF(CAST(SUM(\"__mb_source\".\"total\") AS double), 0.0) AS \"discount_share\","
                            "SUM(CASE WHEN \"__mb_source\".\"total\" > 100 THEN 1 ELSE 0.0 END) AS \"big_orders\""
                            "FROM (SELECT \"public\".\"orders\".\"total\" - \"public\".\"orders\".\"discount\" AS \"net\","
                            "\"public\".\"orders\".\"discount\" AS \"discount\","
                            "\"public\".\"orders\".\"total\" AS \"total\","
                            "\"public\".\"orders\".\"user_id\" AS \"user_id\""
                            "FROM \"public\".\"orders\") AS \"__mb_source\""
                            "GROUP BY \"__mb_source\".\"user_id\""
                            "ORDER BY \"__mb_source\".\"user_id\" ASC")
              "params" []}

             "join-two-stages.json"
             {"sql"    (sql "SELECT \"__mb_source\".\"u__state\" AS \"u__state\","
                            "\"__mb_source\".\"revenue\" AS \"revenue\""
                            "FROM (SELECT \"u\".\"state\" AS \"u__state\","
                            "SUM(\"public\".\"orders\".\"total\") AS \"revenue\""
                            "FROM \"public\".\"orders\""
                            "INNER JOIN (SELECT * FROM \"public\".\"users\") AS \"u\""
                            "ON \"public\".\"orders\".\"user_id\" = \"u\".\"id\""
                            "GROUP BY \"u\".\"state\""
                            "ORDER BY \"u\".\"state\" ASC) AS \"__mb_source\""
                            "WHERE \"__mb_source\".\"revenue\" > 10000"
                            "ORDER BY \"__mb_source\".\"revenue\" DESC"
                            "LIMIT 3")
              "params" []}}]
      (testing file-name
        (is (= {:exit-code 0, :output expected}
               (apply run "--query" (example file-name) generic-sql)))))))

(deftest ^:parallel sql-test
  (testing "a stage that would need the columns of its table selects *"
    (is (= {:exit-code 0
            :output    {"sql" "SELECT * FROM \"public\".\"orders\" LIMIT 1048575", "params" []}}
           (run-on-query {:stages [{:source-table ["public" "orders"]}]}))))
  (testing "the output has the SQL and its parameters, and nothing else"
    (is (= ["sql" "params"]
           (keys (:output (run "--query" (example "join-and-breakout.json")))))))
  (testing "a native query is its own SQL"
    (is (= {:exit-code 0, :output {"sql" "select 1", "params" []}}
           (run-on-query {:stages [{:native "select 1"}]})))))

(deftest ^:parallel params-test
  (testing "a string is a parameter of the SQL, in the order of the ? placeholders"
    (is (= {:exit-code 0
            :output    {"sql"    (sql "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\""
                                      "WHERE (\"public\".\"orders\".\"status\" = ?)"
                                      "AND (\"public\".\"orders\".\"total\" > 5)"
                                      "AND (\"public\".\"orders\".\"note\" = ?)")
                        "params" ["O'Brien \"x\"; --" "b"]}}
           (run-on-query {:stages [{:source-table ["public" "orders"]
                                    :aggregation  [["count" {}]]
                                    :filters      [["=" {} ["field" {:base-type "type/Text"} "status"] "O'Brien \"x\"; --"]
                                                   [">" {} ["field" {:base-type "type/Float"} "total"] 5]
                                                   ["=" {} ["field" {:base-type "type/Text"} "note"] "b"]]}]}))))
  (testing "a UUID is a parameter too, and JSON has it as a string"
    (is (= {:exit-code 0
            :output    {"sql"    (sql "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\""
                                      "WHERE \"public\".\"orders\".\"token\" = ?")
                        "params" ["0b7e8d1a-3c5f-4a2b-9d6e-1f2a3b4c5d6e"]}}
           (run-on-query {:stages [{:source-table ["public" "orders"]
                                    :aggregation  [["count" {}]]
                                    :filters      [["=" {}
                                                    ["field" {:base-type "type/UUID"} "token"]
                                                    "0b7e8d1a-3c5f-4a2b-9d6e-1f2a3b4c5d6e"]]}]})))))

(deftest ^:parallel number-in-sql-test
  (let [sql-of (fn [filter-clause]
                 (let [{:keys [exit-code output]} (apply run-on-query
                                                         {:stages [{:source-table ["public" "orders"]
                                                                    :aggregation  [["count" {}]]
                                                                    :filters      [filter-clause]}]}
                                                         generic-sql)]
                   (when (zero? exit-code)
                     (str/replace (get output "sql") #"^.* WHERE " ""))))
        total  ["field" {:base-type "type/Float"} "total"]]
    (testing "a number is written into the SQL"
      (is (= "\"public\".\"orders\".\"total\" > 1.5"
             (sql-of [">" {} total 1.5])))
      (is (= "\"public\".\"orders\".\"total\" > -3"
             (sql-of [">" {} total -3]))))
    (testing "division is floating-point division: a whole number that the compiler divides by is written as a float"
      (is (= "(CAST(\"public\".\"orders\".\"total\" AS double) / 2.0) > (1.0 / 4.0)"
             (sql-of [">" {} ["/" {} total 2] ["/" {} 1 4]])))
      (is (= (str "(CAST(\"public\".\"orders\".\"total\" AS double)"
                  " / NULLIF(CAST(\"public\".\"orders\".\"quantity\" AS double), 0.0)) > 1")
             (sql-of [">" {} ["/" {} total ["field" {:base-type "type/Integer"} "quantity"]] 1]))))
    (testing "a string that is compared to a number column is read as a number of the type of the column"
      (is (= "\"public\".\"orders\".\"total\" = 5.0"
             (sql-of ["=" {} total "5"])))
      (is (= "\"public\".\"orders\".\"quantity\" = 5"
             (sql-of ["=" {} ["field" {:base-type "type/Integer"} "quantity"] "5"]))))
    (testing "an integer that JavaScript cannot hold can be written as a string, and is in the SQL as it is written"
      (is (= "\"public\".\"orders\".\"id\" = 1234567890123456789"
             (sql-of ["=" {} ["field" {:base-type "type/BigInteger"} "id"] "1234567890123456789"]))))))

(defn- run-on-filter
  "Run the tool on a query that selects the id of orders that match `filter-clause`. `argv` are more command-line
  arguments."
  [filter-clause & argv]
  (apply run-on-query
         {:stages [{:source-table ["public" "orders"]
                    :filters      [filter-clause]
                    :fields       [["field" {:base-type "type/Integer"} "id"]]}]}
         argv))

(defn- id-where-sql
  "The SQL that the tool prints for [[run-on-filter]], with the condition `condition`."
  [condition]
  (sql "SELECT \"public\".\"orders\".\"id\" AS \"id\" FROM \"public\".\"orders\""
       "WHERE" condition
       "LIMIT 1048575"))

(deftest ^:parallel discrete-percentile-test
  (testing "a continuous median compiles with the generic SQL driver"
    (is (=? {:exit-code 0
             :output    {"sql" string?}}
            (apply run-on-query
                   {:stages [{:source-table ["public" "orders"]
                              :aggregation  [["median" {:percentile-type "continuous"}
                                              ["field" {:base-type "type/Float"} "total"]]]}]}
                   generic-sql))))
  (doseq [[aggregation function] {["median" {:percentile-type "discrete"} ["field" {:base-type "type/Float"} "total"]]
                                  "PERCENTILE_DISC(0.5)"

                                  ["percentile" {:percentile-type "discrete"} ["field" {:base-type "type/Float"} "total"] 0.9]
                                  "PERCENTILE_DISC(0.9)"}
          :let                   [query {:stages [{:source-table ["public" "orders"]
                                                   :aggregation  [(assoc-in aggregation [1 :name] "p")]}]}]]
    (testing (first aggregation)
      (testing "the generic SQL driver does not support a discrete median or percentile: the error is in preprocess"
        (is (= {:exit-code 1
                :output    {"stage" "preprocess"
                            "type"  "unsupported-feature"
                            "error" "percentile-aggregations/discrete is not supported by sql driver."}}
               (apply run-on-query query generic-sql))))
      (testing "PostgreSQL does, and the list of its features that is built in says so"
        (is (= {:exit-code 0
                :output    {"sql"    (sql "SELECT" function "within group (order by \"public\".\"orders\".\"total\") AS \"p\""
                                          "FROM \"public\".\"orders\"")
                            "params" []}}
               (run-on-query query)))))))

(deftest ^:parallel string-filter-on-number-column-test
  (testing "starts-with and contains compare a number column as text, with the value as a LIKE parameter"
    (doseq [[base-type operator pattern] [["type/Text" "starts-with" "1%"]
                                          ["type/Integer" "starts-with" "1%"]
                                          ["type/Integer" "contains" "%1%"]]]
      (testing (str base-type " " operator)
        (is (= {:exit-code 0
                :output    {"sql"    (id-where-sql "\"public\".\"orders\".\"c\" LIKE ? ESCAPE '\\'")
                            "params" [pattern]}}
               (apply run-on-filter [operator {} ["field" {:base-type base-type} "c"] "1"] generic-sql)))
        (testing "PostgreSQL needs no ESCAPE clause: the backslash is its escape character already"
          (is (= {:exit-code 0
                  :output    {"sql"    (id-where-sql "\"public\".\"orders\".\"c\" LIKE ?")
                              "params" [pattern]}}
                 (run-on-filter [operator {} ["field" {:base-type base-type} "c"] "1"]))))))))

(deftest ^:parallel decimal-string-keeps-its-digits-test
  (testing "a string compared with a Decimal column is written into the SQL with the value it has"
    (doseq [value ["12.25" "12345678901234567.89"]]
      (testing value
        (is (= {:exit-code 0
                :output    {"sql"    (id-where-sql (str "\"public\".\"orders\".\"price\" = " value))
                            "params" []}}
               (run-on-filter ["=" {} ["field" {:base-type "type/Decimal"} "price"] value])))))))

(deftest ^:parallel decimal-string-that-is-not-a-number-test
  (testing "a string that is not a decimal number, compared with a Decimal column, is an error and not SQL"
    (is (= 0 (:exit-code (run-on-filter ["=" {} ["field" {:base-type "type/Decimal"} "price"] "12.25"]))))
    (doseq [value ["NaN" "Infinity"]]
      (testing value
        (is (=? {:exit-code 1
                 :output    {"error" string?}}
                (run-on-filter ["=" {} ["field" {:base-type "type/Decimal"} "price"] value])))))))

(deftest ^:parallel integer-of-large-integer-string-test
  (testing "the integer of a string is that integer in the SQL, also past the integers that JavaScript holds exactly"
    (doseq [value ["42" "9007199254740993"]]
      (testing value
        (is (= {:exit-code 0
                :output    {"sql"    (str "SELECT " value " AS \"e\" FROM \"public\".\"orders\" LIMIT 1048575")
                            "params" []}}
               (run-on-query {:stages [{:source-table ["public" "orders"]
                                        :expressions  [["integer" {"lib/expression-name" "e"} value]]
                                        :fields       [["expression" {:base-type "type/Integer"} "e"]]}]})))))))

(defn- run-on-breakout
  "Run the tool on a query that counts orders by `breakout`."
  [breakout]
  (run-on-query {:stages [{:source-table ["public" "orders"]
                           :aggregation  [["count" {}]]
                           :breakout     [breakout]}]}))

(deftest ^:parallel auto-bucketed-breakout-test
  (testing "a breakout on a date with no temporal unit is grouped by day, also when only the base type is a date"
    (doseq [opts [{:base-type "type/DateTime"}
                  {:base-type "type/DateTime", :effective-type "type/Text"}
                  {:base-type "type/Date", :effective-type "type/Integer"}]]
      (testing (pr-str opts)
        (is (= {:exit-code 0
                :output    {"sql"    (sql "SELECT CAST(\"public\".\"orders\".\"created_at\" AS date) AS \"created_at\","
                                          "COUNT(*) AS \"count\""
                                          "FROM \"public\".\"orders\""
                                          "GROUP BY CAST(\"public\".\"orders\".\"created_at\" AS date)"
                                          "ORDER BY CAST(\"public\".\"orders\".\"created_at\" AS date) ASC")
                            "params" []}}
               (run-on-breakout ["field" opts "created_at"])))))))

(deftest ^:parallel breakout-that-is-not-auto-bucketed-test
  (testing "a breakout that Metabase does not group by day compiles to a GROUP BY the column"
    (doseq [opts [{:base-type "type/DateTime", :temporal-unit "default"}
                  {:base-type "type/DateTime", :inherited-temporal-unit "month"}
                  {:base-type "type/Temporal"}]]
      (testing (pr-str opts)
        (is (= {:exit-code 0
                :output    {"sql"    (sql "SELECT \"public\".\"orders\".\"created_at\" AS \"created_at\","
                                          "COUNT(*) AS \"count\""
                                          "FROM \"public\".\"orders\""
                                          "GROUP BY \"public\".\"orders\".\"created_at\""
                                          "ORDER BY \"public\".\"orders\".\"created_at\" ASC")
                            "params" []}}
               (run-on-breakout ["field" opts "created_at"])))))))

(defn- run-on-count-filter
  "Run the tool on a query that counts the orders that pass `filter-clause`. `argv` are more command-line arguments."
  [filter-clause & argv]
  (apply run-on-query
         {:stages [{:source-table ["public" "orders"]
                    :aggregation  [["count" {}]]
                    :filters      [filter-clause]}]}
         argv))

(def ^:private count-of-orders
  "The SQL of a query that counts the orders, up to its WHERE clause."
  "SELECT COUNT(*) AS \"count\" FROM \"public\".\"orders\" WHERE")

(deftest ^:parallel temporal-literal-test
  (testing "a date or a time in the query is a parameter of the SQL, printed as text"
    (doseq [[description filter-clause expected-where expected-params]
            [["a date and time, compared with a column with no timezone: a local date and time"
              [">" {} ["field" {:base-type "type/DateTime"} "created_at"] "2024-01-01T10:00:00"]
              "\"public\".\"orders\".\"created_at\" > ?"
              ["2024-01-01T10:00"]]
             ["a date and time, compared with a column with a timezone: in UTC, the default report timezone"
              [">" {} ["field" {:base-type "type/DateTimeWithLocalTZ"} "paid_at"] "2024-01-01T10:00:00.5"]
              "\"public\".\"orders\".\"paid_at\" > ?"
              ["2024-01-01T10:00:00.500Z"]]
             ["a date, compared with a date column"
              [">" {} ["field" {:base-type "type/Date"} "day"] "2024-01-01"]
              "\"public\".\"orders\".\"day\" > ?"
              ["2024-01-01"]]
             ["a date, compared with a date and time column: the day, as a range"
              ["=" {} ["field" {:base-type "type/DateTime"} "created_at"] "2024-01-01"]
              "(\"public\".\"orders\".\"created_at\" >= ?) AND (\"public\".\"orders\".\"created_at\" < ?)"
              ["2024-01-01T00:00" "2024-01-02T00:00"]]
             ["a time"
              ["<" {} ["field" {:base-type "type/Time"} "opens_at"] "09:30"]
              "\"public\".\"orders\".\"opens_at\" < ?"
              ["09:30"]]]]
      (testing description
        (is (= {:exit-code 0
                :output    {"sql" (sql count-of-orders expected-where), "params" expected-params}}
               (run-on-count-filter filter-clause))))))
  (testing "a literal that is not a date or a time is an error of preprocessing"
    (is (=? {:exit-code 1
             :output    {"stage" "preprocess"
                         "error" #"Error preprocessing query in .*wrap-value-literals.*"}}
            (run-on-count-filter ["=" {} ["field" {:base-type "type/Date"} "day"] "next tuesday"])))
    (is (=? {:exit-code 1
             :output    {"stage" "preprocess"
                         "type"  "invalid-query"
                         "error" #".*Invalid date literal: expected a date, got a time"}}
            (run-on-count-filter ["=" {} ["field" {:base-type "type/Date"} "day"] "09:30"])))))

(deftest ^:parallel timezone-test
  (let [filter-clause ["=" {} ["field" {:base-type "type/DateTimeWithLocalTZ"} "paid_at"] "2024-07-04"]
        where         "(\"public\".\"orders\".\"paid_at\" >= ?) AND (\"public\".\"orders\".\"paid_at\" < ?)"]
    (testing "--timezone is the report timezone: a date that names no zone is a day there"
      (doseq [[timezone expected-params]
              {"America/New_York" ["2024-07-04T00:00-04:00" "2024-07-05T00:00-04:00"]
               "Asia/Kolkata"     ["2024-07-04T00:00+05:30" "2024-07-05T00:00+05:30"]
               "UTC"              ["2024-07-04T00:00Z" "2024-07-05T00:00Z"]
               "+02:00"           ["2024-07-04T00:00+02:00" "2024-07-05T00:00+02:00"]}]
        (testing timezone
          (is (= {:exit-code 0
                  :output    {"sql" (sql count-of-orders where), "params" expected-params}}
                 (run-on-count-filter filter-clause "--timezone" timezone))))))
    (testing "without it, the report timezone is UTC"
      (is (= ["2024-07-04T00:00Z" "2024-07-05T00:00Z"]
             (get-in (run-on-count-filter filter-clause) [:output "params"]))))
    (testing "the generic SQL driver has no report timezone"
      (is (= ["2024-07-04T00:00Z" "2024-07-05T00:00Z"]
             (get-in (run-on-count-filter filter-clause "--timezone" "America/New_York" "--driver" "sql")
                     [:output "params"]))))
    (testing "a timezone that there is none of is an error in the arguments"
      (is (= {:exit-code 1
              :output    {"stage" "usage"
                          "error" (str "Unknown --timezone \"Mars/Olympus_Mons\". It is the ID of a timezone, for"
                                       " example UTC, America/New_York or +05:30.")}}
             (run-on-count-filter filter-clause "--timezone" "Mars/Olympus_Mons"))))
    (testing "SYSTEM is not a timezone: the tool does not read the timezone of the machine"
      (is (=? {:exit-code 1
               :output    {"stage" "usage", "error" #"Unknown --timezone \"SYSTEM\".*"}}
              (run-on-count-filter filter-clause "--timezone" "SYSTEM"))))
    (testing "a time of day that names no zone is not put in the report timezone: it stays a time with no zone"
      (doseq [base-type ["type/Time" "type/TimeWithLocalTZ" "type/TimeWithTZ"]]
        (testing base-type
          (is (= ["14:30"]
                 (get-in (run-on-count-filter ["=" {} ["field" {:base-type base-type} "opens_at"] "14:30"]
                                              "--timezone" "America/New_York")
                         [:output "params"]))))))))

(deftest ^:parallel start-of-week-test
  (let [run-with (fn [& argv]
                   (apply run-on-query
                          {:stages [{:source-table ["public" "orders"]
                                     :aggregation  [["count" {}]]
                                     :breakout     [["field" {:base-type "type/DateTime", :temporal-unit "week"}
                                                     "created_at"]]
                                     :filters      [["<" {}
                                                     ["field" {:base-type "type/Date", :temporal-unit "week"} "day"]
                                                     "2024-03-13"]]}]}
                          argv))
        expected (fn [week first-day]
                   {:exit-code 0
                    :output    {"sql"    (sql "SELECT" week "AS \"created_at\", COUNT(*) AS \"count\""
                                              "FROM \"public\".\"orders\""
                                              "WHERE \"public\".\"orders\".\"day\" < ?"
                                              "GROUP BY" week
                                              "ORDER BY" week "ASC")
                                "params" [first-day]}})]
    (testing "a week starts on Sunday, unless --start-of-week says otherwise: 2024-03-13 is a Wednesday"
      (is (= (expected (str "(DATE_TRUNC('week', (\"public\".\"orders\".\"created_at\" + INTERVAL '1 day'))"
                            " + INTERVAL '-1 day')")
                       "2024-03-10")
             (run-with)
             (run-with "--start-of-week" "sunday"))))
    (testing "the week of PostgreSQL starts on Monday"
      (is (= (expected "DATE_TRUNC('week', \"public\".\"orders\".\"created_at\")" "2024-03-11")
             (run-with "--start-of-week" "monday"))))
    (testing "another day"
      (is (= (expected (str "(DATE_TRUNC('week', (\"public\".\"orders\".\"created_at\" + INTERVAL '2 day'))"
                            " + INTERVAL '-2 day')")
                       "2024-03-09")
             (run-with "--start-of-week" "saturday"))))
    (testing "a day that is none is an error in the arguments, which lists the days"
      (is (= {:exit-code 1
              :output    {"stage" "usage"
                          "error" (str "Unknown --start-of-week \"Monday\". The days are: sunday, monday, tuesday,"
                                       " wednesday, thursday, friday, saturday.")}}
             (run-with "--start-of-week" "Monday"))))))

(deftest ^:parallel now-test
  (let [filter-clause ["time-interval" {} ["field" {:base-type "type/Date"} "day"] -7 "day"]
        ;; the last 7 days are the days from 7 days ago to yesterday
        where         (fn [now]
                        (str "\"public\".\"orders\".\"day\""
                             " BETWEEN CAST(CAST((" now " + INTERVAL '-7 day') AS date) AS timestamptz)"
                             " AND CAST(CAST((" now " + INTERVAL '-1 day') AS date) AS timestamptz)"))]
    (testing "a relative date is worked out by the database, from its clock"
      (is (= {:exit-code 0
              :output    {"sql" (sql count-of-orders (where "NOW()")), "params" []}}
             (run-on-count-filter filter-clause))))
    (testing "with --now, the SQL has that moment as a literal where it would call the clock"
      (is (= {:exit-code 0
              :output    {"sql"    (sql count-of-orders
                                        (where "timestamp with time zone '2024-06-17 12:00:00.000 +00:00'"))
                          "params" []}}
             (run-on-count-filter filter-clause "--now" "2024-06-17T12:00:00Z"))))
    (testing "the moment is written in the report timezone"
      (is (= {:exit-code 0
              :output    {"sql"    (sql count-of-orders
                                        (where "timestamp with time zone '2024-06-17 08:00:00.000 -04:00'"))
                          "params" []}}
             (run-on-count-filter filter-clause "--now" "2024-06-17T12:00:00Z" "--timezone" "America/New_York"))))
    (testing "the moment can have an offset in place of Z"
      (is (= (run-on-count-filter filter-clause "--now" "2024-06-17T12:00:00Z")
             (run-on-count-filter filter-clause "--now=2024-06-17T14:00:00+02:00"))))
    (testing "text that is not a moment is an error in the arguments"
      (doseq [value ["yesterday" "2024-06-17" "2024-06-17T12:00:00"]]
        (testing value
          (is (= {:exit-code 1
                  :output    {"stage" "usage"
                              "error" (str "Cannot read --now " (pr-str value) ". It is a date and time with Z or an"
                                           " offset, for example 2024-06-17T12:00:00Z or 2024-06-17T14:00:00+02:00.")}}
                 (run-on-count-filter filter-clause "--now" value))))))))

(deftest ^:parallel preprocess-error-test
  (testing "a :time-interval whose amount is not an integer: its text is not written into the SQL"
    (is (=? {:exit-code 1
             :output    {"stage" "preprocess"
                         "type"  "invalid-query"
                         "error" #".*The amount of a :time-interval has to be an integer, or :current, :last or :next\..*"}}
            (run-on-count-filter ["time-interval" {}
                                  ["field" {:base-type "type/DateTime"} "created_at"]
                                  ["length" {} "x'; DROP TABLE orders; SELECT '"]
                                  "day"]))))
  (testing "a native query with a template tag: the tool does not substitute parameters"
    (is (=? {:exit-code 1
             :output    {"stage" "preprocess"
                         "type"  "unsupported-feature"
                         "error" #"A native query has :template-tags\..*"}}
            (run-on-query {:stages [{:native        "select * from orders where status = {{s}}"
                                     :template-tags {"s" {:type         "text"
                                                          :name         "s"
                                                          :display-name "S"
                                                          :id           "00000000-0000-0000-0000-000000000001"}}}]}))))
  (let [query {:stages [{:source-table ["public" "orders"]
                         :joins        [{:alias      "p"
                                         :stages     [{:source-table ["public" "products"]}]
                                         :conditions [["=" {}
                                                       ["field" {:base-type "type/Integer"} "product_id"]
                                                       ["field" {:base-type "type/Integer", :join-alias "p"} "id"]]]}]}
                        {:aggregation [["count" {}]]}]}]
    (testing "the fallback for a table whose columns are not known reports what it cannot do, with what is missing"
      (is (=? {:exit-code 1
               :output    {"stage"      "preprocess"
                           "type"       "missing-metadata"
                           "needs"      "column-list"
                           "join-alias" "p"
                           "error"      #"This query needs a list of columns that a query with named references does not carry.*"}}
              (run-on-query query))))
    (testing "the same query is well formed: --validate does not preprocess it"
      (is (=? {:exit-code 0, :output {"query" map?}}
              (run-on-query query "--validate"))))))

(deftest ^:parallel compile-error-test
  (testing "a clause that the generic SQL driver has no SQL for fails in the compiler: the stage is compile"
    (let [{:keys [exit-code output]} (apply run-on-query
                                            {:stages [{:source-table ["public" "products"]
                                                       :expressions  [["regex-match-first" {"lib/expression-name" "r"}
                                                                       ["field" {:base-type "type/Text"} "title"]
                                                                       "^a"]]
                                                       :fields       [["expression" {:base-type "type/Text"} "r"]]}]}
                                            generic-sql)]
      (is (= 1 exit-code))
      (is (=? {"stage" "compile", "type" "driver", "error" #"Error compiling query: .*"}
              output))
      (testing "the error has no query and no metadata in it"
        (is (= #{"stage" "type" "error"}
               (set (keys output))))))))

(deftest ^:parallel normalized-query-test
  (testing "with --validate, a query that is well formed is printed back normalized, as MBQL with named references"
    (is (= {:exit-code 0
            :output    {"query" {"lib/type" "mbql/query"
                                 "stages"   [{"lib/type"     "mbql.stage/mbql"
                                              "source-table" ["public" "orders"]
                                              "joins"        [{"lib/type"   "mbql/join"
                                                               "alias"      "p"
                                                               "strategy"   "left-join"
                                                               "stages"     [{"lib/type"     "mbql.stage/mbql"
                                                                              "source-table" ["public" "products"]}]
                                                               "conditions" [["=" {}
                                                                              ["field" {"base-type" "type/Integer"} "product_id"]
                                                                              ["field"
                                                                               {"base-type" "type/Integer", "join-alias" "p"}
                                                                               "id"]]]}]
                                              "aggregation"  [["sum" {} ["field" {"base-type" "type/Float"} "total"]]]
                                              "breakout"     [["field" {"base-type" "type/Text", "join-alias" "p"} "category"]
                                                              ["field"
                                                               {"base-type" "type/DateTime", "temporal-unit" "month"}
                                                               "created_at"]]
                                              "filters"      [[">" {} ["field" {"base-type" "type/Float"} "total"] 100]]}]}}}
           (run "--query" (example "join.json") "--validate"))))
  (testing "the made-up Table IDs, database ID and :lib/uuids of the pre-pass are not in the output"
    (let [{:keys [output]} (mbql-compile/run ["--query" (example "join.json") "--validate"])]
      (is (not (str/includes? output "database")))
      (is (not (str/includes? output "lib/uuid")))
      (is (not (str/includes? output "lib/metadata"))))))

(deftest ^:parallel lib-uuid-test
  (testing "an :aggregation ref names an aggregation by its :lib/uuid, so that one stays in the output"
    (let [uuid  "00000000-0000-4000-8000-000000000001"
          query {"stages" [{"source-table" ["public" "orders"]
                            "aggregation"  [["count" {"lib/uuid" uuid}]
                                            ["sum" {"lib/uuid" "00000000-0000-4000-8000-000000000002"}
                                             ["field" {"base-type" "type/Float"} "total"]]]
                            "breakout"     [["field" {"base-type" "type/Text"} "status"]]
                            "order-by"     [["desc" {} ["aggregation" {} uuid]]]}]}]
      (is (= {:exit-code 0
              :output    {"query" {"lib/type" "mbql/query"
                                   "stages"   [{"lib/type"     "mbql.stage/mbql"
                                                "source-table" ["public" "orders"]
                                                "aggregation"  [["count" {"lib/uuid" uuid}]
                                                                ["sum" {} ["field" {"base-type" "type/Float"} "total"]]]
                                                "breakout"     [["field" {"base-type" "type/Text"} "status"]]
                                                "order-by"     [["desc" {} ["aggregation" {} uuid]]]}]}}}
             (run-on-query query "--validate"))))))

(deftest ^:parallel output-is-one-line-test
  (testing "the output is one line"
    (is (not (str/includes? (:output (mbql-compile/run ["--query" (example "join-and-breakout.json")])) "\n")))
    (is (not (str/includes? (:output (mbql-compile/run ["--query" (example "join.json") "--validate"])) "\n"))))
  (testing "an error is one line too, also an error in the arguments"
    (is (not (str/includes? (:output (mbql-compile/run ["--query" (example "invalid-unknown-join-alias.json")])) "\n")))
    (is (not (str/includes? (:output (mbql-compile/run ["--nope"])) "\n")))))

(deftest ^:parallel invalid-query-test
  (testing "a query that does not match the schema of MBQL 5: each mistake has the path to it in the JSON"
    (is (= {:exit-code 1
            :output    {"stage"  "validate"
                        "type"   "invalid-query"
                        "error"  "Invalid MBQL 5 query: stages[0].aggregation[0][2][1].base-type: missing required key"
                        "errors" [{"path"    ["stages" 0 "aggregation" 0 2 1 "base-type"]
                                   "message" "missing required key"}]}}
           (run "--query" (example "invalid-missing-base-type.json")))))
  (testing "a table that is not a [schema, table] pair"
    (is (=? {:exit-code 1
             :output    {"stage"  "validate"
                         "type"   "invalid-query"
                         "errors" [{"path" ["stages" 0 "source-table"]}]}}
            (run-on-query {:stages [{:source-table 5}]}))))
  (testing "a clause that MBQL does not have"
    (is (=? {:exit-code 1
             :output    {"stage"  "validate"
                         "errors" [{"path" ["stages" 0 "aggregation" 0], "message" "not a known MBQL clause"}
                                   {"path" ["stages" 0 "aggregation" 0], "message" string?}]}}
            (run-on-query {:stages [{:source-table ["public" "orders"]
                                     :aggregation  [["summ" {} ["field" {:base-type "type/Float"} "total"]]]}]}))))
  (testing "a clause with an argument too few: the error is about the argument, and not about a :lib/uuid"
    (is (= {:exit-code 1
            :output    {"stage"  "validate"
                        "type"   "invalid-query"
                        "error"  "Invalid MBQL 5 query: stages[0].filters[0][3]: missing: the list ends before this element"
                        "errors" [{"path"    ["stages" 0 "filters" 0 3]
                                   "message" "missing: the list ends before this element"}]}}
           (run-on-query {:stages [{:source-table ["public" "orders"]
                                    :filters      [["=" {} ["field" {:base-type "type/Float"} "total"]]]}]}))))
  (testing "a clause that Lib would pad with a null argument, and then take"
    (is (= {:exit-code 1
            :output    {"stage"  "validate"
                        "type"   "invalid-query"
                        "error"  (str "Invalid MBQL 5 query: stages[0].aggregation[0][2]: this is missing, or it is not"
                                      " a value that MBQL has: Lib read it as null")
                        "errors" [{"path"    ["stages" 0 "aggregation" 0 2]
                                   "message" "this is missing, or it is not a value that MBQL has: Lib read it as null"}]}}
           (run-on-query {:stages [{:source-table ["public" "orders"]
                                    :aggregation  [["sum" {}]]}]}))))
  (testing "a join condition that names a join that the query does not have"
    (is (= {:exit-code 1
            :output    {"stage"      "validate"
                        "type"       "invalid-query"
                        "error"      (str "Join \"p\" refers to a column of join \"products\" in its :conditions, and"
                                          " the query has no join with that alias. Its joins are: \"p\".")
                        "join-alias" "products"
                        "clause"     ["field" {"base-type" "type/Integer", "join-alias" "products"} "id"]}}
           (run "--query" (example "invalid-unknown-join-alias.json")))))
  (testing "two refs that disagree about the type of a column"
    (is (=? {:exit-code 1
             :output    {"stage"      "validate"
                         "type"       "invalid-query"
                         "table"      ["public" "orders"]
                         "column"     "total"
                         "base-types" #(= (set %) #{"type/Float" "type/Integer"})}}
            (run-on-query {:stages [{:source-table ["public" "orders"]
                                     :fields       [["field" {:base-type "type/Float"} "total"]]
                                     :filters      [[">" {} ["field" {:base-type "type/Integer"} "total"] 1]]}]})))))

(deftest ^:parallel missing-metadata-test
  (testing "a query that needs metadata it does not carry: the error says what is missing"
    (is (=? {:exit-code 1
             :output    {"stage"  "validate"
                         "type"   "missing-metadata"
                         "needs"  "column-min-max"
                         "error"  #"Binning column \"total\" needs its minimum and maximum.*"
                         "clause" ["field"
                                   {"base-type" "type/Float"
                                    "binning"   {"strategy" "num-bins", "num-bins" 10}
                                    "lib/uuid"  (symbol "nil #_\"key is not present.\"")}
                                   "total"]}}
            (run-on-query {:stages [{:source-table ["public" "orders"]
                                     :aggregation  [["count" {}]]
                                     :breakout     [["field"
                                                     {:base-type "type/Float"
                                                      :binning   {:strategy "num-bins", :num-bins 10}}
                                                     "total"]]}]}))))
  (testing "the same in a later stage, where the binned column is a column of the previous stage"
    (is (=? {:exit-code 1
             :output    {"stage" "validate", "type" "missing-metadata", "needs" "column-min-max"}}
            (run-on-query {:stages [{:source-table ["public" "orders"]
                                     :fields       [["field" {:base-type "type/Float"} "total"]]}
                                    {:aggregation [["count" {}]]
                                     :breakout    [["field"
                                                    {:base-type "type/Float"
                                                     :binning   {:strategy "num-bins", :num-bins 10}}
                                                    "total"]]}]}))))
  (testing "what the query cannot name: the error says which kind of thing is missing"
    (doseq [[needs stage] {"card"               {:source-card 3}
                           "column"             {:source-table ["public" "orders"]
                                                 :filters      [[">" {} ["field" {} 7] 1]]}
                           "foreign-key-target" {:source-table ["public" "orders"]
                                                 :fields       [["field"
                                                                 {:base-type "type/Text", :source-field 3}
                                                                 "category"]]}
                           "segment"            {:source-table ["public" "orders"]
                                                 :filters      [["segment" {} 3]]}}]
      (testing needs
        (is (=? {:exit-code 1
                 :output    {"stage" "validate", "type" "missing-metadata", "needs" needs, "error" string?}}
                (run-on-query {:stages [stage]}))))))
  (testing "a field filter template tag names its column by ID only: with --validate too, it is an error"
    (doseq [argv [[] ["--validate"]]]
      (is (=? {:exit-code 1
               :output    {"stage"        "validate"
                           "type"         "missing-metadata"
                           "needs"        "column"
                           "template-tag" "status"
                           "error"        #"Template tag \"status\" filters on a column.*"}}
              (apply run-on-query
                     {:stages [{:native        "select * from orders where {{status}}"
                                :template-tags {"status" {:type         "dimension"
                                                          :name         "status"
                                                          :display-name "Status"
                                                          :widget-type  "category"
                                                          :dimension    ["field" {:base-type "type/Text"} "status"]}}}]}
                     argv))))))

(deftest ^:parallel read-error-test
  (testing "a file that does not exist"
    (is (=? {:exit-code 1
             :output    {"stage" "read", "error" #"Cannot read the query: .*no-such-file\.json.*"}}
            (run "--query" (example "no-such-file.json")))))
  (testing "a file that is not JSON"
    (is (=? {:exit-code 1
             :output    {"stage" "read", "error" #"The query is not JSON: .*"}}
            (run-on-text "{:stages [{:source-table [\"public\" \"orders\"]}]}"))))
  (testing "JSON that is not an object"
    (is (=? {:exit-code 1
             :output    {"stage" "read", "error" #"The query has to be a JSON object.*"}}
            (run-on-text "[1, 2, 3]"))))
  (testing "JSON that is nested too deeply to read is still JSON, and the error does not say otherwise"
    (is (=? {:exit-code 1
             :output    {"stage" "read", "error" #"Cannot read the query: .*"}}
            (run-on-text (str (str/join (repeat 100000 "[")) (str/join (repeat 100000 "]"))))))))

(deftest ^:parallel constructor-key-test
  (testing "a key named constructor is read like any other key"
    (doseq [k ["other" "constructor"]]
      (testing k
        (testing "a native query with a template tag of that name is well formed"
          (is (=? {:exit-code 0}
                  (run-on-query {:stages [{:native        (str "select {{" k "}}")
                                           :template-tags {k {:type         "text"
                                                              :name         k
                                                              :display-name "T"
                                                              :id           "00000000-0000-0000-0000-000000000001"}}}]}
                                "--validate"))))
        (testing "a key that field options do not have is the key that the error names"
          (is (=? {:exit-code 1
                   :output    {"stage"  "validate"
                               "errors" [{"path"    ["stages" 0 "filters" 0 2 1 k]
                                          "message" "disallowed key"}]}}
                  (run-on-query {:stages [{:source-table ["public" "orders"]
                                           :filters      [[">" {} ["field" {:base-type "type/Integer", k {:x 1}} "total"]
                                                           1]]}]}))))
        (testing "a key that a query does not have is not what makes the query something other than a JSON object"
          (is (=? {:exit-code 1
                   :output    {"stage" "validate"}}
                  (run-on-query {:stages [{:source-table 5}], k 1}))))))))

(deftest ^:parallel number-test
  (let [query-text (fn [number-text]
                     (str "{\"stages\": [{\"source-table\": [\"public\", \"orders\"], \"filters\": [[\"=\", {},"
                          " [\"field\", {\"base-type\": \"type/BigInteger\"}, \"id\"], " number-text "]]}]}"))]
    (testing "a number that JavaScript reads as it is written is printed as it is written in the normalized query"
      (doseq [number-text ["12345" "9007199254740991" "-9007199254740991" "1.5" "1e+300"]]
        (testing number-text
          (let [{:keys [exit-code output]} (with-query-file (query-text number-text)
                                             #(mbql-compile/run ["--query" % "--validate"]))]
            (is (= 0 exit-code))
            (is (str/includes? output (str "\"id\"]," number-text "]]")))))))
    (testing "an integer that JavaScript reads as another integer is an error, and not a query with another number"
      (doseq [number-text ["9007199254740993" "1234567890123456789" "-1234567890123456789"]]
        (testing number-text
          (is (= {:exit-code 1
                  :output    {"stage" "read"
                              "error" (str "The query has the integer " number-text ". This tool reads a number the"
                                           " way JavaScript does, and it reads an integer exactly only up to"
                                           " 9007199254740991.")}}
                 (run-on-text (query-text number-text)))))))
    (testing "a number that is too large for JavaScript is an error, and not a query with a null"
      (is (= {:exit-code 1
              :output    {"stage" "read", "error" "The query has the number 1e400, which is too large to read."}}
             (run-on-text (query-text "1e400")))))))

(deftest ^:parallel driver-test
  (let [query    {:stages [{:source-table ["public" "orders"]
                            :expressions  [["/" {"lib/expression-name" "half"}
                                            ["field" {:base-type "type/Float"} "total"]
                                            2]]
                            :fields       [["expression" {:base-type "type/Float"} "half"]]}]}
        expected (fn [float-type]
                   {:exit-code 0
                    :output    {"sql"    (sql (str "SELECT CAST(\"public\".\"orders\".\"total\" AS " float-type ")")
                                              "/ 2.0 AS \"half\""
                                              "FROM \"public\".\"orders\""
                                              "LIMIT 1048575")
                                "params" []}})]
    (testing "the SQL is that of PostgreSQL, unless --driver says otherwise"
      (is (= (expected "DOUBLE PRECISION")
             (run-on-query query)))
      (is (= (expected "DOUBLE PRECISION")
             (run-on-query query "--driver" "postgres"))))
    (testing "--driver sql selects the generic SQL driver"
      (is (= (expected "double")
             (run-on-query query "--driver" "sql"))))))

(deftest ^:parallel metadata-test
  (let [query    {:stages [{:source-table ["public" "orders"]
                            :aggregation  [["count" {}]]
                            :breakout     [["field"
                                            {:base-type "type/Float", :binning {:strategy "num-bins", :num-bins 10}}
                                            "total"]]}]}
        metadata {:fields [{:table       "orders"
                            :name        "total"
                            :base-type   "type/Float"
                            :fingerprint {:type {"type/Number" {:min 0, :max 200}}}}]}]
    (testing "binning needs the minimum and the maximum of the column, which --metadata gives: 10 bins from 0 to 200"
      (let [bin "FLOOR(\"public\".\"orders\".\"total\" / 20.0) * 20.0"]
        (is (= {:exit-code 0
                :output    {"sql"    (sql "SELECT" bin "AS \"total\", COUNT(*) AS \"count\""
                                          "FROM \"public\".\"orders\""
                                          "GROUP BY" bin
                                          "ORDER BY" bin "ASC")
                            "params" []}}
               (run-on-query-and-metadata query metadata)))))
    (testing "without the fingerprint the same query is an error, with --metadata too"
      (is (=? {:exit-code 1
               :output    {"stage" "validate", "type" "missing-metadata", "needs" "column-min-max"}}
              (run-on-query-and-metadata query (update-in metadata [:fields 0] dissoc :fingerprint)))))
    (testing "--validate takes the metadata too"
      (is (=? {:exit-code 0, :output {"query" map?}}
              (run-on-query-and-metadata query metadata "--validate"))))
    (testing "a binned column in the condition of a join is an error of the stage compile, and not SQL"
      (is (= {:exit-code 1
              :output    {"stage" "compile"
                          "type"  "driver"
                          "error" (str "Error compiling query: Error compiling :field clause: Cannot bin a column"
                                       " without the :min-value and the :bin-width of its bins. The query processor"
                                       " works them out for a binned column in a stage, and not for one in the"
                                       " :conditions or the :fields of a join.")}}
             (let [binned-total (first (get-in query [:stages 0 :breakout]))
                   price        ["field" {:base-type "type/Float", :join-alias "p"} "price"]]
               (run-on-query-and-metadata
                {:stages [{:source-table ["public" "orders"]
                           :aggregation  [["count" {}]]
                           :joins        [{:alias      "p"
                                           :stages     [{:source-table ["public" "products"]}]
                                           :conditions [["=" {} binned-total price]]}]}]}
                metadata)))))
    (testing "a table whose columns the metadata lists is selected by name, and not with *"
      (is (= {:exit-code 0
              :output    {"sql"    "SELECT \"public\".\"orders\".\"total\" AS \"total\" FROM \"public\".\"orders\" LIMIT 1048575"
                          "params" []}}
             (run-on-query-and-metadata {:stages [{:source-table ["public" "orders"]}]} metadata))))
    (testing "a ref to a column that the metadata does not list is an error"
      (is (=? {:exit-code 1
               :output    {"stage" "validate", "type" "invalid-query", "column" "totl", "columns" ["total"]}}
              (run-on-query-and-metadata {:stages [{:source-table ["public" "orders"]
                                                    :aggregation  [["sum" {} ["field" {:base-type "type/Float"} "totl"]]]}]}
                                         metadata))))
    (testing "metadata that is not well formed is an error of the stage validate"
      (is (=? {:exit-code 1
               :output    {"stage" "validate", "type" "invalid-metadata", "error" #"Invalid metadata.*"}}
              (run-on-query-and-metadata query {:fields [{:name "total"}]}))))
    (testing "a metadata file that cannot be read, or that is not JSON, is an error of the stage read"
      (is (=? {:exit-code 1
               :output    {"stage" "read", "error" #"Cannot read the metadata: .*no-such-file\.json.*"}}
              (run-on-query query "--metadata" (example "no-such-file.json"))))
      (is (=? {:exit-code 1
               :output    {"stage" "read", "error" #"The metadata has to be a JSON object.*"}}
              (with-query-file "[]" #(run-on-query query "--metadata" %)))))))

(deftest ^:parallel usage-test
  (testing "no --query"
    (is (= {:exit-code 1
            :output    {"stage" "usage", "error" "Missing --query FILE."}}
           (run))))
  (testing "--query with no file"
    (is (=? {:exit-code 1
             :output    {"stage" "usage", "error" #".*--query.*"}}
            (run "--query"))))
  (testing "an option that the tool does not have"
    (is (=? {:exit-code 1
             :output    {"stage" "usage", "error" #".*--output.*"}}
            (run "--query" (example "join.json") "--output" "o.json"))))
  (testing "a driver that the tool does not have: the error lists the ones it has"
    (is (= {:exit-code 1
            :output    {"stage" "usage", "error" "Unknown --driver \"h2\". The drivers are: postgres, sql."}}
           (run "--query" (example "expression.json") "--driver" "h2"))))
  (testing "the file with no --query in front of it"
    (is (=? {:exit-code 1
             :output    {"stage" "usage", "error" #".*join\.json.*"}}
            (run (example "join.json")))))
  (testing "--help prints the usage, which is not JSON"
    (is (=? {:exit-code 0
             :output    #"(?s)Usage: mbql-compile --query FILE.*"}
            (mbql-compile/run ["--help"]))))
  (testing "--validate needs a query too"
    (is (= {:exit-code 1
            :output    {"stage" "usage", "error" "Missing --query FILE."}}
           (run "--validate")))))

(defn- run-main
  "Call the entry point of the script with `argv`. Returns what it wrote to standard output, and the exit code that it
  set for the process. The exit code of the process that runs the tests is put back."
  [& argv]
  (let [written   (atom [])
        write     (.-write js/process.stdout)
        exit-code (.-exitCode js/process)]
    (try
      (set! (.-write js/process.stdout) (fn [text & _]
                                          (swap! written conj text)
                                          true))
      (apply mbql-compile/-main argv)
      {:exit-code (.-exitCode js/process)
       :written   (str/join @written)}
      (finally
        (set! (.-write js/process.stdout) write)
        (set! (.-exitCode js/process) exit-code)))))

;;; not parallel: it sets the exit code of the process, and replaces what writes to standard output
(deftest main-test
  (testing "a query that compiles: the process exits with 0, and prints one line of JSON"
    (let [{:keys [exit-code written]} (run-main "--query" (example "join-and-breakout.json"))]
      (is (= 0 exit-code))
      (is (str/ends-with? written "\n"))
      (is (= 1 (count (str/split-lines written))))
      (is (= ["sql" "params"] (keys (js->clj (js/JSON.parse written)))))))
  (testing "a query that is well formed and does not compile: the process exits with 1"
    (let [query                       {:stages     [{:source-table ["public" "orders"]}]
                                       :parameters [{:type   "number/="
                                                     :target ["dimension" ["field" "id" {:base-type "type/Integer"}]]
                                                     :value  [5]}]}
          {:keys [exit-code written]} (with-query-file (js/JSON.stringify (clj->js query)) #(run-main "--query" %))]
      (is (= 1 exit-code))
      (is (= 1 (count (str/split-lines written))))
      (is (=? {"stage" "preprocess", "type" "unsupported-feature", "error" string?}
              (js->clj (js/JSON.parse written))))))
  (testing "a query that is not: the process exits with 1, and prints the error as one line of JSON"
    (let [{:keys [exit-code written]} (run-main "--query" (example "invalid-missing-base-type.json"))]
      (is (= 1 exit-code))
      (is (str/ends-with? written "\n"))
      (is (= 1 (count (str/split-lines written))))
      (is (=? {"stage" "validate", "type" "invalid-query", "error" string?}
              (js->clj (js/JSON.parse written)))))))
