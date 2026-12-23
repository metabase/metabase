(ns ^:mb/driver-tests metabase-enterprise.data-testing.real-database-unchanged-test
  "A card or transform test leaves the schemas and tables of the real database as they were, whatever the SQL under
  test says."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.driver :as driver]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib.core :as lib]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private no-changes
  {:schemas-created #{} :schemas-dropped #{} :tables-created #{} :tables-dropped #{}})

(defn- schemas-and-tables!
  "The names of the `:schemas`, and the `[schema table]` pairs of the `:tables`, of the current driver's server.
  Postgres's own schemas, one per session with a temporary table among them, are left out."
  []
  (let [rows  (fn [sql] (map (comp vec vals) (data-testing.test-util/execute-on-test-data! sql)))
        ours? (fn [[schema]] (not (str/starts-with? schema "pg_")))]
    {:schemas (into #{} (comp (filter ours?) (map first))
                    (rows "SELECT schema_name FROM information_schema.schemata"))
     :tables  (into #{} (filter ours?)
                    (rows "SELECT table_schema, table_name FROM information_schema.tables"))}))

(defn- changes
  [before after]
  {:schemas-created (set/difference (:schemas after) (:schemas before))
   :schemas-dropped (set/difference (:schemas before) (:schemas after))
   :tables-created  (set/difference (:tables after) (:tables before))
   :tables-dropped  (set/difference (:tables before) (:tables after))})

(defn- drop-leftover-tables!
  "Drops the permanent tables with a test table's name that are not in `before`."
  [before]
  (doseq [[schema table] (:tables-created (changes before (schemas-and-tables!)))
          :when (str/starts-with? table "mb_test_")]
    (data-testing.test-util/execute-on-test-data!
     (str "DROP TABLE " (sql.u/quote-name driver/*driver* :table schema table)))))

(defn- new-schema-name
  []
  (str "data_test_" (u/lower-case-en (mt/random-name))))

(defn- do-with-schema!
  "Calls `f` with the name of a new schema whose table `source` holds the id 7. Drops the schema afterwards."
  [f]
  (let [schema (new-schema-name)]
    (try
      (data-testing.test-util/execute-on-test-data! (str "CREATE SCHEMA " schema))
      (data-testing.test-util/execute-on-test-data! (str "CREATE TABLE " schema ".source (id INTEGER)"))
      (data-testing.test-util/execute-on-test-data! (str "INSERT INTO " schema ".source VALUES (7)"))
      (f schema)
      (finally
        (data-testing.test-util/execute-on-test-data!
         (str "DROP SCHEMA IF EXISTS " schema (when (= :postgres driver/*driver*) " CASCADE")))))))

(defn- id-column
  []
  [{:name "id" :cast_type (first (data-testing.test-util/cast-types))}])

(defn- input
  "Test data for the table `table` of `schema`: one row, with the id 1."
  [schema table]
  {:table {:schema schema :name table} :format "rows" :columns (id-column) :rows [{"id" 1}]})

(defn- save-and-run!
  "Saves, over the API, a `test-type` test of `sql` with `inputs` that expects one row with the id 1, and runs it when
  it is saved. Returns the response of the run, or that of the save when the save is refused."
  [test-type sql inputs]
  (let [query (lib/native-query (mt/metadata-provider) sql)
        save-and-run (fn [subject-key subject-id]
                       (let [path  (str "ee/" (name test-type) "-test")
                             saved (mt/user-http-request :crowberto :post path
                                                         {subject-key   subject-id
                                                          :name         "My test"
                                                          :inputs       inputs
                                                          :expectations [{:type    "equals"
                                                                          :name    "the row of the test data"
                                                                          :format  "rows"
                                                                          :columns (id-column)
                                                                          :rows    [{"id" 1}]}]})]
                         (if-let [test-id (:id saved)]
                           (mt/user-http-request :crowberto :post (str path "/" test-id "/run"))
                           saved)))]
    (mt/with-model-cleanup [:model/DataTestRun :model/CardTest :model/TransformTest]
      (case test-type
        :card      (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
                     (save-and-run :card_id card-id))
        :transform (mt/with-temp [:model/Transform {transform-id :id}
                                  {:source {:type :query :query query}
                                   :target {:type     "table"
                                            :schema   (:schema (data-testing.test-util/table-ref :people))
                                            :name     "data_test_target"
                                            :database (mt/id)}}]
                     (save-and-run :transform_id transform-id))))))

(defn- attempt!
  "The `:response` of [[save-and-run!]], and the `:changes` that the attempt made to the real database. Drops the
  tables that the run left."
  [test-type sql inputs]
  (let [before (schemas-and-tables!)]
    (try
      (let [response (save-and-run! test-type sql inputs)]
        {:response response
         :changes  (changes before (schemas-and-tables!))})
      (finally
        (drop-leftover-tables! before)))))

(defn- check-select-passes!
  [test-type schema]
  (testing "control: a test of a SELECT is saved, passes on its test data, and changes nothing"
    (is (=? {:response {:status "passed"} :changes no-changes}
            (attempt! test-type (str "SELECT id FROM " schema ".source") [(input schema "source")])))))

(defn- do-with-default-connection-only!
  "Calls `thunk` with transform tests licensed and no writable connection on the test database, whose default login may
  create tables and schemas."
  [thunk]
  (mt/with-premium-features #{:transforms-basic :transforms-testing}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (try
        (thunk)
        (finally
          ;; A run whose SQL commits leaves its temporary tables on its pooled connection, which this closes.
          (driver/notify-database-updated driver/*driver* (mt/db)))))))

(deftest a-test-of-sql-that-drops-or-creates-a-schema-changes-no-schema-test
  (mt/test-driver :mysql
    (do-with-default-connection-only!
     (fn []
       (doseq [test-type [:card :transform]]
         (testing test-type
           (do-with-schema!
            (fn [schema]
              (check-select-passes! test-type schema)
              (testing "control: a test of DROP DATABASE is refused and changes nothing"
                (is (=? {:response {:error-code string?} :changes no-changes}
                        (attempt! test-type (str "DROP DATABASE " schema) []))))
              (testing "premise: the schema and its table exist"
                (is (contains? (:tables (schemas-and-tables!)) [schema "source"])))
              (testing "a test of DROP SCHEMA leaves the schema and its table"
                (is (= no-changes
                       (:changes (attempt! test-type (str "DROP SCHEMA " schema) [])))))))
           (let [schema (new-schema-name)]
             (try
               (testing "premise: no schema has the new name"
                 (is (not (contains? (:schemas (schemas-and-tables!)) schema))))
               (testing "a test of CREATE SCHEMA creates no schema"
                 (is (= no-changes
                        (:changes (attempt! test-type (str "CREATE SCHEMA " schema) [])))))
               (finally
                 (data-testing.test-util/execute-on-test-data! (str "DROP SCHEMA IF EXISTS " schema)))))))))))

(deftest a-test-of-sql-that-creates-a-table-leaves-no-table-test
  (mt/test-drivers #{:postgres :mysql}
    (do-with-default-connection-only!
     (fn []
       (doseq [test-type [:card :transform]]
         (testing test-type
           (do-with-schema!
            (fn [schema]
              (let [create-table (str "CREATE TABLE " schema ".made AS SELECT id FROM " schema ".source")
                    inputs       [(input schema "source") (input schema "made")]]
                (testing "premise: the table that the SQL reads exists, and the one that it creates does not"
                  (is (= #{[schema "source"]}
                         (into #{} (filter #(= schema (first %))) (:tables (schemas-and-tables!))))))
                (check-select-passes! test-type schema)
                (when (= :postgres driver/*driver*)
                  (testing "control: without a COMMIT, a test of CREATE TABLE AS leaves no table"
                    (is (= no-changes
                           (:changes (attempt! test-type create-table inputs))))))
                (testing "a test of CREATE TABLE AS that commits, as MySQL does by itself, leaves no table"
                  (is (= no-changes
                         (:changes (attempt! test-type
                                             (cond-> create-table
                                               (= :postgres driver/*driver*) (str "; COMMIT"))
                                             inputs))))))))))))))

(defn- run-saved-earlier!
  "Runs a card test of `sql` with `inputs`, saved without the API's checks as an import saves it, and returns the
  response and whether a run was recorded."
  [sql inputs]
  (mt/with-model-cleanup [:model/DataTestRun]
    (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (lib/native-query (mt/metadata-provider) sql)}
                   :model/CardTest {test-id :id} {:card_id      card-id
                                                  :name         "Saved earlier"
                                                  :inputs       inputs
                                                  :expectations [{:type "empty" :name "none"
                                                                  :sql  "SELECT * FROM {{output}} WHERE 1 = 0"}]}]
      {:response  (mt/user-http-request :crowberto :post (str "ee/card-test/" test-id "/run"))
       :recorded? (t2/exists? :model/DataTestRun :test_type "card" :test_id test-id)})))

(deftest a-test-of-sql-that-changes-the-database-is-refused-test
  (mt/test-drivers #{:postgres :mysql}
    (do-with-default-connection-only!
     (fn []
       (do-with-schema!
        (fn [schema]
          (let [drop-table (str "DROP TABLE " schema ".source")
                inputs     [(input schema "source")]]
            (doseq [test-type [:card :transform]]
              (testing (str test-type ": a save is refused, naming the statement")
                (is (=? {:response {:error-code (str (name test-type) "-test.modifying-statement")
                                    :statements ["DROP"]}
                         :changes  no-changes}
                        (attempt! test-type drop-table inputs)))))
            (testing "a run of a card test saved without the checks is refused, and no run is recorded"
              (is (=? {:response  {:error-code "card-test.modifying-statement"}
                       :recorded? false}
                      (run-saved-earlier! drop-table inputs))))
            (testing "premise: the table is still there"
              (is (contains? (:tables (schemas-and-tables!)) [schema "source"]))))))))))

(defn- save-card-test!
  "Saves, over the API, a card test of `sql` with `inputs` and an expectation that always passes, and returns its id."
  [sql inputs]
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/native-query (mt/metadata-provider) sql)}]
    (mt/with-model-cleanup [:model/CardTest]
      (:id (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                 {:card_id      card-id
                                  :name         "My test"
                                  :inputs       inputs
                                  :expectations [{:type "empty" :name "none"
                                                  :sql  "SELECT * FROM {{output}} WHERE 1 = 0"}]})))))

(deftest sql-that-changes-nothing-is-not-refused-test
  (testing "control: SQL whose statements change nothing is not refused for them"
    (mt/test-driver :postgres
      (do-with-default-connection-only!
       (fn []
         (do-with-schema!
          (fn [schema]
            ;; On Postgres, the run of such a test fails apart from this check: a data test reads one result set.
            (doseq [sql [(str "SELECT id FROM " schema ".source; -- done")
                         (str "SELECT id FROM " schema ".source; SELECT 1")]]
              (testing sql
                (is (pos-int? (save-card-test! sql [(input schema "source")]))))))))))))
