(ns metabase-enterprise.data-testing.remapping-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.compile :as data-testing.compile]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.data-testing.validator :as data-testing.validator]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sql-parsing.core :as sql-parsing]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.sql-tools.macaw.references]
   [metabase.test :as mt]
   [metabase.util :as u])
  (:import
   (clojure.lang ExceptionInfo)))

;; Guard B parses the rewritten SQL through the namespace that registers its result schema.
(comment metabase.sql-tools.macaw.references/keep-me)

;; The Database's synced `default_schema` decides whether a bare table key is registered. Identifier normalization
;; still dispatches on an initialized driver; these tests parse and rewrite SQL only, so no connection is needed.
(use-fixtures :once (fn [f] (driver/the-initialized-driver :h2) (driver/the-initialized-driver :postgres) (f)))

;;; -------------------------------------------- Harness --------------------------------------------

(defn- rewrite
  "`sql` with `replacements` applied, through the same call a test run makes."
  [sql replacements]
  (data-testing.compile/replace-tables :h2 sql replacements))

(defn- table-refs
  "The tables `sql` reads, case-folded, as `{:schema :table}` tuples. Once a query has been
  rewritten, every table in this set should be one of the run's temp tables."
  [sql]
  (into #{}
        (map (fn [{:keys [schema table]}]
               {:schema (some-> schema u/lower-case-en)
                :table  (u/lower-case-en table)}))
        (sql-tools/referenced-tables-raw :h2 sql)))

(defn- declared-refs
  "The tables `sql` reads, uncased, as `{:schema :name}` maps — the shape `missing-inputs` compares
  declared inputs against."
  [sql]
  (into #{}
        (map (fn [{:keys [schema table]}] {:schema schema :name table}))
        (sql-tools/referenced-tables-raw :h2 sql)))

(def ^:private output-tables
  "An output whose name appears in none of the SQL below, so its own replacement entry never interferes with an
  input's."
  [{:schema nil :name "UNREFERENCED_TARGET"}])

(defn- declared-input
  "A declared input of `:format :sql` standing in for the table `schema`.`table-name`."
  [schema table-name]
  {:table  {:schema schema :name table-name}
   :format :sql
   :sql    "SELECT 1 AS x"})

(defn- replacements-for
  "The replacement map for `inputs`, whose temp tables are named TMP_IN_1, TMP_IN_2, … and whose
  transform output is TMP_OUT."
  [inputs]
  (data-testing.compile/table-replacements
   output-tables
   (into {} (map-indexed (fn [i input] [input (str "TMP_IN_" (inc i))])) inputs)
   "TMP_OUT" "PUBLIC"))

