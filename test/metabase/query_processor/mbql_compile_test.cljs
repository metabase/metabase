(ns metabase.query-processor.mbql-compile-test
  "Tests for the `mbql-compile` command-line tool. They run in Node, and call the tool as a function."
  (:require
   ["fs" :as fs]
   ["os" :as os]
   ["path" :as path]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase.query-processor.mbql-compile :as mbql-compile]
   [metabase.test-runner.assert-exprs.approximately-equal]))

(comment metabase.test-runner.assert-exprs.approximately-equal/keep-me)

(def ^:private examples-directory
  "The example queries that come with the tool. The path is relative to the root of the repository, which is where the
  tests run."
  "test_resources/mbql_compile/examples")

(defn- example [file-name]
  (path/join examples-directory file-name))

(defn- run
  "Run the tool with the command-line arguments `argv`. Returns its exit code and its output, parsed from JSON."
  [& argv]
  (let [{:keys [exit-code output]} (mbql-compile/run (vec argv))]
    {:exit-code exit-code
     :output    (js->clj (js/JSON.parse output))}))

(defn- run-on-text
  "Run the tool on a file that contains `text`."
  [text]
  (let [directory (fs/mkdtempSync (path/join (os/tmpdir) "mbql-compile-test-"))
        file      (path/join directory "query.json")]
    (try
      (fs/writeFileSync file text)
      (run "--query" file)
      (finally
        (fs/rmSync directory #js {:recursive true})))))

(defn- run-on-query
  "Run the tool on `query`, written to a file as JSON."
  [query]
  (run-on-text (js/JSON.stringify (clj->js query))))

(deftest ^:parallel examples-test
  (let [file-names (filter #(str/ends-with? % ".json") (fs/readdirSync examples-directory))]
    (is (seq file-names))
    (doseq [file-name file-names]
      (testing file-name
        (if (str/starts-with? file-name "invalid-")
          (is (=? {:exit-code 1, :output {"stage" "validate"}}
                  (run "--query" (example file-name))))
          (let [{:keys [exit-code output]} (run "--query" (example file-name))]
            (is (= 0 exit-code))
            (is (= ["public" "orders"]
                   (get-in output ["query" "stages" 0 "source-table"])))))))))

(deftest ^:parallel normalized-query-test
  (testing "a query that is well formed is printed back normalized, as MBQL with named references"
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
           (run "--query" (example "join.json")))))
  (testing "the made-up Table IDs, database ID and :lib/uuids of the pre-pass are not in the output"
    (let [{:keys [output]} (mbql-compile/run ["--query" (example "join.json")])]
      (is (not (str/includes? output "database")))
      (is (not (str/includes? output "lib/uuid")))
      (is (not (str/includes? output "lib/metadata"))))))

(deftest ^:parallel pretty-test
  (testing "the output is one line"
    (is (not (str/includes? (:output (mbql-compile/run ["--query" (example "join.json")])) "\n"))))
  (testing "--pretty indents it"
    (is (str/starts-with? (:output (mbql-compile/run ["--query" (example "join.json") "--pretty"]))
                          "{\n  \"query\": {\n")))
  (testing "--pretty indents an error too, also an error in the arguments"
    (is (str/starts-with? (:output (mbql-compile/run ["--pretty" "--nope"]))
                          "{\n  \"stage\": \"usage\",\n"))))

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
                                                     "total"]]}]})))))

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
            (run-on-text "[1, 2, 3]")))))

(deftest ^:parallel usage-test
  (testing "no --query"
    (is (= {:exit-code 1
            :output    {"stage" "usage", "error" "Missing --query FILE."}}
           (run))))
  (testing "an option that the tool does not have"
    (is (=? {:exit-code 1
             :output    {"stage" "usage", "error" #".*--metadata.*"}}
            (run "--query" (example "join.json") "--metadata" "m.json"))))
  (testing "--help prints the usage, which is not JSON"
    (is (=? {:exit-code 0
             :output    #"(?s)Usage: mbql-compile --query FILE.*"}
            (mbql-compile/run ["--help"])))))
