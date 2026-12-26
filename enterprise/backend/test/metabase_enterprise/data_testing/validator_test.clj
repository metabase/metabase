(ns metabase-enterprise.data-testing.validator-test
  "The checks of [[validator/validate]]: declared and unused inputs, leftover references after the rewrite, table labels
  and the required expectation. Pure — no warehouse."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.data-testing.compile :as data-testing.compile]
   [metabase-enterprise.data-testing.errors :as errors]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.data-testing.validator :as validator]
   [metabase.driver :as driver])
  (:import
   (clojure.lang ExceptionInfo)))

(defn- sql-input [schema name]
  {:table {:schema schema :name name} :format :sql :sql "SELECT 1"})

(deftest missing-inputs-complete-test
  (testing "no missing inputs when every referenced table is declared"
    (is (= [] (#'validator/missing-inputs
               [(sql-input "PUBLIC" "PEOPLE") (sql-input "PUBLIC" "ORDERS")]
               #{{:schema "PUBLIC" :name "PEOPLE"} {:schema "PUBLIC" :name "ORDERS"}} "PUBLIC")))))

(deftest missing-inputs-undeclared-test
  (testing "an undeclared referenced table is reported"
    (is (= [{:schema "PUBLIC" :name "ORDERS"}]
           (#'validator/missing-inputs
            [(sql-input "PUBLIC" "PEOPLE")]
            #{{:schema "PUBLIC" :name "PEOPLE"} {:schema "PUBLIC" :name "ORDERS"}} "PUBLIC"))))
  (testing "with nothing declared, every referenced table is reported"
    (is (= #{{:schema nil :name "PEOPLE"} {:schema nil :name "ORDERS"}}
           (set (#'validator/missing-inputs [] #{{:schema nil :name "PEOPLE"} {:schema nil :name "ORDERS"}} "PUBLIC"))))))

(deftest missing-inputs-schema-defaulting-test
  (testing "a bare reference is covered by a declared input in the driver's default schema"
    ;; H2 default-schema is PUBLIC: bare PEOPLE ⇔ PUBLIC.PEOPLE. This is the case Alex's runner
    ;; test hits (transform reads bare PEOPLE, input declares {:schema PUBLIC}).
    (is (= [] (#'validator/missing-inputs [(sql-input "PUBLIC" "PEOPLE")] #{{:schema nil :name "PEOPLE"}} "PUBLIC"))))
  (testing "a bare reference is NOT covered by a declared input in a non-default schema"
    (is (= [{:schema nil :name "PEOPLE"}]
           (#'validator/missing-inputs [(sql-input "OTHER" "PEOPLE")] #{{:schema nil :name "PEOPLE"}} "PUBLIC"))))
  (testing "an explicitly-schemaed reference requires an exact schema match"
    (is (= [{:schema "ANALYTICS" :name "PEOPLE"}]
           (#'validator/missing-inputs [(sql-input "PUBLIC" "PEOPLE")] #{{:schema "ANALYTICS" :name "PEOPLE"}} "PUBLIC")))))

(deftest unused-inputs-test
  (testing "no unused inputs when every declared input is read"
    (is (= [] (#'validator/unused-inputs [(sql-input "PUBLIC" "PEOPLE")] #{{:schema nil :name "PEOPLE"}} "PUBLIC"))))
  (testing "a declared input the transform does not read is reported (stale/typo'd fake)"
    (is (= [{:schema "PUBLIC" :name "ORDERZ"}]
           (#'validator/unused-inputs [(sql-input "PUBLIC" "PEOPLE") (sql-input "PUBLIC" "ORDERZ")]
                                      #{{:schema nil :name "PEOPLE"}} "PUBLIC"))))
  (testing "matching is one rule shared with missing-inputs: bare read ⇔ default-schema input"
    (is (= [] (#'validator/unused-inputs [(sql-input "PUBLIC" "PEOPLE")] #{{:schema nil :name "PEOPLE"}} "PUBLIC")))))

(deftest surviving-references-test
  (testing "Guard B: empty when every rewritten reference is a temp table and nothing dangles"
    (is (= [] (#'validator/surviving-references
               #{{:schema nil :name "MB_T1"} {:schema nil :name "MB_T2"}}
               #{"MB_T1" "MB_T2"} #{}))))
  (testing "a real table the rewrite missed is reported, labelled schema.name"
    (is (= ["github_mart.stg_x"]
           (#'validator/surviving-references
            #{{:schema nil :name "MB_T1"} {:schema "github_mart" :name "stg_x"}}
            #{"MB_T1"} #{}))))
  (testing "a dangling column-qualifier (missing-table-alias) is reported"
    (is (= ["people"]
           (#'validator/surviving-references #{{:schema nil :name "MB_T1"}} #{"MB_T1"} #{"people"}))))
  (testing "both survivor kinds combine, deduped and sorted"
    (is (= ["a_table" "people"]
           (#'validator/surviving-references
            #{{:schema nil :name "MB_T1"} {:schema nil :name "a_table"}}
            #{"MB_T1"} #{"people" "a_table"})))))

(deftest table-label-test
  (testing "table-label renders schema.name, or bare name when schema unknown — never a raw map"
    (is (= "PEOPLE" (validator/table-label {:schema nil :name "PEOPLE"})))
    (is (= "PUBLIC.PEOPLE" (validator/table-label {:schema "PUBLIC" :name "PEOPLE"})))))

(deftest missing-inputs-schema-direction-test
  (testing "a qualified reference matches a declared input in the same explicit schema"
    (is (= [] (#'validator/missing-inputs [(sql-input "PUBLIC" "PEOPLE")] #{{:schema "PUBLIC" :name "PEOPLE"}} "PUBLIC"))))
  (testing "schema defaulting is one-directional and fails closed: a DEFAULT-SCHEMA-qualified
            reference is NOT covered by a bare-declared input — the author must qualify the input.
            Safe (errs toward rejection, never a false pass); strict by design for LLM authors."
    (is (= [{:schema "PUBLIC" :name "PEOPLE"}]
           (#'validator/missing-inputs [(sql-input nil "PEOPLE")] #{{:schema "PUBLIC" :name "PEOPLE"}} "PUBLIC")))))

(deftest missing-inputs-name-mismatch-test
  (testing "same schema, different name is not a match"
    (is (= [{:schema "PUBLIC" :name "ORDERS"}]
           (#'validator/missing-inputs [(sql-input "PUBLIC" "PEOPLE")] #{{:schema "PUBLIC" :name "ORDERS"}} "PUBLIC")))))

(defn- refusal
  "The `:error-type` that [[validator/validate]] throws for `args` on Postgres, or nil when it accepts them."
  [args]
  (driver/the-initialized-driver :postgres)
  (try
    (validator/validate :postgres args)
    nil
    (catch ExceptionInfo e
      (:error-type (ex-data e)))))

(def ^:private complete-test
  "A test whose inputs cover what its query reads and whose query reads only temp tables."
  {:inputs              [(sql-input "PUBLIC" "PEOPLE")]
   :referenced-tables   #{{:schema "PUBLIC" :name "PEOPLE"}}
   :rewritten-query "SELECT ID FROM MB_T1"
   :replacements        {{:schema "PUBLIC" :table "PEOPLE"} {:db nil :schema nil :table "MB_T1"}
                         {:table "PEOPLE"}                  {:db nil :schema nil :table "MB_T1"}}
   :default-schema      "PUBLIC"})

(deftest no-expectations-test
  (testing "a test that checks nothing is refused"
    (is (= ::errors/no-expectations
           (refusal (assoc complete-test :expectations [])))))
  (testing "the same test with one expectation is accepted"
    (is (nil? (refusal (assoc complete-test :expectations [{:type :empty :name "none" :sql "SELECT * FROM PEOPLE"}])))))
  (testing "missing inputs are reported before missing expectations"
    (is (= ::errors/missing-inputs
           (refusal (assoc complete-test :inputs [] :expectations []))))))

(deftest output-token-test
  (let [test-reading-output (-> complete-test
                                (assoc :expectations [{:type :empty :name "none" :sql "SELECT * FROM {{output}}"}])
                                (assoc-in [:replacements {:table data-testing.compile/output-name}]
                                          {:db nil :schema nil :table "MB_OUT"}))]
    (testing "with the output token set, an expectation reading `{{output}}` reads only temp tables"
      (is (nil? (refusal (assoc test-reading-output :output-token "{{output}}")))))
    (testing "without the output token, the same expectation's SQL cannot be parsed"
      (is (= ::errors/unparseable-source
             (refusal test-reading-output))))))

(deftest unknown-placeholder-test
  (let [card-test (-> complete-test
                      (assoc-in [:replacements {:table data-testing.compile/output-name}]
                                {:db nil :schema nil :table "MB_OUT"})
                      (assoc :output-token "{{output}}"))
        with-sql  (fn [args sql] (assoc args :expectations [{:type :empty :name "check" :sql sql}]))
        refused   (fn [args]
                    (try
                      (validator/validate :postgres args)
                      nil
                      (catch ExceptionInfo e
                        {:error-type (:error-type (ex-data e)) :message (ex-message e)})))]
    (driver/the-initialized-driver :postgres)
    (testing "control: the output token, with or without spaces inside its braces, is accepted"
      (is (nil? (refused (with-sql card-test "SELECT * FROM {{output}} JOIN {{ output }} o2 ON 1 = 1")))))
    (testing "any other placeholder is refused, naming it and the expectation"
      (is (= {:error-type ::errors/unknown-placeholder
              :message    (str "Expectation \"check\" uses placeholders a test does not know: {{OUTPUT}}, {{ other }}. "
                               "Write {{output}} for the output of the query under test.")}
             (refused (with-sql card-test "SELECT * FROM {{OUTPUT}} WHERE x = '{{ other }}'")))))
    (testing "a transform test has no placeholders: braces in a string literal are its SQL's own"
      (is (nil? (refused (with-sql complete-test "SELECT '{{x}}' AS a FROM PEOPLE")))))))

;;; ------------------------------------------------ Missing input columns ------------------------------------------------

(def ^:private people-test
  "A test of a query that reads `ID` and `SOURCE` of `PUBLIC.PEOPLE`, with one expectation."
  (assoc complete-test
         :expectations [{:type :empty :name "none" :sql "SELECT * FROM PEOPLE"}]
         :columns-read #{{:schema "PUBLIC" :name "PEOPLE" :column "ID"}
                         {:schema "PUBLIC" :name "PEOPLE" :column "SOURCE"}}
         :ignore-case? false))

(defn- validation-refusal
  "The refusal of `validator/validate` on Postgres with `args`, with its `:columns`, or nil."
  [args]
  (driver/the-initialized-driver :postgres)
  (data-testing.test-util/refusal #(validator/validate :postgres args) :columns))

(defn- people-rows-input
  "A rows input standing in for `PUBLIC.PEOPLE`, the table `people-test` reads, declaring `column-names`."
  [& column-names]
  (assoc (apply data-testing.test-util/people-rows-input column-names) :table {:schema "PUBLIC" :name "PEOPLE"}))

(deftest missing-input-columns-test
  (testing "control: a rows input declaring every column the query reads is accepted"
    (is (nil? (validation-refusal (assoc people-test :inputs [(people-rows-input "ID" "SOURCE")])))))
  (testing "a rows input lacking a column the query reads is refused, naming the table and the column"
    (is (=? {:error-type ::errors/missing-input-columns
             :columns    {"PUBLIC.PEOPLE" ["SOURCE"]}
             :message    #"(?s).*PUBLIC\.PEOPLE: SOURCE.*"}
            (validation-refusal (assoc people-test :inputs [(people-rows-input "ID" "NAME")])))))
  (testing "on a database that keeps case, a name that differs only in case is missing; `columns` gives the table's spelling, and the message gives the input's"
    (is (=? {:error-type ::errors/missing-input-columns
             :columns    {"PUBLIC.PEOPLE" ["ID"]}
             :message    #"(?s).*ID \(declared as id, which differs in case\).*"}
            (validation-refusal (assoc people-test :inputs [(people-rows-input "id" "SOURCE")])))))
  (testing "on a database that ignores case, a name that differs only in case is the column"
    (is (nil? (validation-refusal (assoc people-test :inputs [(people-rows-input "id" "source")] :ignore-case? true)))))
  (testing "on a database that ignores case, a declared name with upper- and lower-case letters is the column"
    (is (nil? (validation-refusal (assoc people-test :inputs [(people-rows-input "Id" "Source")] :ignore-case? true)))))
  (testing "an input given as SQL declares no columns, so nothing is checked"
    (is (nil? (validation-refusal (assoc people-test :inputs [(sql-input "PUBLIC" "PEOPLE")])))))
  (testing "with no columns read, as when the parser reports an error, nothing is checked"
    (is (nil? (validation-refusal (assoc people-test :inputs [(people-rows-input "ID")] :columns-read nil))))))

(def ^:private mixed-case-test
  "A test of a query that reads `id` and `CreatedAt` of `public.events`, on a database that keeps case, such as
  Postgres."
  (assoc complete-test
         :inputs            []
         :referenced-tables #{{:schema "public" :name "events"}}
         :expectations      [{:type :empty :name "none" :sql "SELECT * FROM PEOPLE"}]
         :columns-read      #{{:schema "public" :name "events" :column "id"}
                              {:schema "public" :name "events" :column "CreatedAt"}}
         :default-schema    "public"
         :ignore-case?      false))

(defn- events-input
  [& column-names]
  (assoc (apply people-rows-input column-names) :table {:schema "public" :name "events"}))

(deftest missing-input-columns-with-mixed-case-names-test
  (testing "a column whose name has an upper-case letter is required, by the table's spelling"
    (is (=? {:error-type ::errors/missing-input-columns
             :columns    {"public.events" ["CreatedAt"]}}
            (validation-refusal (assoc mixed-case-test :inputs [(events-input "id")])))))
  (testing "control: an input that spells `CreatedAt` as the table does is accepted"
    (is (nil? (validation-refusal (assoc mixed-case-test :inputs [(events-input "id" "CreatedAt")])))))
  (testing "an input that spells its table in another case is checked against that table"
    (is (=? {:error-type ::errors/missing-input-columns
             :columns    {"PUBLIC.Events" ["CreatedAt"]}}
            (validation-refusal (assoc mixed-case-test
                                       :inputs [(assoc (events-input "id") :table {:schema "PUBLIC" :name "Events"})])))))
  (testing "of two tables read whose names differ only in case, an input is checked against both, as the rewrite replaces both with it"
    (is (=? {:error-type ::errors/missing-input-columns
             :columns    {"public.Events" ["CreatedAt"]}}
            (validation-refusal (assoc mixed-case-test
                                       :inputs       [(assoc (events-input "id") :table {:schema "public" :name "Events"})]
                                       :columns-read #{{:schema "public" :name "Events" :column "id"}
                                                       {:schema "public" :name "events" :column "CreatedAt"}}))))))

;;; ---------------------------------------------- Expectation SQL ----------------------------------------------

(deftest validate-returns-expectation-sql-as-written-test
  (let [returned (fn [driver sql]
                   (driver/the-initialized-driver driver)
                   (get (validator/validate driver (assoc complete-test :expectations [{:type :empty :name "check" :sql sql}]))
                        "check"))]
    (testing "a form that SQLGlot would rebuild with another value comes back as its author wrote it"
      (is (= "SELECT * FROM MB_T1 AS PEOPLE WHERE ID > 0x1F"
             (returned :postgres "SELECT * FROM PEOPLE WHERE ID > 0x1F")))
      (is (= "SELECT * FROM MB_T1 AS PEOPLE WHERE ID DIV 2 = 1"
             (returned :mysql "SELECT * FROM PEOPLE WHERE ID DIV 2 = 1")))
      (is (= "SELECT * FROM MB_T1 AS PEOPLE WHERE LOG10(ID) = 1"
             (returned :mysql "SELECT * FROM PEOPLE WHERE LOG10(ID) = 1")))
      (is (= "SELECT * FROM MB_T1 AS PEOPLE WHERE !ID + 1 = 1"
             (returned :mysql "SELECT * FROM PEOPLE WHERE !ID + 1 = 1"))))))

(defn- parser-internals
  "The parser's own workings in `message`: SQLGlot's class names and terminal escape codes."
  [message]
  (re-seq #"<class 'sqlglot|\u001b" message))

(deftest unparseable-sql-refusal-reads-as-the-parser-diagnostic-test
  (let [sql "SELECT a FROM t WHERE ("]
    (testing "an expectation that does not parse is refused with the diagnostic cleaned of the parser's internals"
      (driver/the-initialized-driver :postgres)
      (let [{:keys [error-type message]}
            (data-testing.test-util/refusal
             #(validator/validate :postgres (assoc complete-test
                                                   :expectations [{:type :empty :name "check" :sql sql}])))]
        (is (= ::errors/unparseable-source error-type))
        (is (nil? (parser-internals message)) (pr-str message))))))

(deftest validate-returns-the-sql-a-run-executes-for-each-expectation-test
  (testing "validate returns, by expectation name, each SQL expectation as written but for its tables, which a run executes"
    (driver/the-initialized-driver :postgres)
    (is (= {"later ids"  "SELECT * FROM MB_T1 AS PEOPLE WHERE ID > 1 -- c"
            "rows match" "SELECT ID FROM MB_T1 AS PEOPLE"}
           (validator/validate :postgres
                               (assoc complete-test
                                      :expectations [{:type :empty :name "later ids" :sql "SELECT * FROM PEOPLE WHERE ID > 1 -- c"}
                                                     {:type :equals :name "rows match" :format :sql :sql "SELECT ID FROM PEOPLE"}
                                                     {:type    :equals :name "written rows" :format :rows
                                                      :columns [{:name "ID" :cast_type "integer"}] :rows [{"ID" 1}]}]))))))

;;; ------------------------------------- The tables that expectation SQL reads -------------------------------------

(defn- expectation-refusal
  "The refusal of `validator/validate` on `driver` for a test of a query that reads `table`, in a database whose
  default schema is `default-schema`, with an input for `table` and one expectation whose SQL is `expectation-sql`;
  or the SQL a run executes for the expectation when nothing is refused."
  [driver default-schema {:keys [schema name] :as table} expectation-sql]
  (driver/the-initialized-driver driver)
  (let [input        (sql-input schema name)
        replacements (data-testing.compile/table-replacements [{:schema nil :name data-testing.compile/output-name}]
                                                              {input "mb_in"} "mb_out" default-schema)
        args         {:inputs            [input]
                      :expectations      [{:type :empty :name "check" :sql expectation-sql}]
                      :referenced-tables #{table}
                      :rewritten-query   "SELECT id FROM mb_in"
                      :replacements      replacements
                      :output-token      "{{output}}"
                      :default-schema    default-schema}]
    (data-testing.test-util/refusal-or #(validator/validate driver args) #(get % "check")
                                       :references :expectation)))

(deftest expectation-sql-reads-only-the-tables-the-test-stands-in-for-test
  (let [people {:schema "public" :name "people"}]
    (testing "control: an expectation that reads the input's table, qualified or bare, runs on the input"
      (is (= "SELECT * FROM mb_in AS people"
             (expectation-refusal :postgres "public" people "SELECT * FROM public.people")))
      (is (= "SELECT * FROM mb_in AS people"
             (expectation-refusal :postgres "public" people "SELECT * FROM people"))))
    (testing "control: an expectation that reads the output and the input runs on both"
      (is (= "SELECT * FROM mb_out AS __mb_output JOIN mb_in AS p ON p.id = __mb_output.id"
             (expectation-refusal :postgres "public" people
                                  "SELECT * FROM {{output}} JOIN public.people AS p ON p.id = __mb_output.id"))))
    (testing "control: an expectation that reads a table with no input is refused"
      (is (=? {:error-type  ::errors/unremapped-reference
               :references  ["analytics.orders"]
               :expectation "check"}
              (expectation-refusal :postgres "public" people "SELECT * FROM analytics.orders"))))
    (testing "an expectation that reads a table of the input's name in another schema is refused, naming the table"
      (is (=? {:error-type  ::errors/unremapped-reference
               :references  ["analytics.people"]
               :expectation "check"
               :message     "The SQL of expectation \"check\" reads table(s) this test does not stand in for: analytics.people. An expectation may only read the declared inputs of its test and, when the query under test has an output, that output."}
              (expectation-refusal :postgres "public" people "SELECT * FROM analytics.people"))))
    (testing "control: an input outside the default schema is not read by a bare name"
      (is (=? {:error-type ::errors/unremapped-reference
               :references ["people"]}
              (expectation-refusal :postgres "public" {:schema "analytics" :name "people"} "SELECT * FROM people")))))
  (testing "on MySQL, where a table has no schema in Metabase"
    (let [orders {:schema nil :name "orders"}]
      (testing "control: an expectation that reads the bare name runs on the input"
        (is (= "SELECT * FROM mb_in AS orders"
               (expectation-refusal :mysql nil orders "SELECT * FROM orders"))))
      (testing "an expectation that qualifies the table with a database name is refused"
        (is (=? {:error-type ::errors/unremapped-reference
                 :references ["mydb.orders"]}
                (expectation-refusal :mysql nil orders "SELECT * FROM mydb.orders"))))
      (testing "the query under test is refused for the same reference: its input does not match"
        (is (= [{:schema "mydb" :name "orders"}]
               (#'validator/missing-inputs [(sql-input nil "orders")]
                                           (data-testing.compile/referenced-tables :mysql "SELECT id FROM mydb.orders")
                                           nil)))))))

;;; ------------------------------------- References that differ only in their catalog -------------------------------------

;; A test input stands in for a table by its schema and name, so two references that differ only in the catalog
;; written before the schema read the one temp table. A test whose SQL names one schema.table under two catalogs is
;; refused: it cannot tell which tables the SQL names.

(defn- two-catalogs-refusal
  "The refusal of `validator/validate` that [[expectation-refusal]] gives, with the tables and catalogs it names."
  [driver default-schema table expectation-sql]
  (driver/the-initialized-driver driver)
  (let [input        (sql-input (:schema table) (:name table))
        replacements (data-testing.compile/table-replacements [] {input "mb_in"} "mb_out" default-schema)]
    (data-testing.test-util/refusal-or
     #(validator/validate driver {:inputs            [input]
                                  :expectations      [{:type :empty :name "check" :sql expectation-sql}]
                                  :referenced-tables #{table}
                                  :rewritten-query   "SELECT id FROM mb_in"
                                  :replacements      replacements
                                  :default-schema    default-schema})
     #(get % "check")
     :references :expectation :tables :catalogs)))

(deftest expectation-sql-comparing-one-table-in-two-catalogs-is-refused-test
  (let [orders {:schema "dbo" :name "orders"}]
    (testing "control: two reads of dbo.orders, both two-part, run on the one input"
      (is (= "SELECT id FROM mb_in AS orders EXCEPT SELECT id FROM mb_in AS orders"
             (expectation-refusal :postgres "dbo" orders
                                  "SELECT id FROM dbo.orders EXCEPT SELECT id FROM dbo.orders"))))
    (testing "control: two different schemas with the same table name are refused"
      (is (=? {:error-type ::errors/unremapped-reference
               :references ["other.orders"]}
              (expectation-refusal :postgres "dbo" orders
                                   "SELECT id FROM dbo.orders EXCEPT SELECT id FROM other.orders"))))
    (testing "an expectation that compares erp.dbo.orders with archive.dbo.orders is refused, not run on one temp table"
      (is (= {:error-type  ::errors/ambiguous-catalog
              :tables      ["dbo.orders"]
              :catalogs    {"dbo.orders" ["archive" "erp"]}
              :expectation "check"
              :message     "The SQL of expectation \"check\" reads one table from more than one catalog, the name written before the schema: dbo.orders (archive, erp). A test input stands in for a table by its schema and name alone, so the test cannot tell which tables the SQL names. Read each table from one catalog."}
             (two-catalogs-refusal :postgres "dbo" orders
                                   "SELECT id FROM erp.dbo.orders EXCEPT SELECT id FROM archive.dbo.orders"))))
    (testing "three catalogs are all named"
      (is (=? {:error-type ::errors/ambiguous-catalog
               :catalogs   {"dbo.orders" ["archive" "erp" "staging"]}}
              (two-catalogs-refusal :postgres "dbo" orders
                                    (str "SELECT id FROM erp.dbo.orders EXCEPT SELECT id FROM archive.dbo.orders"
                                         " EXCEPT SELECT id FROM staging.dbo.orders")))))
    (testing "the references are one table when their schemas and names differ only in case"
      (is (=? {:error-type ::errors/ambiguous-catalog
               :tables     ["DBO.Orders"]
               :catalogs   {"DBO.Orders" ["archive" "erp"]}}
              (two-catalogs-refusal :postgres "dbo" orders
                                    "SELECT id FROM erp.dbo.orders EXCEPT SELECT id FROM archive.\"DBO\".\"Orders\""))))
    (testing "the same catalog written twice is one catalog"
      (is (= "SELECT id FROM mb_in AS orders EXCEPT SELECT id FROM mb_in AS orders"
             (two-catalogs-refusal :postgres "dbo" orders
                                   "SELECT id FROM erp.dbo.orders EXCEPT SELECT id FROM erp.dbo.orders")))
      (testing "also when the two spellings differ only in case"
        (is (= "SELECT id FROM mb_in AS orders EXCEPT SELECT id FROM mb_in AS orders"
               (two-catalogs-refusal :postgres "dbo" orders
                                     "SELECT id FROM erp.dbo.orders EXCEPT SELECT id FROM ERP.dbo.orders")))))
    (testing "one reference with a catalog is not refused: the connection may be to that catalog"
      (is (= "SELECT id FROM mb_in AS orders"
             (two-catalogs-refusal :postgres "dbo" orders "SELECT id FROM erp.dbo.orders"))))
    (testing "two tables, each in its own single catalog, are not refused for their catalogs"
      (is (=? {:error-type ::errors/unremapped-reference
               :references ["dbo.items"]}
              (two-catalogs-refusal :postgres "dbo" orders
                                    "SELECT id FROM erp.dbo.orders EXCEPT SELECT id FROM archive.dbo.items"))))))

(deftest a-reference-with-a-catalog-beside-one-without-is-accepted-test
  ;; Characterizes an undecided case. `erp.dbo.orders` and `dbo.orders` are one table iff the connection is to `erp`,
  ;; and the validator does not know the connection's catalog, so it does not refuse.
  (is (= "SELECT id FROM mb_in AS orders EXCEPT SELECT id FROM mb_in AS orders"
         (two-catalogs-refusal :postgres "dbo" {:schema "dbo" :name "orders"}
                               "SELECT id FROM erp.dbo.orders EXCEPT SELECT id FROM dbo.orders"))))

(deftest check-catalogs-test
  (let [refusal (fn [driver source sql]
                  (data-testing.test-util/refusal #(validator/check-catalogs driver source sql "dbo")
                                                  :tables :catalogs :expectation))]
    (testing "control: SQL that names each table in one catalog is not refused"
      (is (nil? (refusal :sqlserver nil "SELECT a.id FROM [erp].[dbo].[orders] a JOIN [erp].[dbo].[items] b ON a.id = b.id"))))
    (testing "bracketed names in two catalogs are refused, in the query under test"
      (is (= {:error-type ::errors/ambiguous-catalog
              :tables     ["dbo.orders"]
              :catalogs   {"dbo.orders" ["archive" "erp"]}
              :message    "The SQL of the query under test reads one table from more than one catalog, the name written before the schema: dbo.orders (archive, erp). A test input stands in for a table by its schema and name alone, so the test cannot tell which tables the SQL names. Read each table from one catalog."}
             (refusal :sqlserver nil "SELECT a.id FROM [erp].[dbo].[orders] a JOIN [archive].[dbo].[orders] b ON a.id = b.id"))))
    (testing "a reference without a schema is in the default schema"
      (is (=? {:error-type ::errors/ambiguous-catalog
               :catalogs   {"dbo.orders" ["archive" "erp"]}}
              (refusal :sqlserver nil "SELECT a.id FROM erp..orders a JOIN archive.dbo.orders b ON a.id = b.id"))))
    (testing "every table named in two catalogs is reported"
      (is (=? {:error-type  ::errors/ambiguous-catalog
               :tables      ["dbo.items" "dbo.orders"]
               :catalogs    {"dbo.items" ["a" "b"] "dbo.orders" ["archive" "erp"]}
               :expectation "check"}
              (refusal :postgres [:expectation "check"]
                       (str "SELECT 1 FROM erp.dbo.orders, archive.dbo.orders, a.dbo.items, b.dbo.items, c.dbo.one")))))
    (testing "a CTE named as a table is not a reference to it"
      (is (nil? (refusal :postgres nil
                         "WITH orders AS (SELECT id FROM erp.dbo.orders) SELECT id FROM orders"))))))

(deftest a-database-name-before-a-table-is-a-schema-on-mysql-and-clickhouse-test
  (testing "control: on MySQL and ClickHouse a two-part name is schema.table, so two of them are two schemas"
    (doseq [driver [:mysql :clickhouse]]
      (testing driver
        (is (nil? (data-testing.test-util/refusal
                   #(validator/check-catalogs driver nil "SELECT a.id FROM erp.orders a JOIN archive.orders b ON a.id = b.id" nil))))
        (is (= #{{:schema "erp" :name "orders"} {:schema "archive" :name "orders"}}
               (data-testing.compile/referenced-tables driver "SELECT a.id FROM erp.orders a JOIN archive.orders b ON a.id = b.id")))))
    (testing "and the expectation that reads the second is refused as reading a table the test does not stand in for"
      (is (=? {:error-type ::errors/unremapped-reference
               :references ["archive.orders"]}
              (expectation-refusal :mysql nil {:schema "erp" :name "orders"}
                                   "SELECT id FROM erp.orders EXCEPT SELECT id FROM archive.orders"))))))

(deftest query-under-test-reading-one-table-in-two-catalogs-is-refused-test
  (let [input   (sql-input "dbo" "orders")
        planned (fn [query-sql]
                  ;; The refusal of the plan the way `runner/validated-plan` builds it for the query under test, or
                  ;; the rewritten query when nothing is refused.
                  (driver/the-initialized-driver :postgres)
                  (let [replacements (data-testing.compile/table-replacements [] {input "mb_in"} "mb_out" "dbo")
                        rewritten    (volatile! nil)]
                    (data-testing.test-util/refusal-or
                     #(let [referenced (data-testing.compile/referenced-tables :postgres query-sql)
                            _          (validator/check-catalogs :postgres nil query-sql "dbo")
                            query      (data-testing.compile/replace-tables :postgres query-sql replacements)]
                        (vreset! rewritten query)
                        (validator/validate :postgres
                                            {:inputs            [input]
                                             :expectations      [{:type :empty :name "check" :sql "SELECT id FROM dbo.orders"}]
                                             :referenced-tables referenced
                                             :rewritten-query   query
                                             :replacements      replacements
                                             :default-schema    "dbo"}))
                     (fn [_] @rewritten)
                     :tables :catalogs)))]
    (testing "control: a query reading dbo.orders twice, as two-part names, runs on the input"
      (is (= "SELECT a.id FROM mb_in a JOIN mb_in b ON a.id = b.id"
             (planned "SELECT a.id FROM dbo.orders a JOIN dbo.orders b ON a.id = b.id"))))
    (testing "a query joining erp.dbo.orders to archive.dbo.orders is refused, not run on one temp table"
      (is (=? {:error-type ::errors/ambiguous-catalog
               :tables     ["dbo.orders"]
               :catalogs   {"dbo.orders" ["archive" "erp"]}}
              (planned "SELECT a.id FROM erp.dbo.orders a JOIN archive.dbo.orders b ON a.id = b.id"))))))

;;; ---------------------------- Comments in expectation SQL that the database reads another way ----------------------------

(deftest expectation-sql-with-a-comment-that-the-database-reads-another-way-is-refused-test
  (let [checked (fn [driver sql]
                  (driver/the-initialized-driver driver)
                  (let [args (assoc complete-test :expectations [{:type :empty :name "check" :sql sql}])]
                    (data-testing.test-util/refusal-or #(validator/validate driver args) #(get % "check")
                                                       :form :expectation)))
        refused (fn [form]
                  {:error-type ::errors/ambiguous-comment :form form :expectation "check"})]
    (testing "control: on MySQL, a comment that MySQL reads as a comment too is not refused"
      (is (= "SELECT * FROM MB_T1 AS PEOPLE -- , ORDERS\n"
             (checked :mysql "SELECT * FROM PEOPLE -- , ORDERS\n")))
      (is (= "SELECT * FROM MB_T1 AS PEOPLE # , ORDERS\n"
             (checked :mysql "SELECT * FROM PEOPLE # , ORDERS\n")))
      (is (= "SELECT * FROM MB_T1 AS PEOPLE /* , ORDERS */"
             (checked :mysql "SELECT * FROM PEOPLE /* , ORDERS */")))
      (is (= "SELECT ID - 1 FROM MB_T1 AS PEOPLE --\n"
             (checked :mysql "SELECT ID - 1 FROM PEOPLE --\n"))))
    (testing "on MySQL, SQL with a comment form that MySQL reads another way is refused, naming the form and the expectation"
      (is (=? (assoc (refused "executable-comment")
                     :message "The SQL of expectation \"check\" holds a comment that opens with `/*!` or `/*M!`. The test reads it as a comment, and the database runs its body as SQL, so the test cannot tell which tables the SQL names. Write the body outside the comment, or remove it.")
              (checked :mysql "SELECT * FROM PEOPLE /*! UNION ALL SELECT * FROM ORDERS */")))
      (is (=? (refused "executable-comment")
              (checked :mysql "SELECT * FROM PEOPLE /*!80000 UNION ALL SELECT * FROM ORDERS */")))
      (is (=? (refused "executable-comment")
              (checked :mysql "SELECT * FROM PEOPLE /*M! UNION ALL SELECT * FROM ORDERS */")))
      (is (=? (assoc (refused "bare-dash-comment")
                     :message "The SQL of expectation \"check\" holds `--` with no space after it. The test reads the text after it as a comment, and the database reads it as SQL, so the test cannot tell which tables the SQL names. Write a space after `--` for a comment, and spaces around each `-` otherwise.")
              (checked :mysql "SELECT * FROM PEOPLE WHERE ID > 1 --1 + (SELECT max(ID) FROM ORDERS)\n")))
      (is (=? (assoc (refused "lone-carriage-return")
                     :message "The SQL of expectation \"check\" holds a carriage return with no line feed after it. The test and the database can disagree on whether a comment ends there, so the test cannot tell which tables the SQL names. End each line with a line feed.")
              (checked :mysql "SELECT * FROM PEOPLE -- x\r'\nUNION ALL SELECT * FROM ORDERS -- '\n"))))
    (testing "the forms that only MySQL reads another way are not refused on Postgres, which reads them as the test does"
      (is (= "SELECT * FROM MB_T1 AS PEOPLE /*! UNION ALL SELECT * FROM ORDERS */"
             (checked :postgres "SELECT * FROM PEOPLE /*! UNION ALL SELECT * FROM ORDERS */")))
      (is (= "SELECT * FROM MB_T1 AS PEOPLE WHERE ID > 1 --1 + (SELECT max(ID) FROM ORDERS)\n"
             (checked :postgres "SELECT * FROM PEOPLE WHERE ID > 1 --1 + (SELECT max(ID) FROM ORDERS)\n"))))
    (testing "on Postgres, SQL with a comment inside a comment is refused, naming the form and the expectation"
      (is (=? (assoc (refused "nested-comment")
                     :message "The SQL of expectation \"check\" holds a comment inside a comment. The test and the database can disagree on where such a comment ends, so the test cannot tell which tables the SQL names. Remove the inner comment, from its `/*` to its `*/`, or close the outer comment before the inner one opens.")
              (checked :postgres "SELECT * /* a /* b */ c */ FROM PEOPLE")))
      (testing "also in the forms where the test would read ORDERS as a table and Postgres would not, or the reverse"
        (is (=? (refused "nested-comment")
                (checked :postgres "SELECT ID /*/*/ , ' */ */ FROM ORDERS -- ' FROM PEOPLE")))
        (is (=? (refused "nested-comment")
                (checked :postgres "SELECT ID /* x /**/*/ FROM ORDERS -- */ */ FROM PEOPLE"))))
      (testing "control: two comments side by side, and `/*` inside a string literal, are not refused"
        (is (= "SELECT * /* a */ /* b */ FROM MB_T1 AS PEOPLE"
               (checked :postgres "SELECT * /* a */ /* b */ FROM PEOPLE")))
        (is (= "SELECT '/* /* */ */' AS C FROM MB_T1 AS PEOPLE"
               (checked :postgres "SELECT '/* /* */ */' AS C FROM PEOPLE"))))
      (testing "it is refused on a database other than Postgres too"
        (is (=? (assoc (refused "nested-comment")
                       :message "The SQL of expectation \"check\" holds a comment inside a comment. The test and the database can disagree on where such a comment ends, so the test cannot tell which tables the SQL names. Remove the inner comment, from its `/*` to its `*/`, or close the outer comment before the inner one opens.")
                (checked :mysql "SELECT * /* a /* b */ FROM PEOPLE")))
        (is (=? (refused "nested-comment")
                (checked :mysql "SELECT ID /* x /**/*/ FROM ORDERS -- */ */ FROM PEOPLE")))
        (testing "control: two comments side by side, and `/*` inside a string literal, are not refused"
          (is (= "SELECT * /* a */ /* b */ FROM MB_T1 AS PEOPLE"
                 (checked :mysql "SELECT * /* a */ /* b */ FROM PEOPLE")))
          (is (= "SELECT '/* /* */ */' AS C FROM MB_T1 AS PEOPLE"
                 (checked :mysql "SELECT '/* /* */ */' AS C FROM PEOPLE"))))))
    (testing "a carriage return with no line feed after it is refused on every database"
      (is (=? (refused "lone-carriage-return")
              (checked :postgres "SELECT *\rFROM PEOPLE")))
      (is (= "SELECT *\r\nFROM MB_T1 AS PEOPLE"
             (checked :postgres "SELECT *\r\nFROM PEOPLE"))))
    (testing "a form inside a string literal or a quoted name is not refused"
      (doseq [sql ["SELECT COALESCE(NAME, '--') FROM PEOPLE"
                   "SELECT * FROM PEOPLE WHERE NAME = 'it\\'s --x' OR NAME = \"a--b\""
                   "SELECT '/*! UNION ALL SELECT * FROM ORDERS */' AS C FROM PEOPLE"
                   "SELECT ID AS `A--B`, ID AS `/*! C */` FROM PEOPLE"
                   "SELECT 'a\rb' AS C, ID AS `D\rE` FROM PEOPLE"]]
        (testing (pr-str sql)
          (is (= (str/replace sql "FROM PEOPLE" "FROM MB_T1 AS PEOPLE")
                 (checked :mysql sql)))))
      (doseq [sql ["SELECT 'a\rb' AS C, ID AS \"D\rE\" FROM PEOPLE"
                   "SELECT $$a\rb$$ AS C, E'it\\'s\r' AS D FROM PEOPLE"]]
        (testing (pr-str sql)
          (is (= (str/replace sql "FROM PEOPLE" "FROM MB_T1 AS PEOPLE")
                 (checked :postgres sql))))))
    (testing "a form after the string literal ends is refused"
      (is (=? (refused "bare-dash-comment")
              (checked :mysql "SELECT * FROM PEOPLE WHERE NAME = 'it\\'s' --1 + (SELECT max(ID) FROM ORDERS)\n AND NAME <> 'x'")))
      (is (=? (refused "executable-comment")
              (checked :mysql "SELECT 'it''s' AS C FROM PEOPLE /*! UNION ALL SELECT 'x' FROM ORDERS */")))
      (is (=? (refused "lone-carriage-return")
              (checked :postgres "SELECT 'a\rb' AS C\rFROM PEOPLE"))))))

(deftest a-statement-the-parser-keeps-as-text-is-refused-test
  (let [refusal (fn [driver sql]
                  (data-testing.test-util/refusal #(validator/check-statements driver nil sql) :statements))]
    (doseq [[driver statements] {:postgres {"LOCK TABLE orders"                        "LOCK"
                                            "REFRESH MATERIALIZED VIEW order_totals"   "REFRESH"
                                            "REINDEX TABLE orders"                     "REINDEX"
                                            "VACUUM orders"                            "VACUUM"
                                            "CALL refund_order(1)"                     "CALL"
                                            "DO $$ BEGIN DELETE FROM orders; END $$"   "DO"
                                            "SHOW search_path"                         "SHOW"
                                            "EXPLAIN SELECT * FROM orders"             "EXPLAIN"}
                                 :mysql    {"REPLACE INTO orders (id) VALUES (1)"      "REPLACE"
                                            "RENAME TABLE orders TO orders_old"        "RENAME"
                                            "LOCK TABLES orders WRITE"                 "LOCK TABLES"
                                            "OPTIMIZE TABLE orders"                    "OPTIMIZE"
                                            "CALL refund_order(1)"                     "CALL"}}
            [sql word]          statements]
      (testing (str driver ": " sql)
        (is (= {:error-type ::errors/unreadable-statement
                :statements [word]
                :message    (data-testing.test-util/unreadable-statement-message "the query under test" word)}
               (refusal driver sql)))))
    (testing "control: statements whose tables the parser lists are not refused"
      (doseq [driver [:postgres :mysql]
              sql    ["SELECT * FROM orders"
                      "SELECT * FROM orders; SELECT * FROM people"
                      "INSERT INTO orders (id) VALUES (1)"
                      "UPDATE orders SET total = 0 WHERE id = 1"
                      "DELETE FROM orders WHERE id = 1"
                      "TRUNCATE TABLE orders"
                      "DROP TABLE orders"
                      "ALTER TABLE orders ADD COLUMN note INT"
                      "CREATE TABLE orders_copy AS SELECT * FROM orders"
                      "UPDATE orders SET total = 0; DELETE FROM orders WHERE id = 1"]]
        (testing (str driver ": " sql)
          (is (nil? (refusal driver sql)))))
      (is (nil? (refusal :postgres "MERGE INTO orders o USING staging s ON o.id = s.id WHEN MATCHED THEN UPDATE SET total = s.total")))
      (is (nil? (refusal :postgres "COPY orders FROM '/tmp/orders.csv'")))
      (is (nil? (refusal :mysql "SHOW TABLES")))
      (is (nil? (refusal :mysql "EXPLAIN SELECT * FROM orders"))))
    (testing "several statements, one of them kept as text: the refusal names that one"
      (is (=? {:error-type ::errors/unreadable-statement :statements ["CALL"]}
              (refusal :postgres "UPDATE orders SET total = 0 WHERE id = 1; CALL audit()")))
      (is (=? {:error-type ::errors/unreadable-statement :statements ["CALL"]}
              (refusal :postgres "SELECT * FROM orders; CALL audit()"))))
    (testing "each kind of statement kept as text is named once"
      (is (=? {:error-type ::errors/unreadable-statement :statements ["VACUUM" "CALL"]}
              (refusal :postgres "VACUUM orders; CALL audit(); VACUUM people"))))
    (testing "the refusal names the expectation whose SQL holds the statement"
      (is (= {:error-type  ::errors/unreadable-statement
              :statements  ["CALL"]
              :expectation "check"
              :message     (data-testing.test-util/unreadable-statement-message "expectation \"check\"" "CALL")}
             (data-testing.test-util/refusal #(validator/check-statements :postgres [:expectation "check"] "CALL audit()")
                                             :statements :expectation))))
    (testing "the refusal names the input whose SQL holds the statement, by its table"
      (is (= {:error-type ::errors/unreadable-statement
              :statements ["CALL"]
              :input      "PUBLIC.PEOPLE"
              :message    (data-testing.test-util/unreadable-input-statement-message "PUBLIC.PEOPLE" "CALL")}
             (data-testing.test-util/refusal
              #(validator/check-statements :postgres [:input {:schema "PUBLIC" :name "PEOPLE"}] "CALL audit()")
              :statements :input :expectation))))
    (testing "the refusal is a 400"
      (is (= 400 (errors/status-code ::errors/unreadable-statement))))))

(deftest sql-that-changes-the-database-is-refused-test
  (let [refusal (fn [driver sql]
                  (data-testing.test-util/refusal #(validator/check-modifying-statements driver sql) :statements))
        message (fn [words]
                  (str "The SQL of the query under test holds statement(s) that change the database: " words ". A test"
                       " runs this SQL as written, so it cannot hold such a statement; remove it."))]
    (doseq [[driver statements] {:mysql    {"DROP SCHEMA other"                                    "DROP"
                                            "CREATE SCHEMA other"                                  "CREATE"
                                            "CREATE TABLE s.made AS SELECT id FROM s.src"          "CREATE"
                                            "TRUNCATE TABLE orders"                                "TRUNCATE"}
                                 :postgres {"INSERT INTO orders (id) VALUES (1)"                   "INSERT"
                                            "UPDATE orders SET total = 0 WHERE id = 1"             "UPDATE"
                                            "DELETE FROM orders WHERE id = 1"                      "DELETE"
                                            "ALTER TABLE orders ADD COLUMN note INT"               "ALTER"
                                            "DROP TABLE orders"                                    "DROP"
                                            "CREATE VIEW v AS SELECT 1"                            "CREATE"
                                            "GRANT SELECT ON orders TO someone"                    "GRANT"
                                            "COPY orders FROM '/tmp/orders.csv'"                   "COPY"
                                            (str "MERGE INTO orders o USING staging s ON o.id = s.id"
                                                 " WHEN MATCHED THEN DELETE")                       "MERGE"}}
            [sql word]          statements]
      (testing (str driver ": " sql)
        (is (= {:error-type ::errors/modifying-statement :statements [word] :message (message word)}
               (refusal driver sql)))))
    (testing "a script names each kind of modifying statement once, in order"
      (is (=? {:statements ["CREATE" "DROP"]}
              (refusal :postgres "CREATE TABLE a AS SELECT 1; SELECT 1; DROP TABLE b; CREATE TABLE c (id INT); COMMIT"))))
    (testing "control: SQL that changes nothing at its top level is accepted"
      (doseq [[driver sql] [[:postgres "SELECT * FROM orders"]
                            [:postgres "SELECT * FROM orders; SELECT * FROM people"]
                            [:postgres "SELECT * FROM orders; -- done"]
                            [:postgres "SELECT nextval('order_ids') AS id FROM orders"]
                            [:postgres "SELECT id INTO orders_copy FROM orders"]
                            [:postgres "WITH d AS (DELETE FROM orders RETURNING *) SELECT * FROM d"]
                            [:postgres "(SELECT 1) UNION (SELECT 2)"]
                            [:postgres "SET search_path TO other; SELECT 1"]
                            [:postgres "SELECT 1; COMMIT"]
                            [:postgres "SELECT FROM WHERE"]
                            [:mysql    "SELECT * FROM orders"]]]
        (testing (str driver ": " sql)
          (is (nil? (refusal driver sql))))))
    (testing "the refusal is a 400"
      (is (= 400 (errors/status-code ::errors/modifying-statement))))))

(deftest expectation-sql-with-a-statement-the-parser-keeps-as-text-is-refused-test
  (let [checked (fn [driver expectation]
                  (driver/the-initialized-driver driver)
                  (let [args (assoc complete-test :expectations [(merge {:type :empty :name "check"} expectation)])]
                    (data-testing.test-util/refusal-or #(validator/validate driver args) #(get % "check")
                                                       :statements :expectation)))
        refused (fn [& words]
                  {:error-type  ::errors/unreadable-statement
                   :statements  (vec words)
                   :expectation "check"
                   :message     (data-testing.test-util/unreadable-statement-message "expectation \"check\"" (str/join ", " words))})]
    (doseq [driver [:postgres :mysql]]
      (testing driver
        (testing "control: a SELECT is not refused"
          (is (= "SELECT * FROM MB_T1 AS PEOPLE WHERE ID < 0"
                 (checked driver {:sql "SELECT * FROM PEOPLE WHERE ID < 0"}))))
        (testing "control: several statements, each read by the parser, are not refused"
          (is (= "SELECT * FROM MB_T1 AS PEOPLE; SELECT * FROM MB_T1 AS PEOPLE"
                 (checked driver {:sql "SELECT * FROM PEOPLE; SELECT * FROM PEOPLE"}))))
        (testing "a statement the parser keeps as text is refused, naming the statement and the expectation"
          (is (= (refused "CALL")
                 (checked driver {:sql "CALL refund_order(1)"}))))
        (testing "and after a statement the parser reads"
          (is (= (refused "CALL")
                 (checked driver {:sql "SELECT * FROM PEOPLE; CALL refund_order(1)"}))))
        (testing "and in an expectation that compares the output with the rows of its SQL"
          (is (= (refused "CALL")
                 (checked driver {:type :equals :format :sql :sql "CALL refund_order(1)"}))))
        (testing "SQL with a comment form that some database reads another way is refused for the comment first"
          (is (=? {:error-type ::errors/ambiguous-comment :expectation "check"}
                  (checked driver {:sql "CALL refund_order(1)\rSELECT * FROM PEOPLE"}))))
        (testing "SQL that does not parse is refused as SQL that does not parse"
          (is (=? {:error-type ::errors/unparseable-source :expectation "check"}
                  (checked driver {:sql "SELECT * FROM (; CALL refund_order(1)"}))))
        (testing "the statement is refused before the tables the SQL reads are checked"
          (is (= (refused "CALL")
                 (checked driver {:sql "SELECT * FROM ORDERS; CALL refund_order(1)"}))))))
    (testing "on Postgres, SHOW and EXPLAIN are statements the parser keeps as text"
      (is (= (refused "SHOW") (checked :postgres {:sql "SHOW search_path"})))
      (is (= (refused "EXPLAIN") (checked :postgres {:sql "EXPLAIN SELECT * FROM PEOPLE"}))))
    (testing "control: on MySQL, the parser reads SHOW TABLES and EXPLAIN, and they are not refused"
      (is (= "SHOW TABLES" (checked :mysql {:sql "SHOW TABLES"})))
      (is (= "EXPLAIN SELECT * FROM MB_T1 AS PEOPLE" (checked :mysql {:sql "EXPLAIN SELECT * FROM PEOPLE"}))))
    (testing "an expectation that names the output is checked with the output's name in place"
      (driver/the-initialized-driver :postgres)
      (let [args (-> complete-test
                     (assoc :expectations [{:type :empty :name "check" :sql "EXPLAIN SELECT * FROM {{output}}"}]
                            :output-token "{{output}}")
                     (assoc-in [:replacements {:table data-testing.compile/output-name}]
                               {:db nil :schema nil :table "MB_OUT"}))]
        (is (= (refused "EXPLAIN")
               (data-testing.test-util/refusal #(validator/validate :postgres args) :statements :expectation)))))))

(deftest input-sql-with-a-statement-the-parser-keeps-as-text-is-refused-test
  (let [select  {:type :empty :name "check" :sql "SELECT * FROM PEOPLE WHERE ID < 0"}
        checked (fn [driver test-fields]
                  (driver/the-initialized-driver driver)
                  (data-testing.test-util/refusal-or
                   #(validator/validate driver (merge complete-test {:expectations [select]} test-fields))
                   #(get % "check")
                   :statements :input :expectation))
        input   (fn [sql]
                  {:inputs [(assoc (sql-input "PUBLIC" "PEOPLE") :sql sql)]})
        refused (fn [word]
                  {:error-type ::errors/unreadable-statement
                   :statements [word]
                   :input      "PUBLIC.PEOPLE"
                   :message    (data-testing.test-util/unreadable-input-statement-message "PUBLIC.PEOPLE" word)})
        runs    "SELECT * FROM MB_T1 AS PEOPLE WHERE ID < 0"]
    (doseq [driver [:postgres :mysql]]
      (testing driver
        (testing "control: an input whose SQL is a SELECT is not refused"
          (is (= runs (checked driver (input "SELECT * FROM ORDERS WHERE ID < 3")))))
        (testing "control: an input whose SQL is a VALUES list is not refused"
          (is (= runs (checked driver (input (case driver
                                               :postgres "VALUES (1, 'abc'), (2, 'def')"
                                               :mysql    "VALUES ROW(1, 'abc'), ROW(2, 'def')"))))))
        (testing "control: several statements, each read by the parser, are not refused"
          (is (= runs (checked driver (input "SELECT 1 AS ID; SELECT 2 AS ID")))))
        (testing "control: an input given as rows is not read as SQL"
          (is (= runs (checked driver {:inputs [{:table   {:schema "PUBLIC" :name "PEOPLE"}
                                                 :format  :rows
                                                 :columns [{:name "SQL" :cast_type "VARCHAR"}]
                                                 :rows    [{"SQL" "CALL refund_order(1)"}]}]}))))
        (testing "an input whose SQL is a statement the parser keeps as text is refused, naming the statement and the input"
          (is (= (refused "CALL")
                 (checked driver (input "CALL refund_order(1)")))))
        (testing "and an input whose SQL holds one after a statement the parser reads"
          (is (= (refused "CALL")
                 (checked driver (input "SELECT -1 AS ID; CALL refund_order(1)")))))
        (testing "input SQL that does not parse is refused as SQL that does not parse, naming the input"
          (is (=? {:error-type ::errors/unparseable-source
                   :input      "PUBLIC.PEOPLE"
                   :message    #"(?s)The SQL of the test input for PUBLIC\.PEOPLE could not be parsed: .+"}
                  (checked driver (input "SELECT * FROM (; CALL refund_order(1)")))))
        (testing "input SQL is not checked for comment forms"
          (is (= runs (checked driver (input "SELECT 1 AS ID\rFROM ORDERS")))))
        (testing "the query under test is checked before an input's SQL"
          (is (=? {:error-type ::errors/missing-inputs}
                  (checked driver (assoc (input "CALL refund_order(1)")
                                         :referenced-tables #{{:schema "PUBLIC" :name "PEOPLE"}
                                                              {:schema "PUBLIC" :name "ORDERS"}}))))
          (is (=? {:error-type ::errors/unremapped-reference}
                  (checked driver (assoc (input "CALL refund_order(1)")
                                         :rewritten-query "SELECT ID FROM ORDERS")))))
        (testing "an input's SQL is checked before an expectation's"
          (is (= (refused "CALL")
                 (checked driver (assoc (input "CALL refund_order(1)")
                                        :expectations [{:type :empty :name "check" :sql "CALL audit()"}])))))
        (testing "each input given as SQL is checked"
          (is (=? {:error-type ::errors/unreadable-statement :input "PUBLIC.ORDERS"}
                  (checked driver {:inputs            [(sql-input "PUBLIC" "PEOPLE")
                                                       (assoc (sql-input "PUBLIC" "ORDERS") :sql "CALL refund_order(1)")]
                                   :referenced-tables #{{:schema "PUBLIC" :name "PEOPLE"}
                                                        {:schema "PUBLIC" :name "ORDERS"}}
                                   :rewritten-query   "SELECT ID FROM MB_T1 JOIN MB_T2 ON TRUE"
                                   :replacements      (merge (:replacements complete-test)
                                                             {{:schema "PUBLIC" :table "ORDERS"} {:db nil :schema nil :table "MB_T2"}
                                                              {:table "ORDERS"}                  {:db nil :schema nil :table "MB_T2"}})}))))))
    (testing "on Postgres, SHOW and EXPLAIN are statements the parser keeps as text"
      (is (= (refused "SHOW") (checked :postgres (input "SHOW search_path"))))
      (is (= (refused "EXPLAIN") (checked :postgres (input "EXPLAIN SELECT 1")))))
    (testing "control: on MySQL, the parser reads EXPLAIN, and it is not refused"
      (is (= runs (checked :mysql (input "EXPLAIN SELECT 1")))))))