(defn- only-temp-tables?
  "True iff every table in `refs` is one of the temp tables named by [[replacements-for]]."
  [refs]
  (every? #(re-matches #"tmp_(in_\d+|out)" (:table %)) refs))

(defn- missing-inputs
  "The tables `sql` reads that `inputs` does not declare."
  [inputs sql]
  (#'data-testing.validator/missing-inputs inputs (declared-refs sql) "PUBLIC"))

;;; ------------------------------------- Rewrite completeness -------------------------------------

(deftest declared-input-is-redirected-to-its-temp-table-test
  (let [inputs    [(declared-input "PUBLIC" "PEOPLE")]
        rewritten (rewrite "SELECT ID FROM PEOPLE" (replacements-for inputs))]
    (is (= #{{:schema nil :table "tmp_in_1"}}
           (table-refs rewritten)))))

(def ^:private coverage-cases
  "Ways a query can name a declared input, paired with the declaration it should satisfy."
  [{:desc     "exact-case match, both qualified"
    :declared {:schema "PUBLIC" :name "PEOPLE"}
    :sql      "SELECT ID FROM PUBLIC.PEOPLE"}
   {:desc     "lowercase reference against an uppercase declaration"
    :declared {:schema "PUBLIC" :name "PEOPLE"}
    :sql      "select id from people"}
   {:desc     "declared schema differing in case from the reference"
    :declared {:schema "public" :name "PEOPLE"}
    :sql      "SELECT ID FROM PUBLIC.PEOPLE"}
   {:desc     "bare reference against a declaration in the default schema"
    :declared {:schema "PUBLIC" :name "PEOPLE"}
    :sql      "SELECT ID FROM PEOPLE"}
   {:desc     "qualified reference against a bare declaration"
    :declared {:schema nil :name "PEOPLE"}
    :sql      "SELECT ID FROM PUBLIC.PEOPLE"}])

(deftest accepted-input-coverage-implies-a-complete-rewrite-test
  (testing "a run whose inputs validate as complete must not go on to read a real table"
    (doseq [{:keys [desc declared sql]} coverage-cases]
      (let [{:keys [schema name]} declared
            inputs    [(declared-input schema name)]
            rewritten (rewrite sql (replacements-for inputs))
            accepted? (empty? (missing-inputs inputs sql))
            rewrote?  (only-temp-tables? (table-refs rewritten))]
        (is (or (not accepted?) rewrote?)
            (str desc ": inputs validated as complete, but the rewritten query still reads "
                 (pr-str (remove #(re-matches #"tmp_(in_\d+|out)" (:table %)) (table-refs rewritten)))))))))

(deftest undeclared-table-is-reported-missing-test
  (testing "a table the transform reads with no declared input is reported, so the run can be refused"
    (let [sql     "SELECT P.ID FROM PEOPLE P JOIN ORDERS O ON O.USER_ID = P.ID"
          inputs  [(declared-input "PUBLIC" "PEOPLE")]
          missing (missing-inputs inputs sql)]
      (is (some #(= "ORDERS" (:name %)) missing)
          (str "ORDERS is undeclared and must be reported; missing=" (pr-str missing))))))

;;; ---------------------------------------- Identifier case ----------------------------------------

(deftest case-folded-table-reference-test
  (testing "an unquoted reference resolves to the declared table regardless of the case it is written in"
    ;; Unquoted `people` names the table PEOPLE on H2.
    (let [sql       "select id from people"
          inputs    [(declared-input "PUBLIC" "PEOPLE")]
          rewritten (rewrite sql (replacements-for inputs))]
      (is (= #{{:schema nil :table "tmp_in_1"}} (table-refs rewritten))
          "the reference should have been redirected to the input's temp table")
      (is (empty? (missing-inputs inputs sql))
          "the reference should have counted as covered by the declared input"))))

(deftest case-folded-schema-in-declaration-test
  (testing "a declaration whose schema differs in case from the reference still matches it"
    (let [sql       "SELECT ID FROM PUBLIC.PEOPLE"
          inputs    [(declared-input "public" "PEOPLE")]
          rewritten (rewrite sql (replacements-for inputs))]
      (is (= #{{:schema nil :table "tmp_in_1"}} (table-refs rewritten))
          "the reference should have been redirected to the input's temp table")
      (is (empty? (missing-inputs inputs sql))
          "the reference should have counted as covered by the declared input"))))

;;; --------------------------- References the rewrite does not account for ---------------------------

(deftest cte-named-after-a-declared-input-test
  (testing "a CTE keeps its own name: a query reading it must not be redirected to a temp table"
    ;; Table-reference parsing resolves scopes and so excludes CTE names, but the rewrite walks
    ;; every table node. A CTE sharing a declared input's name is therefore orphaned — the query
    ;; reads the fixture instead of the CTE, and nothing upstream can see that it happened.
    (let [sql       "WITH PEOPLE AS (SELECT 1 AS ID) SELECT ID FROM PEOPLE"
          inputs    [(declared-input "PUBLIC" "PEOPLE")]
          rewritten (rewrite sql (replacements-for inputs))]
      (is (empty? (table-refs rewritten))
          (str "the only PEOPLE here is the CTE, so the query should read no table at all; "
               "rewritten=" (pr-str rewritten))))))

(deftest table-qualified-column-reference-test
  (testing "a column qualified by table name is redirected along with the FROM clause"
    ;; Table-reference parsing reports FROM and JOIN sources only, so a qualifier left behind is
    ;; invisible to it; the rewritten query names a table that is no longer in scope.
    (let [sql       "SELECT PEOPLE.ID FROM PEOPLE"
          inputs    [(declared-input "PUBLIC" "PEOPLE")]
          rewritten (rewrite sql (replacements-for inputs))
          errors    (:errors (sql-tools/field-references :h2 rewritten))]
      (is (not-any? #(= :missing-table-alias (:type %)) errors)
          (str "rewritten=" (pr-str rewritten) " errors=" (pr-str errors))))))

(defn- validate
  "Run [[data-testing.validator/validate]] over a test declaring `inputs` and `expectations` against a transform
  reading `sql`. Returns the SQL a run executes for each SQL expectation, by name, when it accepts the test, and throws
  its refusal when it does not."
  [inputs expectations sql]
  (let [replacements (replacements-for inputs)]
    (data-testing.validator/validate
     :postgres
     {:inputs              inputs
      :expectations        expectations
      :referenced-tables   (declared-refs sql)
      :rewritten-query (rewrite sql replacements)
      :replacements        replacements
      :default-schema      "PUBLIC"})))

(deftest expectation-sql-reads-only-temp-tables-test
  (let [inputs [(declared-input "PUBLIC" "PEOPLE")]
        source "SELECT ID FROM PUBLIC.PEOPLE"]
    (testing "an expectation naming a table the test declares no input for is refused, naming both"
      ;; Input completeness is checked against the transform's references, never an expectation's, so
      ;; nothing stands in for ORDERS. Guard B covers the expectation's own SQL for exactly this.
      (is (thrown-with-msg?
           ExceptionInfo #"(?i)^The SQL of expectation \"leaks\" reads table\(s\) this test does not stand in for: orders"
           (validate inputs [{:type :empty :name "leaks" :sql "SELECT * FROM ORDERS"}] source))))
    (testing "an expectation reading the transform's output or a declared input is accepted, reading their temp tables"
      (is (= {"output" "SELECT * FROM TMP_OUT AS UNREFERENCED_TARGET"
              "input"  "SELECT * FROM TMP_IN_1 AS PEOPLE"}
             (validate inputs
                       [{:type :empty :name "output" :sql "SELECT * FROM UNREFERENCED_TARGET"}
                        {:type :empty :name "input"  :sql "SELECT * FROM PUBLIC.PEOPLE"}]
                       source))))
    (testing "an expectation holding a reference that cannot be replaced in its text is refused, naming the expectation"
      (is (thrown-with-msg?
           ExceptionInfo #"^The test could not point the reference to PUBLIC\.PEOPLE in the SQL of expectation \"split\" at a test table: "
           (validate inputs [{:type :empty :name "split" :sql "SELECT * FROM PUBLIC /* c */ . PEOPLE"}] source))))
    (testing "an expectation whose SQL cannot be parsed is refused as an authoring error, not a parser escape"
      (is (thrown-with-msg?
           ExceptionInfo #"^The SQL of expectation \"broken\" could not be parsed: "
           (validate inputs [{:type :empty :name "broken" :sql "SELECT * FROM WHERE ("}] source))))
    (testing "an expectation with no SQL of its own is nothing to check"
      (is (= {} (validate inputs
                          [{:type    :equals :name "rows" :format :rows
                            :columns [{:name "ID" :cast_type "INTEGER"}]
                            :rows    [{"ID" 1}]}]
                          source))))))

;;; ----------------------------------- Replacement-map construction -----------------------------------

(deftest a-qualifier-that-names-no-table-of-the-query-is-refused-with-the-aliasing-advice-test
  (let [inputs       [(declared-input "PUBLIC" "PEOPLE") (declared-input "PUBLIC" "ORDERS")]
        expectations [{:type :empty :name "none" :sql "SELECT * FROM UNREFERENCED_TARGET"}]]
    (testing "control: a column qualified by the name of a table read in FROM or a JOIN resolves, in parentheses too"
      (is (= ["none"]
             (keys (validate inputs expectations "SELECT PEOPLE.ID FROM PEOPLE JOIN ORDERS ON ORDERS.ID = PEOPLE.ID"))))
      (is (= ["none"]
             (keys (validate inputs expectations "SELECT PEOPLE.ID FROM (PEOPLE JOIN ORDERS ON ORDERS.ID = PEOPLE.ID)"))))
      (is (= ["none"]
             (keys (validate inputs expectations "SELECT P.ID FROM (PEOPLE P JOIN ORDERS O ON O.ID = P.ID)")))))
    (testing "a qualifier that names no table or alias of the query is refused, and the refusal states the rule for a qualifier"
      (is (thrown-with-msg?
           ExceptionInfo #"^The test could not point the query under test at test tables; these reference\(s\) remain: CUSTOMERS\. A column qualifier must name a table or alias that the query reads in FROM or a JOIN\. Give each table an alias and qualify its columns by the alias"
           (validate inputs expectations "SELECT CUSTOMERS.ID FROM PEOPLE JOIN ORDERS ON ORDERS.ID = PEOPLE.ID"))))))

(deftest same-table-name-in-two-schemas-test
  (let [inputs       [(declared-input "SALES" "ORDERS") (declared-input "ARCHIVE" "ORDERS")]
        replacements (replacements-for inputs)]
    (testing "an unqualified reference is ambiguous and must not be resolved to either schema"
      (let [refs (table-refs (rewrite "SELECT * FROM ORDERS" replacements))]
        (is (not (contains? refs {:schema nil :table "tmp_in_1"})) (str "refs=" (pr-str refs)))
        (is (not (contains? refs {:schema nil :table "tmp_in_2"})) (str "refs=" (pr-str refs)))))
    (testing "a qualified reference resolves to its own schema's temp table"
      (is (= #{{:schema nil :table "tmp_in_1"}}
             (table-refs (rewrite "SELECT * FROM SALES.ORDERS" replacements))))
      (is (= #{{:schema nil :table "tmp_in_2"}}
             (table-refs (rewrite "SELECT * FROM ARCHIVE.ORDERS" replacements)))))))

(deftest catalog-qualified-reference-test
  (testing "a catalog-qualified reference loses its catalog along with its schema"
    ;; A replacement carries a table and a schema but no catalog, so a three-part reference keeps
    ;; the catalog it came with and ends up naming a table that exists under no such catalog.
    (let [inputs    [(declared-input "PUBLIC" "ORDERS")]
          rewritten (rewrite "SELECT * FROM MYDB.PUBLIC.ORDERS" (replacements-for inputs))]
      (is (not (str/includes? (u/lower-case-en rewritten) "mydb"))
          (str "rewritten=" (pr-str rewritten))))))

(deftest colliding-replacement-keys-test
  (testing "two declarations a reference cannot tell apart are refused, rather than one winning"
    ;; With PUBLIC the default schema, a bare declaration and an explicit-PUBLIC declaration of the
    ;; same table both register the key {:table "ORDERS"}. Whichever lost the collision would keep
    ;; its fixture loaded but unreferenced, and the query would read the other one's data.
    (let [inputs [(declared-input nil "ORDERS") (declared-input "PUBLIC" "ORDERS")]]
      (is (= ["ORDERS" "PUBLIC.ORDERS"]
             (#'data-testing.validator/colliding-inputs inputs "PUBLIC")))))
  (testing "two declarations differing only in case are the same table to a reference, so they collide"
    (let [inputs [(declared-input "public" "orders") (declared-input "PUBLIC" "ORDERS")]]
      (is (= ["public.orders" "PUBLIC.ORDERS"]
             (#'data-testing.validator/colliding-inputs inputs "PUBLIC")))))
  (testing "the same table in two schemas is not a collision: a qualified reference tells them apart"
    (let [inputs [(declared-input "SALES" "ORDERS") (declared-input "ARCHIVE" "ORDERS")]]
      (is (= [] (#'data-testing.validator/colliding-inputs inputs "PUBLIC"))))))

;;; ------------------------------- Occurrences that are not references -------------------------------

(deftest non-reference-occurrences-are-left-alone-test
  (testing "a declared table's name in a column, literal or alias is not a reference and must survive"
    ;; Table and column names collide routinely — status, type, source, state. A rewrite that
    ;; matched names rather than references would corrupt all of these.
    (let [inputs       [(declared-input "PUBLIC" "PEOPLE") (declared-input "PUBLIC" "ORDERS")]
          replacements (replacements-for inputs)]
      (doseq [[desc sql] [["a column named like another declared table" "SELECT PEOPLE FROM ORDERS"]
                          ["a column whose name contains one"           "SELECT PEOPLE_COUNT FROM ORDERS"]
                          ["a string literal"                           "SELECT * FROM ORDERS WHERE SRC = 'PEOPLE'"]
                          ["an alias"                                   "SELECT X AS PEOPLE FROM ORDERS"]]]
        (testing desc
          (let [rewritten (rewrite sql replacements)]
            (is (= #{{:schema nil :table "tmp_in_2"}} (table-refs rewritten))
                (str "only ORDERS is a reference here; rewritten=" (pr-str rewritten)))
            (is (str/includes? rewritten "PEOPLE")
                (str "PEOPLE is not a reference here and should survive; rewritten="
                     (pr-str rewritten)))))))))

;;; ------------------------------------------ Output token ------------------------------------------

(def ^:private output-token
  "The token an expectation writes for an output that has no real table."
  "{{output}}")

(def ^:private token-replacements
  "Replacements mapping PUBLIC.PEOPLE to TMP_IN_1 and the reserved output name to TMP_OUT."
  (data-testing.compile/table-replacements
   [{:schema nil :name data-testing.compile/output-name}]
   {(declared-input "PUBLIC" "PEOPLE") "TMP_IN_1"}
   "TMP_OUT" "PUBLIC"))

(deftest output-token-rewrites-to-the-output-temp-table-test
  (doseq [[desc sql] [["in FROM"                     "SELECT * FROM {{output}}"]
                      ["in a JOIN next to an input"  "SELECT o.X FROM {{output}} o JOIN PEOPLE p ON p.ID = o.X"]
                      ["as a column qualifier"       "SELECT {{output}}.X FROM {{output}}"]
                      ["with spaces inside braces"   "SELECT * FROM {{ output }}"]]]
    (testing desc
      (let [rewritten (data-testing.compile/replace-tables :h2 sql token-replacements output-token)]
        (is (contains? (table-refs rewritten) {:schema nil :table "tmp_out"})
            (str "rewritten=" (pr-str rewritten)))
        (is (only-temp-tables? (table-refs rewritten))
            (str "rewritten=" (pr-str rewritten)))
        (is (= #{} (data-testing.compile/dangling-qualifiers :h2 rewritten))
            (str "rewritten=" (pr-str rewritten)))))))

(deftest output-token-in-a-string-literal-is-replaced-test
  (testing "the token is replaced as text before any parse, so a literal holding it changes too"
    (let [rewritten (data-testing.compile/replace-tables
                     :h2 "SELECT * FROM {{output}} WHERE NOTE = '{{output}}'" token-replacements output-token)]
      (is (str/includes? rewritten (str "'" data-testing.compile/output-name "'"))
          (str "rewritten=" (pr-str rewritten))))))

(deftest output-token-is-left-alone-without-a-token-test
  (testing "with no token, `{{output}}` reaches the parser as written, and it cannot parse it"
    (doseq [rewrite-fn [#(data-testing.compile/replace-tables :h2 % token-replacements)
                        #(data-testing.compile/replace-tables :h2 % token-replacements nil)]]
      (is (sql-parsing/parse-error?
           (try (rewrite-fn "SELECT * FROM {{output}}")
                nil
                (catch Exception e e)))))))

;;; ------------------------------------------- End to end -------------------------------------------

(deftest ^:mb/driver-tests case-mismatched-run-must-not-report-on-real-data-test
  (testing "a run whose rewrite misses must refuse rather than report a result read from real tables"
    (mt/test-drivers (data-testing.test-util/data-test-drivers)
      (let [mp                            (mt/metadata-provider)
            {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))
            target                        "mb_remapping_probe_case_mismatch"]
        (mt/with-temp [:model/Transform {transform-id :id :as transform}
                       {:source {:type  :query
                                 :query (lib/native-query
                                         mp (str "SELECT id, name FROM " (data-testing.test-util/qualified schema (u/lower-case-en table))))}
                        :target {:type     "table"
                                 :schema   schema
                                 :name     target
                                 :database (mt/id)}}]
          (mt/with-temp [:model/TransformTest transform-test
                         {:transform_id transform-id
                          :inputs       [{:table  {:schema schema :name table}
                                          :format :sql
                                          :sql    "SELECT -1 AS id, 'fixture' AS name"}]
                          :expectations [{:type :empty
                                          :name "the output holds only the fixture row"
                                          :sql  (str "SELECT * FROM " (data-testing.test-util/qualified schema target) " WHERE id <> -1")}]}]
            ;; The declared input names the table as sync reports it; the transform names it in
            ;; lower case. Refusing the run is a fine answer. Reporting :failed is not — it means
            ;; the fixture was ignored and the expectation was measured against real rows.
            (let [outcome (try
                            (data-testing.test-util/run-as-admin! :transform transform transform-test)
                            (catch Exception e
                              {:refused (ex-message e)}))]
              (is (not= {:status :failed} outcome)
                  (str "driver=" driver/*driver* " outcome=" (pr-str outcome))))))))))

(deftest ^:mb/driver-tests target-table-is-never-created-test
  (testing "a run leaves no trace in the warehouse: the transform's target is never materialized"
    (mt/test-drivers (data-testing.test-util/data-test-drivers)
      (let [mp                            (mt/metadata-provider)
            {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))
            target                        "mb_remapping_probe_target"]
        (mt/with-temp [:model/Transform {transform-id :id :as transform}
                       {:source {:type  :query
                                 :query (lib/native-query mp (str "SELECT id, name FROM " (data-testing.test-util/qualified schema table)))}
                        :target {:type     "table"
                                 :schema   schema
                                 :name     target
                                 :database (mt/id)}}
                       :model/TransformTest transform-test
                       {:transform_id transform-id
                        :inputs       [{:table  {:schema schema :name table}
                                        :format :sql
                                        :sql    "SELECT -1 AS id, 'fixture' AS name"}]
                        :expectations [{:type :empty
                                        :name "the output holds only the fixture row"
                                        :sql  (str "SELECT * FROM " (data-testing.test-util/qualified schema target) " WHERE id <> -1")}]}]
          (is (= :passed (:status (data-testing.test-util/run-as-admin! :transform transform transform-test))))
          (is (not (driver/table-exists? driver/*driver* (lib.metadata/database (mt/metadata-provider)) {:schema schema :name target}))))))))
