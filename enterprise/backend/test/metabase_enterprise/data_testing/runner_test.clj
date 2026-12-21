(ns ^:mb/driver-tests metabase-enterprise.data-testing.runner-test
  (:require
   [clojure.test :refer :all]
   [malli.core :as mc]
   [medley.core :as m]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.expectations.report :as expectations.report]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.data-testing.util :as data-testing.u]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util.metadata-providers.mock :as providers.mock]
   [metabase.query-processor :as qp]
   [metabase.revisions.core :as revisions]
   [metabase.revisions.models.revision :as revision]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.sql-tools.settings :as sql-tools.settings]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [next.jdbc]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- with-people-transform
  "Call `f` with the schema and name of the people table and a transform selecting `id, name` from it into
  `people_summary` in the same schema."
  [f]
  (let [mp                            (mt/metadata-provider)
        {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))]
    (mt/with-temp [:model/Transform transform
                   {:source {:type  :query
                             :query (lib/native-query mp (str "SELECT id, name FROM " (data-testing.test-util/qualified schema table)))}
                    :target {:type     "table"
                             :schema   schema
                             :name     "people_summary"
                             :database (mt/id)}}]
      (f schema table transform))))

(defn- run-test!
  "Run a transform test over `transform` with one SQL input standing in for `schema`.`table`."
  [schema table transform input-sql expectations]
  (mt/with-temp [:model/TransformTest transform-test
                 {:transform_id (:id transform)
                  :inputs       [{:table  {:schema schema :name table}
                                  :format :sql
                                  :sql    input-sql}]
                  :expectations expectations}]
    (data-testing.test-util/run-as-admin! :transform transform transform-test)))

(defn- drivers-resolving-bare-tables
  "The test drivers that resolve an unqualified table reference to the schema the test data lives in. Redshift reports
  no default schema, so a read of `people` cannot be matched to the input declared for `sha__….people`."
  []
  (disj (data-testing.test-util/data-test-drivers) :redshift))

(def ^:private one-row "SELECT 1 AS id, 'abc' AS name")

(deftest ^:parallel definition-is-one-closed-schema-test
  (testing "the runner's definition names the subject namespace's schema, rather than a copy of it"
    (is (= ::data-testing.subject/definition (mc/form (mc/deref (mr/schema ::data-testing.runner/definition))))))
  (let [definition {:inputs [] :expectations [] :parameters {"id" 1}}]
    (doseq [schema [::data-testing.runner/definition ::data-testing.subject/definition]]
      (testing (str schema " admits the inputs, expectations and parameters of a test")
        (is (mr/validate schema definition)))
      (testing (str schema " refuses a key a run does not read")
        (is (not (mr/validate schema (assoc definition :name "a test"))))))))

(deftest validate-test-takes-the-definition-of-the-test-as-a-caller-holds-it-test
  (mt/test-driver :postgres
    (mt/with-temp [:model/Transform {transform-id :id} (data-testing.test-util/id-transform :people)]
      (mt/with-test-user :crowberto
        (let [transform  (t2/select-one :model/Transform :id transform-id)
              definition {:inputs       [(data-testing.test-util/people-rows-input "id")]
                          :expectations [{:type :empty :name "none" :sql "SELECT * FROM public.people_summary"}]}]
          (testing "control: the inputs and expectations alone validate"
            (is (nil? (data-testing.test-util/validate-test! :transform transform definition))))
          (testing "the body of a request to create the test validates the same, its other keys left out"
            (is (nil? (data-testing.test-util/validate-test!
                       :transform transform
                       (data-testing.runner/test-definition
                        (assoc definition :name "a test" :description nil :transform_id transform-id))))))
          (testing "so does the saved test"
            (is (nil? (data-testing.test-util/validate-test!
                       :transform transform
                       (data-testing.runner/test-definition
                        (assoc definition
                               :id 1 :name "a test" :transform_id transform-id :creator_id (mt/user->id :crowberto)))))))
          (testing "control: a definition holding a key a run does not read is refused"
            (is (thrown? clojure.lang.ExceptionInfo
                         (data-testing.test-util/validate-test! :transform transform
                                                                (assoc definition :name "a test"))))))))))

(deftest parameter-values-for-a-subject-without-parameters-are-refused-test
  (mt/with-temp [:model/Card      {card-id :id}      {:dataset_query (lib/native-query (mt/metadata-provider)
                                                                                       "SELECT ID FROM PUBLIC.PEOPLE")}
                 :model/Transform {transform-id :id} (data-testing.test-util/id-transform :people)
                 :model/Segment   {segment-id :id}   (data-testing.test-util/from-google-segment)]
    (doseq [[subject-type subject] [[:card (t2/select-one :model/Card :id card-id)]
                                    [:transform (t2/select-one :model/Transform :id transform-id)]
                                    [:segment (t2/select-one :model/Segment :id segment-id)]]
            :let [refusal (fn [parameters]
                            (data-testing.test-util/refusal
                             #(data-testing.test-util/validate-test!
                               subject-type subject
                               (cond-> {:inputs [] :expectations []}
                                 parameters (assoc :parameters parameters)))
                             :parameters))]]
      (testing (str "a " (name subject-type) " test")
        (testing "control: without parameter values, any refusal is for another reason"
          (is (not= ::data-testing.errors/parameters-not-taken (:error-type (refusal nil))))
          (is (not= ::data-testing.errors/parameters-not-taken (:error-type (refusal {})))))
        (testing "with parameter values is refused, as a 400 naming them"
          (let [{:keys [error-type message parameters]} (refusal {"status" "paid" "id" 1})]
            (is (= ::data-testing.errors/parameters-not-taken error-type))
            (is (= 400 (data-testing.errors/status-code error-type)))
            (is (= ["id" "status"] parameters))
            (is (re-find #"id, status" (str message)))))))))

(deftest run-transform-test-rows-input-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (let [mp                   (mt/metadata-provider)
              id-name              (:name (lib.metadata/field mp (mt/id :people :id)))
              name-name            (:name (lib.metadata/field mp (mt/id :people :name)))
              [int-type text-type] (data-testing.test-util/cast-types)
              output               (data-testing.test-util/qualified schema "people_summary")
              run                  (fn [rows sql]
                                     (mt/with-temp [:model/TransformTest transform-test
                                                    {:transform_id (:id transform)
                                                     :inputs       [{:table   {:schema schema :name table}
                                                                     :format  :rows
                                                                     :columns [{:name id-name :cast_type int-type}
                                                                               {:name name-name :cast_type text-type}]
                                                                     :rows    rows}]
                                                     :expectations [{:type :empty :name "check" :sql sql}]}]
                                       (:status (data-testing.test-util/run-as-admin! :transform transform transform-test))))
              two-rows             [{id-name 1 name-name "abc"} {id-name 2 name-name "def"}]]
          (testing "the transform reads the literal rows"
            (is (= :passed (run two-rows (str "SELECT * FROM " output " WHERE id NOT IN (1, 2) OR name IS NULL"))))
            (is (= :failed (run two-rows (str "SELECT * FROM " output " WHERE id = 2")))))
          (testing "no rows stand in for an empty table"
            (is (= :passed (run [] (str "SELECT * FROM " output))))))))))

(defn- check-empty-expectation!
  [schema table transform description where expected]
  (let [result (run-test! schema table transform one-row
                          [{:type :empty
                            :name description
                            :sql  (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_summary") " WHERE " where)}])]
    (is (= expected (:status result)))
    (is (= [{:name description :type :empty :status expected}]
           (mapv #(select-keys % [:name :type :status]) (:expectations result))))))

(deftest run-transform-test-empty-expectation-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (testing "passes when the query returns no rows"
          (check-empty-expectation! schema table transform "no rows" "name IS NULL" :passed))
        (testing "reads the input test data instead of the input table"
          (check-empty-expectation! schema table transform "input test data" "id <> 1" :passed))
        (testing "fails when the query returns rows"
          (check-empty-expectation! schema table transform "rows returned" "name = 'abc'" :failed))))))

(deftest run-transform-test-qualifiers-resolve-after-the-swap-test
  (testing "a column qualified by its table's name still resolves once the table is a temp table"
    (mt/test-drivers (data-testing.test-util/data-test-drivers)
      (let [mp                            (mt/metadata-provider)
            {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))
            qualified                     (data-testing.test-util/qualified schema table)]
        (doseq [[form sql] (cond-> {"the table's name, no alias"
                                    (str "SELECT " table ".id, " table ".name FROM " qualified " -- as written\n WHERE " table ".id > 0")

                                    "an alias"
                                    (str "SELECT p.id, p.name FROM " qualified " p WHERE p.id > 0")}
                             schema
                             (assoc "the schema and the table's name, no alias"
                                    (str "SELECT " qualified ".id, " qualified ".name FROM " qualified " WHERE " qualified ".id > 0")))]
          (testing form
            (mt/with-temp [:model/Transform transform
                           {:source {:type :query :query (lib/native-query mp sql)}
                            :target {:type "table" :schema schema :name "people_summary" :database (mt/id)}}]
              (let [status (fn [expectation-sql]
                             (:status (run-test! schema table transform one-row
                                                 [{:type :empty :name "check" :sql expectation-sql}])))
                    output (data-testing.test-util/qualified schema "people_summary")]
                (testing "the output holds the input's row, read through a qualifier in the expectation too"
                  (is (= :passed (status (str "SELECT * FROM " output
                                              " WHERE NOT (people_summary.id = 1 AND people_summary.name = 'abc')")))))
                (testing "control: an expectation that the input's row violates fails"
                  (is (= :failed (status (str "SELECT * FROM " output " WHERE people_summary.id = 1")))))))))))))

(deftest run-transform-test-reads-a-table-named-by-a-reserved-word-test
  (testing "a table whose name Postgres reserves, read without an alias, is read once it is a temp table"
    (mt/test-driver :postgres
      (let [mp                            (mt/metadata-provider)
            {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))]
        (mt/with-temp [:model/Transform transform
                       {:source {:type  :query
                                 :query (lib/native-query mp (str "SELECT id, name FROM " schema "." table))}
                        :target {:type "table" :schema schema :name "order" :database (mt/id)}}]
          (let [status (fn [expectation-sql]
                         (-> (run-test! schema table transform one-row [{:type :empty :name "check" :sql expectation-sql}])
                             (get-in [:expectations 0 :status])))]
            (testing "the output holds the input's row"
              (is (= :passed (status (str "SELECT * FROM " schema ".order WHERE id <> 1")))))
            (testing "the output, named in another case and through qualifiers with and without its schema, holds the row"
              (is (= :passed (status (str "SELECT * FROM " schema ".Order"
                                          " WHERE NOT (" schema ".order.id = 1 AND \"order\".name = 'abc')")))))
            (testing "control: an expectation that the input's row violates fails"
              (is (= :failed (status (str "SELECT * FROM " schema ".order WHERE " schema ".ORDER.id = 1")))))))))))

(deftest run-transform-test-input-sql-runs-as-written-test
  (testing "an input written in lower case with a comment fills its table with the rows that SQL returns"
    (mt/test-drivers (data-testing.test-util/data-test-drivers)
      (with-people-transform
        (fn [schema table transform]
          (let [input  "select 1 as id, 'abc' as name -- the fixture row"
                status (fn [where]
                         (:status (run-test! schema table transform input
                                             [{:type :empty :name "check"
                                               :sql  (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_summary") " WHERE " where)}])))]
            (testing "the output holds the input's row"
              (is (= :passed (status "NOT (id = 1 AND name = 'abc')"))))
            (testing "control: an expectation that the input's row violates fails"
              (is (= :failed (status "id = 1"))))))))))

(deftest run-transform-test-equals-sql-expectation-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (testing "the expected rows read the target table, which the run rewrites to the output"
          (is (= [:passed]
                 (mapv :status (:expectations (run-test! schema table transform one-row
                                                         [{:type :equals :name "rows" :format :sql
                                                           :sql  (str "SELECT id, name FROM " (data-testing.test-util/qualified schema "people_summary"))}]))))))))))

;; Do the statements of a transform test still run after one fails in the warehouse? A transform test runs every
;; statement in one transaction, and some databases abort that transaction on any error. Postgres recovers by setting a
;; savepoint before each statement. A driver with no such recovery returns false in its test extensions.
(defmethod driver/database-supports? [::driver/driver :test/transforms-testing-continues-after-error]
  [_driver _feature _database]
  true)

(deftest run-transform-test-expectation-after-a-warehouse-error-test
  (testing "an expectation whose query fails at the warehouse does not change the result of the next one"
    (mt/test-drivers (mt/normal-drivers-with-feature :transforms/testing :test/transforms-testing-continues-after-error)
      (with-people-transform
        (fn [schema table transform]
          (let [output   (data-testing.test-util/qualified schema "people_summary")
                result   (run-test! schema table transform one-row
                                    [{:type :empty :name "broken" :sql (str "SELECT no_such_column FROM " output)}
                                     {:type :empty :name "passes" :sql (str "SELECT * FROM " output " WHERE id <> 1")}])
                statuses (into {} (map (juxt :name :status)) (:expectations result))]
            (testing "the broken expectation is an error"
              (is (= :error (statuses "broken"))))
            (testing "the next expectation reports its own result"
              (is (= :passed (statuses "passes"))
                  (pr-str (:expectations result))))))))))

(deftest run-transform-test-empty-expectation-rows-test
  (mt/test-driver :postgres
    (with-people-transform
      (fn [schema table transform]
        (let [output  (data-testing.test-util/qualified schema "people_summary")
              result  (run-test! schema table transform one-row
                                 [{:type :empty :name "two ids" :sql (str "SELECT id, id FROM " output)}
                                  {:type :empty
                                   :name "many rows"
                                   :sql  (str "SELECT s.n FROM " output ", generate_series(1, 60) AS s(n)")}])
              by-name (m/index-by :name (:expectations result))]
          (testing "rows with two columns of one name are an error that names the column"
            (is (=? {:status :error
                     :error  {:type    ::data-testing.errors/expectation-failed
                              :message #".*more than one column with the same name: id\..*"}}
                    (by-name "two ids"))))
          (testing "more rows than the report's cap are reported as truncated"
            (is (=? {:status    :failed
                     :truncated pos-int?}
                    (by-name "many rows")))
            (is (= expectations.report/row-cap (count (:sample (by-name "many rows")))))))))))

(deftest run-transform-test-equals-expectation-many-differing-rows-test
  (mt/test-driver :postgres
    (with-people-transform
      (fn [schema table transform]
        (let [expected (fn [n]
                         {:type   :equals
                          :name   (str n " rows")
                          :format :sql
                          :sql    (format "SELECT s.n + 100 AS id, 'abc' AS name FROM generate_series(1, %d) AS s(n)"
                                          n)})
              result   (run-test! schema table transform
                                  "SELECT s.n AS id, 'abc' AS name FROM generate_series(1, 30) AS s(n)"
                                  [(expected 30) (expected 150)])
              by-name  (m/index-by :name (:expectations result))]
          (testing "30 extra and 30 missing rows are all reported, and nothing is truncated"
            (is (=? {:status :failed :truncated 0} (by-name "30 rows")))
            (is (= [30 30] (map #(count (% (by-name "30 rows"))) [:extra-rows :missing-rows]))))
          (testing "more differing rows than a result reports are reported as truncated"
            (is (=? {:status :failed :truncated pos-int?} (by-name "150 rows")))
            (is (= expectations.report/row-cap (count (:missing-rows (by-name "150 rows")))))))))))

(defn- check-persisted-run!
  [schema table transform where expected]
  (mt/with-temp [:model/TransformTest {transform-test-id :id :as transform-test}
                 {:transform_id (:id transform)
                  :inputs       [{:table  {:schema schema :name table}
                                  :format :sql
                                  :sql    one-row}]
                  :expectations [{:type :empty
                                  :name "check"
                                  :sql  (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_summary") " WHERE " where)}]}]
    (is (= expected (:status (data-testing.test-util/run-as-admin! :transform transform transform-test))))
    (let [run (t2/select-one :model/DataTestRun :test_type :transform :test_id transform-test-id)]
      (is (= expected (:status run)))
      (is (= (mt/user->id :crowberto) (:initiated_by run)))
      (is (some? (:start_time run)))
      (is (some? (:end_time run))))))

(deftest run-transform-test-persists-passed-run-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (check-persisted-run! schema table transform "name IS NULL" :passed)))))

(deftest run-transform-test-persists-failed-run-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (check-persisted-run! schema table transform "id = 1" :failed)))))

(deftest run-transform-test-persists-post-validation-error-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (mt/with-temp [:model/TransformTest {transform-test-id :id :as transform-test}
                       {:transform_id (:id transform)
                        :inputs       [{:table  {:schema schema :name table}
                                        :format :sql
                                        :sql    "SELECT * FROM transform_test_input_that_does_not_exist"}]
                        :expectations [{:type :empty
                                        :name "never reached"
                                        :sql  (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_summary"))}]}]
          (is (thrown? ExceptionInfo
                       (data-testing.test-util/run-as-admin! :transform transform transform-test)))
          (let [run (t2/select-one :model/DataTestRun :test_type :transform :test_id transform-test-id)]
            (is (= :error (:status run)))
            (is (some? (:end_time run)))))))))

(deftest run-transform-test-equals-passes-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (testing "passes when the output matches the expected rows"
          (let [result (run-test! schema table transform one-row
                                  [{:type :equals :name "output" :format :rows
                                    :columns (data-testing.test-util/id+name)
                                    :rows    [{"id" 1 "name" "abc"}]}])]
            (is (= :passed (:status result)))
            (is (= [:passed] (mapv :status (:expectations result))))))))))

(deftest run-transform-test-equals-cell-mismatch-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (testing "a single differing cell is reported by column name"
          (let [result   (run-test! schema table transform one-row
                                    [{:type :equals :name "output" :format :rows
                                      :columns (data-testing.test-util/id+name)
                                      :rows    [{"id" 1 "name" "xyz"}]}])
                [expect] (:expectations result)]
            (is (= :failed (:status result)))
            (is (= :failed (:status expect)))
            (is (= {:actual 1 :expected 1} (:row-counts expect)))
            (is (= [{:column "name" :expected "xyz" :actual "abc"}]
                   (:cell-mismatches expect)))))))))

(deftest run-transform-test-equals-ignores-undeclared-columns-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (testing "a column the expectation does not declare is not compared"
          (let [result (run-test! schema table transform one-row
                                  [{:type :equals :name "id only" :format :rows
                                    :columns [{:name "id" :cast_type (first (data-testing.test-util/cast-types))}]
                                    :rows    [{"id" 1}]}])]
            (is (= :passed (:status result)))))))))

(deftest run-transform-test-equals-is-multiset-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (testing "a duplicated output row fails against a single expected row"
          ;; Set difference (a plain EXCEPT) passes here; multiset difference must not.
          (let [result   (run-test! schema table transform
                                    (str "SELECT id, name FROM (" one-row " UNION ALL " one-row ") AS t")
                                    [{:type :equals :name "output" :format :rows
                                      :columns (data-testing.test-util/id+name)
                                      :rows    [{"id" 1 "name" "abc"}]}])
                [expect] (:expectations result)]
            (is (= :failed (:status result)))
            (is (= {:actual 2 :expected 1} (:row-counts expect)))
            (is (= [{"id" 1 "name" "abc"}] (:extra-rows expect)))
            (is (= [] (:missing-rows expect)))))))))

(deftest run-transform-test-equals-matches-null-cells-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (with-people-transform
      (fn [schema table transform]
        (testing "a NULL cell in the output cancels against a nil in the expectation"
          ;; `GROUP BY` folds NULLs together. An equality-based difference leaves the row
          ;; uncancelled, reporting it as both missing and extra.
          (let [result (run-test! schema table transform
                                  (str "SELECT 1 AS id, CAST(NULL AS " (second (data-testing.test-util/cast-types)) ") AS name")
                                  [{:type :equals :name "output" :format :rows
                                    :columns (data-testing.test-util/id+name)
                                    :rows    [{"id" 1 "name" nil}]}])]
            (is (= :passed (:status result)))))))))

(deftest run-transform-test-rejects-undeclared-input-test
  (testing "Guard A: a transform reading a table with no declared input is refused,"
    (mt/test-drivers (data-testing.test-util/data-test-drivers)
      ;; the transform reads people, but the test declares no input for it — running would leave
      ;; people pointing at the real table (read production, false-green). Must reject before running.
      (let [mp                            (mt/metadata-provider)
            {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))]
        (mt/with-temp [:model/Transform transform
                       {:source {:type  :query
                                 :query (lib/native-query mp (str "SELECT id, name FROM " (data-testing.test-util/qualified schema table)))}
                        :target {:type "table" :schema schema :name "people_summary" :database (mt/id)}}
                       :model/TransformTest transform-test
                       {:transform_id (:id transform)
                        :inputs       []
                        :expectations [{:type :empty :name "all" :sql (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_summary"))}]}]
          (let [ex (try (data-testing.test-util/run-as-admin! :transform transform transform-test)
                        nil
                        (catch ExceptionInfo e e))]
            (testing "throws"
              (is (some? ex)))
            (testing "with a typed refusal that names the undeclared table"
              (is (= ::data-testing.errors/missing-inputs (:error-type (ex-data ex))))
              (is (re-find (re-pattern (str "(?i)" table)) (ex-message ex))))
            (testing "without creating a run"
              (is (false? (t2/exists? :model/DataTestRun
                                      :test_type :transform
                                      :test_id (:id transform-test)))))))))))

(deftest run-transform-test-rejects-partially-declared-inputs-test
  (testing "Guard A: a join declaring only some of its input tables is rejected, naming the gap,"
    (mt/test-drivers (data-testing.test-util/data-test-drivers)
      ;; reads orders and people; declares only orders → people would fall through to the real table.
      (let [mp                              (mt/metadata-provider)
            {pschema :schema, people :name} (data-testing.test-util/table-ref :people)
            {oschema :schema, orders :name} (data-testing.test-util/table-ref :orders)]
        (mt/with-temp [:model/Transform transform
                       {:source {:type  :query
                                 :query (lib/native-query
                                         mp (str "SELECT o.id, p.name"
                                                 " FROM " (data-testing.test-util/qualified oschema orders) " o"
                                                 " JOIN " (data-testing.test-util/qualified pschema people) " p ON o.user_id = p.id"))}
                        :target {:type "table" :schema oschema :name "order_owners" :database (mt/id)}}
                       :model/TransformTest transform-test
                       {:transform_id (:id transform)
                        :inputs       [{:table {:schema oschema :name orders} :format :sql
                                        :sql "SELECT 1 AS id, 1 AS user_id"}]
                        :expectations [{:type :empty :name "all" :sql (str "SELECT * FROM " (data-testing.test-util/qualified oschema "order_owners"))}]}]
          (let [ex (try (data-testing.test-util/run-as-admin! :transform transform transform-test)
                        nil
                        (catch ExceptionInfo e e))]
            (is (= ::data-testing.errors/missing-inputs (:error-type (ex-data ex))))
            (testing "names the undeclared people, not the declared orders"
              (is (re-find (re-pattern (str "(?i)" people)) (ex-message ex)))
              (is (not (re-find (re-pattern (str "(?i)" orders)) (ex-message ex)))))))))))

(deftest run-transform-test-rejects-unused-input-test
  (testing "Guard A: a declared input for a table the transform does not read is refused,"
    (mt/test-drivers (data-testing.test-util/data-test-drivers)
      ;; reads only people, but declares an input for orders too — a stale/mistyped fake.
      (let [mp                            (mt/metadata-provider)
            {schema :schema, people :name} (lib.metadata/table mp (mt/id :people))
            orders                        (:name (lib.metadata/table mp (mt/id :orders)))]
        (mt/with-temp [:model/Transform transform
                       {:source {:type  :query
                                 :query (lib/native-query mp (str "SELECT id, name FROM " (data-testing.test-util/qualified schema people)))}
                        :target {:type "table" :schema schema :name "people_summary" :database (mt/id)}}
                       :model/TransformTest transform-test
                       {:transform_id (:id transform)
                        :inputs       [{:table (data-testing.test-util/table-ref :people) :format :sql
                                        :sql "SELECT 1 AS id, 'x' AS name"}
                                       {:table (data-testing.test-util/table-ref :orders) :format :sql
                                        :sql "SELECT 1 AS id"}]
                        :expectations [{:type :empty :name "all" :sql (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_summary"))}]}]
          (let [ex (try (data-testing.test-util/run-as-admin! :transform transform transform-test)
                        nil
                        (catch ExceptionInfo e e))]
            (is (= ::data-testing.errors/unused-inputs (:error-type (ex-data ex))))
            (testing "names the unused orders, not the read people"
              (is (re-find (re-pattern (str "(?i)" orders)) (ex-message ex)))
              (is (not (re-find (re-pattern (str "(?i)" people)) (ex-message ex)))))))))))

(deftest run-transform-test-rejects-duplicate-input-table-test
  (testing "two inputs targeting the same table (even with different fixture SQL) are rejected 400,"
    (mt/test-drivers (data-testing.test-util/data-test-drivers)
      ;; both inputs fixture `people`, differing only in SQL — they would collide on one temp table
      ;; and silently drop a fixture. Reject on :table, not on the whole (distinct) input map.
      (let [mp                            (mt/metadata-provider)
            {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))]
        (mt/with-temp [:model/Transform transform
                       {:source {:type  :query
                                 :query (lib/native-query mp (str "SELECT id, name FROM " (data-testing.test-util/qualified schema table)))}
                        :target {:type "table" :schema schema :name "people_summary" :database (mt/id)}}
                       :model/TransformTest transform-test
                       {:transform_id (:id transform)
                        :inputs       [{:table (data-testing.test-util/table-ref :people) :format :sql :sql "SELECT 1 AS id, 'a' AS name"}
                                       {:table (data-testing.test-util/table-ref :people) :format :sql :sql "SELECT 2 AS id, 'b' AS name"}]
                        :expectations [{:type :empty :name "all" :sql (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_summary"))}]}]
          (let [ex (try (data-testing.test-util/run-as-admin! :transform transform transform-test)
                        nil
                        (catch ExceptionInfo e e))]
            (is (= ::data-testing.errors/duplicate-input-table (:error-type (ex-data ex))))
            (is (re-find #"(?i)duplicate" (ex-message ex)))))))))

(deftest run-transform-test-rejects-unparseable-source-test
  (testing "a SQLGlot parse failure cannot masquerade as a source with no table reads"
    (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
      (mt/test-drivers (data-testing.test-util/data-test-drivers)
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Transform transform
                         {:source {:type :query
                                   :query (lib/native-query mp "SELECT * FROM WHERE (")}
                          :target {:type "table" :schema "public" :name "parse_test" :database (mt/id)}}
                         :model/TransformTest transform-test
                         {:transform_id (:id transform) :inputs [] :expectations []}]
            (let [e (try (data-testing.test-util/run-as-admin! :transform transform transform-test)
                         (catch ExceptionInfo e e))]
              (is (= ::data-testing.errors/unparseable-source (:error-type (ex-data e))))
              (testing "and the refusal reads as the parser's own diagnostic, less its internals"
                (is (= (str "The SQL of the query under test could not be parsed for test input validation: "
                            "ParseError: Expected table name but got 'WHERE'. Line 1, Col: 19.\n"
                            "  SELECT * FROM WHERE (\n"
                            "                ^^^^^")
                       (ex-message e)))))))))))

(deftest run-transform-test-table-qualified-columns-test
  (testing "column qualifiers naming a replaced table are rewritten along with the table, so the transform reads the input"
    (mt/test-drivers (drivers-resolving-bare-tables)
      (let [mp                            (mt/metadata-provider)
            {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))]
        (mt/with-temp [:model/Transform transform
                       {:source {:type  :query
                                 :query (lib/native-query mp (str "SELECT " table ".id, " table ".name FROM " table))}
                        :target {:type "table" :schema schema :name "people_qualified" :database (mt/id)}}
                       :model/TransformTest transform-test
                       {:transform_id (:id transform)
                        :inputs       [{:table (data-testing.test-util/table-ref :people) :format :sql
                                        :sql "SELECT 1 AS id, 'x' AS name"}]
                        :expectations [{:type :empty :name "only the input row"
                                        :sql (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_qualified") " WHERE id <> 1")}]}]
          (is (=? {:status :passed}
                  (data-testing.test-util/run-as-admin! :transform transform transform-test))))))))

(deftest transform-with-a-repeated-column-name-is-refused-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (let [mp                            (mt/metadata-provider)
          {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))]
      (mt/with-temp [:model/Transform transform
                     {:source {:type  :query
                               :query (lib/native-query mp (str "SELECT id, id FROM " (data-testing.test-util/qualified schema table)))}
                      :target {:type "table" :schema schema :name "people_summary" :database (mt/id)}}]
        (testing "a transform whose output repeats a column name is refused before its output table is created"
          (let [e (try (run-test! schema table transform one-row
                                  [{:type :empty :name "none" :sql (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_summary"))}])
                       nil
                       (catch ExceptionInfo e e))]
            (is (= ::data-testing.errors/duplicate-output-columns (:error-type (ex-data e))))
            (is (re-find #"(?i)named: id\." (ex-message e)))))))))

(deftest validate-test-blank-target-name-gets-typed-refusal-test
  (testing "a test missing an input is refused missing-inputs whatever the target is named"
    (mt/test-driver :postgres
      (let [mp                            (mt/metadata-provider)
            {schema :schema, table :name} (lib.metadata/table mp (mt/id :people))
            refusal                       (fn [target-name]
                                            (mt/with-temp [:model/Transform transform
                                                           {:name   "t"
                                                            :source {:type  :query
                                                                     :query (lib/native-query mp (str "SELECT id FROM " (data-testing.test-util/qualified schema table)))}
                                                            :target {:type "table" :schema schema :name target-name :database (mt/id)}}]
                                              (try (mt/with-current-user (mt/user->id :crowberto)
                                                     (data-testing.test-util/validate-test!
                                                      :transform
                                                      transform
                                                      {:inputs       []
                                                       :expectations [{:type :empty :name "e" :sql (str "SELECT * FROM " (data-testing.test-util/qualified schema "people_summary"))}]}))
                                                   nil
                                                   (catch ExceptionInfo e
                                                     (select-keys (ex-data e) [:error-type :type])))))]
        (testing "with a named target"
          (is (= {:error-type ::data-testing.errors/missing-inputs}
                 (refusal "people_summary"))))
        (testing "with a blank target name"
          (is (= {:error-type ::data-testing.errors/missing-inputs}
                 (refusal ""))))))))

(deftest case-only-repeats-are-refused-where-column-names-ignore-case-test
  (let [columns [{:name "id" :database_type "INTEGER"} {:name "ID" :database_type "INTEGER"}]
        check   (fn [driver]
                  (try (#'data-testing.runner/check-output-columns! driver columns)
                       nil
                       (catch ExceptionInfo e (:error-type (ex-data e)))))]
    (testing "MySQL and SQL Server compare column names without regard to case"
      (is (= ::data-testing.errors/duplicate-output-columns (check :mysql)))
      (is (= ::data-testing.errors/duplicate-output-columns (check :sqlserver))))
    (testing "Redshift and DuckDB (MotherDuck) do too"
      (is (= ::data-testing.errors/duplicate-output-columns (check :redshift)))
      (is (= ::data-testing.errors/duplicate-output-columns (check :motherduck))))
    (testing "Postgres and H2 keep both names"
      (is (nil? (check :postgres)))
      (is (nil? (check :h2))))))

(deftest ^:parallel every-driver-that-runs-data-tests-states-its-column-name-case-rule-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/testing)
    ;; `methods` rather than `get-method`, which would find the method of a parent such as `:postgres`.
    (is (contains? (methods data-testing.u/column-names-ignore-case?) driver/*driver*)
        (str "Add a `column-names-ignore-case?` method for " driver/*driver* ": data testing compares column names "
             "by it."))))

;;; --------------------------------------------- columns-read ---------------------------------------------

(def ^:private columns-read #'data-testing.runner/columns-read)

(deftest ^:parallel columns-read-test
  (mt/test-driver :h2
    (let [read (fn [sql] (columns-read :h2 (lib-be/application-database-metadata-provider (mt/id)) sql))]
      (testing "every column a one-table query names, in the select list, the filter and the order"
        (is (= #{{:schema "PUBLIC" :name "PEOPLE" :column "ID"}
                 {:schema "PUBLIC" :name "PEOPLE" :column "NAME"}
                 {:schema "PUBLIC" :name "PEOPLE" :column "SOURCE"}}
               (read "SELECT ID, NAME FROM PUBLIC.PEOPLE WHERE SOURCE = 'Google' ORDER BY NAME"))))
      (testing "names as the metadata spells them, however the SQL spells them"
        (is (= #{{:schema "PUBLIC" :name "PEOPLE" :column "ID"}}
               (read "SELECT id FROM people"))))
      (testing "a select-list alias used in ORDER BY is the column it names, not a column of its own"
        (is (= #{{:schema "PUBLIC" :name "ORDERS" :column "TOTAL"}}
               (read "SELECT TOTAL AS T FROM ORDERS ORDER BY T"))))
      (testing "a column of a joined subquery is a column of the table the subquery reads"
        (is (= #{{:schema "PUBLIC" :name "ORDERS" :column "ID"}
                 {:schema "PUBLIC" :name "ORDERS" :column "PRODUCT_ID"}
                 {:schema "PUBLIC" :name "PRODUCTS" :column "ID"}
                 {:schema "PUBLIC" :name "PRODUCTS" :column "CATEGORY"}}
               (read (str "SELECT O.ID FROM ORDERS O LEFT JOIN (SELECT ID, CATEGORY FROM PRODUCTS) P"
                          " ON O.PRODUCT_ID = P.ID WHERE P.CATEGORY = 'Gizmo'")))))
      (testing "an unqualified column of a join is the column of the one table that has it"
        (is (contains? (read "SELECT NAME FROM ORDERS JOIN PEOPLE ON ORDERS.USER_ID = PEOPLE.ID")
                       {:schema "PUBLIC" :name "PEOPLE" :column "NAME"})))
      (testing "an unqualified column that both tables of a join have is left out"
        (is (= #{{:schema "PUBLIC" :name "ORDERS" :column "USER_ID"} {:schema "PUBLIC" :name "PEOPLE" :column "ID"}}
               (read "SELECT CREATED_AT FROM ORDERS JOIN PEOPLE ON ORDERS.USER_ID = PEOPLE.ID"))))
      (testing "a select-list alias of a computed value is not a column; the column it computes from is"
        (is (= #{{:schema "PUBLIC" :name "ORDERS" :column "TOTAL"}}
               (read "SELECT TOTAL * 2 AS DBL FROM ORDERS ORDER BY DBL"))))
      (testing "a column that only a wildcard reads is left out"
        (is (= #{} (read "SELECT * FROM ORDERS"))))
      (testing "SQL in which the parser reports an error, such as a qualifier that names no table, gives nil"
        (is (nil? (read "SELECT X.ID FROM ORDERS")))))))

(deftest ^:parallel columns-read-with-mixed-case-names-test
  (let [mp   (providers.mock/mock-metadata-provider
              {:database {:id 1 :engine :postgres :name "pg" :features #{}}
               :tables   [{:id 10 :db-id 1 :schema "public" :name "events" :active true}]
               :fields   (for [[id field-name] [[100 "id"] [101 "CreatedAt"] [102 "Name"] [103 "name"]]]
                           {:id id :table-id 10 :name field-name :base-type :type/Text :active true})})
        read (fn [sql] (columns-read :postgres mp sql))]
    (testing "a quoted mixed-case column, which the Postgres parser reports lower-cased, is spelled as the table spells it"
      (is (= #{{:schema "public" :name "events" :column "id"} {:schema "public" :name "events" :column "CreatedAt"}}
             (read "SELECT \"t\".\"id\", \"t\".\"CreatedAt\" FROM \"public\".\"events\" \"t\""))))
    (testing "a column that could be either of two whose names differ only in case is left out"
      (is (= #{} (read "SELECT \"Name\" FROM \"public\".\"events\""))))))

(deftest ^:parallel columns-read-leaves-out-columns-a-table-function-could-give-test
  (let [mp   (providers.mock/mock-metadata-provider
              {:database {:id 1 :engine :postgres :name "pg" :features #{}}
               :tables   [{:id 10 :db-id 1 :schema "public" :name "events" :active true}]
               :fields   [{:id 100 :table-id 10 :name "id" :base-type :type/Integer :active true}]})
        read (fn [sql] (columns-read :postgres mp sql))]
    (testing "control: a column of a table alone is read"
      (is (= #{{:schema "public" :name "events" :column "id"}}
             (read "SELECT id FROM \"public\".\"events\""))))
    (testing "a column that a table function in the same FROM could also give is left out"
      (is (= #{} (read "SELECT id FROM \"public\".\"events\", generate_series(1, 2) AS g"))))
    (testing "a column that only a table function gives is left out"
      (is (= #{} (read "SELECT id FROM generate_series(1, 2) AS g"))))))

(defn- execute-on-test-data!
  "Executes `sql` on the Postgres test-data database, outside any data test, and returns its rows."
  [sql]
  (sql-jdbc.execute/do-with-connection-with-options
   :postgres (mt/id) nil
   (fn [^java.sql.Connection conn]
     (next.jdbc/execute! conn [sql]))))

(defn- native-rows
  "The rows of native `sql` run through the query processor on the Database `db-id`."
  [db-id sql]
  (mt/rows (qp/process-query {:database db-id :type :native :native {:query sql}})))

(deftest run-reads-strings-with-standard-conforming-strings-on-test
  (testing "with standard_conforming_strings off on the server, a data test reads input SQL with the setting on"
    (mt/test-driver :postgres
      ;; Postgres 19 refuses a connection that turns standard_conforming_strings off.
      (when (some-> (mt/db) :dbms_version :semantic-version first (< 19))
        (mt/with-temp [:model/Database {db-id :id} {:engine  :postgres
                                                    :details (assoc (:details (mt/db))
                                                                    :additional-options
                                                                    "options=-c%20standard_conforming_strings%3Doff")}]
          (let [sequence-name "data_test_string_setting_probe"
                hidden-call   (str "SELECT 'a\\'' , setval($z$" sequence-name "$z$, 4242) --' AS id")
                last-value    #(-> (execute-on-test-data! (str "SELECT last_value FROM " sequence-name)) first vals first)]
            (execute-on-test-data! (str "CREATE SEQUENCE " sequence-name))
            (try
              (testing "premise: the database's connections read a backslash in a string as an escape"
                (is (= [["off"]] (native-rows db-id "SHOW standard_conforming_strings"))))
              (testing "control: run as a native query on such a connection, the SQL calls setval"
                (native-rows db-id hidden-call)
                (is (= 4242 (last-value)))
                (execute-on-test-data! (str "SELECT setval('" sequence-name "', 7)")))
              (testing "as a data test's input, the same SQL is a string, and setval does not run"
                (mt/with-temp [:model/Card {card-id :id}
                               {:dataset_query (lib/native-query (lib-be/application-database-metadata-provider db-id)
                                                                 "SELECT id FROM public.people")}
                               :model/CardTest card-test
                               {:card_id      card-id
                                :inputs       [{:table {:schema "public" :name "people"} :format :sql :sql hidden-call}]
                                :expectations [{:type :empty :name "none" :sql "SELECT * FROM {{output}} WHERE 1 = 0"}]}]
                  ;; The run needs the read-only default login on this Database too, beside the test database's.
                  (is (= :passed (:status (data-testing.test-util/do-with-writable-connection!
                                           db-id
                                           #(data-testing.test-util/run-as-admin!
                                             :card (t2/select-one :model/Card :id card-id) card-test)))))
                  (is (= 7 (last-value)))))
              (finally
                (execute-on-test-data! (str "DROP SEQUENCE " sequence-name))))))))))

(deftest input-sql-cannot-change-how-the-query-under-test-reads-its-strings-test
  (mt/test-driver :postgres
    ;; With standard_conforming_strings on, `'\'` is a whole string, and so is the rest of the line after `=`, so the
    ;; card reads one table. With it off, `\'` does not end the string, and the card reads the venues table twice.
    (let [venues   (data-testing.test-util/qualified :venues)
          card-sql (str "SELECT id FROM " venues " WHERE '\\' = ' IS NOT NULL UNION ALL SELECT id FROM " venues
                        " AS r -- '")
          outcome  (fn [input-sql]
                     (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/native-query (mt/metadata-provider)
                                                                                                card-sql)}
                                    :model/CardTest card-test
                                    {:card_id      card-id
                                     :inputs       [{:table  (data-testing.test-util/table-ref :venues)
                                                     :format :sql
                                                     :sql    input-sql}]
                                     :expectations [{:type :empty
                                                     :name "only the input's venue"
                                                     :sql  "SELECT * FROM {{output}} WHERE id <> 1"}]}]
                       (data-testing.test-util/refusal-or
                        #(data-testing.test-util/run-as-admin! :card (t2/select-one :model/Card :id card-id) card-test)
                        identity)))
          refused-or-passed? (fn [result]
                               (or (some? (:error-type result)) (= :passed (:status result))))]
      (testing "control: with an input that leaves the setting alone, the card reads the input's venue alone"
        (is (=? {:status :passed} (outcome "SELECT 1 AS id"))))
      (testing "an input that turns the setting off is refused, or the card still reads the input's venue alone"
        (doseq [input-sql ["SELECT 1 AS id; SET standard_conforming_strings = off"
                           "SELECT 1 AS id; SET LOCAL standard_conforming_strings = off"]]
          (testing input-sql
            (let [result (outcome input-sql)]
              (is (refused-or-passed? result) (pr-str result)))))))))

(deftest forms-a-rebuild-would-change-are-accepted-in-the-query-under-test-and-expectations-test
  (testing "a Postgres number that SQLGlot would rebuild with another value is accepted: the SQL runs as written"
    (mt/test-driver :postgres
      (let [input   {:table {:schema "public" :name "people"} :format :sql :sql "SELECT 1 AS id"}
            refusal (fn [card-sql expectation-sql]
                      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/native-query (mt/metadata-provider)
                                                                                                 card-sql)}]
                        (data-testing.test-util/refusal
                         #(mt/with-test-user :crowberto
                            (data-testing.test-util/validate-test!
                             :card (t2/select-one :model/Card :id card-id)
                             {:inputs       [input]
                              :expectations [{:type :empty :name "check" :sql expectation-sql}]})))))]
        (testing "in the query under test"
          (is (nil? (refusal "SELECT 0x1F AS id FROM public.people" "SELECT * FROM {{output}} WHERE 1 = 0"))))
        (testing "in an expectation"
          (is (nil? (refusal "SELECT id FROM public.people" "SELECT * FROM {{output}} WHERE 0x1F::text = '00011111'"))))
        (testing "a number followed by an alias, which SQLGlot cannot parse, is refused as unparseable"
          (is (=? {:error-type ::data-testing.errors/unparseable-source}
                  (refusal "SELECT 0o17 AS id FROM public.people" "SELECT * FROM {{output}} WHERE 1 = 0"))))))))

(deftest h2-databases-do-not-support-data-tests-test
  ;; A data test runs its SQL outside the H2 driver's own checks of native SQL, so the H2 driver must not offer
  ;; `:transforms/testing`.
  (testing "a data test whose subject is on an H2 database is refused as an unsupported driver"
    (mt/test-driver :h2
      (mt/with-temp [:model/Card card {:dataset_query (let [mp (mt/metadata-provider)]
                                                        (lib/query mp (lib.metadata/table mp (mt/id :people))))}]
        (let [definition {:inputs       [(data-testing.test-util/people-rows-input "ID")]
                          :expectations [{:type :empty :name "none" :sql "SELECT * FROM PEOPLE WHERE 1 = 0"}]}
              refusal    (data-testing.test-util/refusal
                          #(mt/with-test-user :crowberto
                             (data-testing.test-util/validate-test! :card card definition))
                          :driver)]
          (is (= {:error-type ::data-testing.errors/unsupported-driver
                  :message    "This database (h2) does not support tests."
                  :driver     :h2}
                 refusal))
          (is (= 422 (data-testing.errors/status-code (:error-type refusal))))))))
  (testing "without a writable connection, the refusal is still the unsupported driver's"
    (mt/test-driver :h2
      (mt/with-temp [:model/Card card {:dataset_query (let [mp (mt/metadata-provider)]
                                                        (lib/query mp (lib.metadata/table mp (mt/id :people))))}]
        (testing "premise: the database has no writable connection"
          (is (nil? (t2/select-one-fn :write_data_details :model/Database :id (mt/id)))))
        (is (=? {:error-type ::data-testing.errors/unsupported-driver}
                (data-testing.test-util/refusal
                 #(mt/with-test-user :crowberto
                    (data-testing.runner/validate-test
                     :card card
                     {:inputs       [(data-testing.test-util/people-rows-input "ID")]
                      :expectations [{:type :empty :name "none" :sql "SELECT * FROM PEOPLE WHERE 1 = 0"}]})))))))))

;;; ------------------------------------------------ What a run tested -----------------------------------------------

(defn- record-revision!
  "Record a Revision of the `model` row `id` as it is now, as a user's edit records one, and return its id."
  [model id]
  (revision/create-revisions! [(revision/revision-row {:id      id
                                                       :entity  model
                                                       :user-id (mt/user->id :crowberto)
                                                       :object  (t2/select-one model :id id)})])
  (:id (revisions/latest-revision (name model) id)))

(deftest run-names-the-revisions-it-tested-of-every-test-type-test
  (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                    {:keys [action-id]} {}]
    ;; Each test sets every definition key that its type has, so that each goes through a Revision's snapshot and back.
    (let [definition {:inputs       [(data-testing.test-util/people-rows-input "id")]
                      :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]
                      :now          #t "2026-10-13T00:00:00Z"}]
      (mt/with-temp [:model/Transform     {transform-id :id} (data-testing.test-util/id-transform :people)
                     :model/Card          {card-id :id}      {:dataset_query (data-testing.test-util/table-query :people)}
                     :model/Segment       {segment-id :id}   (data-testing.test-util/from-google-segment)
                     :model/Measure       {measure-id :id}   (data-testing.test-util/from-google-measure)
                     :model/TransformTest {transform-test :id} (assoc definition :transform_id transform-id)
                     :model/CardTest      {card-test :id}      (assoc definition :card_id card-id)
                     :model/SegmentTest   {segment-test :id}   (assoc definition :segment_id segment-id)
                     :model/MeasureTest   {measure-test :id}   (assoc definition :measure_id measure-id)
                     :model/ActionTest    {action-test :id}    (-> definition
                                                                   (dissoc :now)
                                                                   (assoc :action_id action-id
                                                                          :parameters {"id" 1 "name" "Wood"}))]
        (doseq [[test-type test-id] [[:transform transform-test]
                                     [:card card-test]
                                     [:segment segment-test]
                                     [:measure measure-test]
                                     [:action action-test]]]
          (testing test-type
            (let [{test-model :model :keys [subject subject-model subject-key]} (data-testing.test-type/spec test-type)
                  saved-test       #(t2/select-one test-model :id test-id)
                  tested           #(#'data-testing.runner/tested test-type (subject (saved-test)) (saved-test) {})
                  ;; Actions have no Revisions.
                  subject-revision (when-not (= :action test-type)
                                     (record-revision! subject-model (get (saved-test) subject-key)))
                  test-revision    (record-revision! test-model test-id)]
              (testing "a run names the newest Revisions of its subject and its test, which are what it reads"
                (is (some? test-revision))
                (is (= (some? subject-revision) (not= :action test-type)))
                (is (=? {:subject_revision_id subject-revision :test_revision_id test-revision}
                        (tested))))
              (testing "after an edit of the test made without a Revision, a run names no Revision of the test"
                (let [before (tested)]
                  (t2/update! test-model :id test-id {:expectations [{:type :empty :name "other" :sql "SELECT 2 WHERE 1 = 0"}]})
                  (is (=? {:subject_revision_id     subject-revision
                           :test_revision_id        nil
                           :subject_definition_hash (:subject_definition_hash before)}
                          (tested)))
                  (is (not= (:test_definition_hash before) (:test_definition_hash (tested)))))))))))))

(defn- run-detail [run-id]
  (mt/user-http-request :crowberto :get 200 (str "ee/data-test-run/" run-id)))

(defn- newest-run [test-type test-id]
  (t2/select-one [:model/DataTestRun :id :status :test_definition_hash]
                 :test_type test-type :test_id test-id {:order-by [[:id :desc]]}))

(defn- start-card-run!
  "Run `card-test` over `card` as an admin with a stand-in plan `plan-fn` and a run body that throws, and return the
  status code and error code that the caller would get."
  [card card-test plan-fn]
  (try
    (with-redefs [data-testing.runner/validated-plan plan-fn
                  driver/do-with-test-connection     (fn [& _] (throw (ex-info "stub body" {})))]
      (mt/with-current-user (mt/user->id :crowberto)
        (data-testing.errors/refusing "card-test" #(data-testing.runner/run-test! :card card card-test))))
    (catch Exception e
      {:status (or (:status-code (ex-data e)) 500) :error-code (:error-code (ex-data e))})))

(def ^:private stub-plan
  {:driver :h2 :database {:id 1} :input->table {} :input->query {} :output-table nil :labels {}
   :expectation->query {} :compiled nil :writes? false})

(deftest run-records-the-fixture-rows-it-loaded-when-the-fixture-is-edited-as-it-starts-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Card        {card-id :id}                           {:dataset_query (data-testing.test-util/table-query :people)}
                   :model/TestFixture {fixture-id :id fixture-eid :entity_id} {:name         "abc"
                                                                               :columns      [{:name "id" :cast_type "INTEGER"}]
                                                                               :fixture_rows [{"id" 1}]}
                   :model/CardTest    {test-id :id}                           {:card_id      card-id
                                                                               :created_at   #t "2025-01-01T00:00:00Z"
                                                                               :inputs       [{:table      {:schema "public" :name "people"}
                                                                                               :format     "fixture"
                                                                                               :fixture_id fixture-eid}]
                                                                               :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]}]
      (try
        (let [card      (t2/select-one :model/Card :id card-id)
              card-test (t2/select-one :model/CardTest :id test-id)
              loaded    (atom nil)
              plan      (fn [edit?]
                          ;; as `validated-plan` does: the rows of the fixtures the runner read for the run
                          (fn [_ _ definition _ {:keys [fixtures]}]
                            (reset! loaded (mapv :rows (data-testing.fixture/resolve-inputs (:inputs definition)
                                                                                            (some-> fixtures deref))))
                            (when edit?
                              (t2/update! :model/TestFixture :id fixture-id {:fixture_rows [{"id" 2}]}))
                            stub-plan))
              hash-of   (fn [rows]
                          (:test_definition_hash
                           (data-testing.runner/definition-hashes
                             :card card card-test
                             {fixture-eid (assoc (get (data-testing.fixture/fixtures-by-entity-id [(:inputs card-test)]) fixture-eid)
                                                 :rows rows)})))]
          (testing "no edit as the run starts: the hash is of the rows the run loaded, and the test is unchanged"
            (start-card-run! card card-test (plan false))
            (let [{run-id :id stored :test_definition_hash} (newest-run :card test-id)]
              (is (= [[{"id" 1}]] @loaded))
              (is (= (hash-of [{"id" 1}]) stored))
              (is (false? (:test_changed (run-detail run-id))))))
          (testing "an edit of the fixture after the run loaded it"
            (start-card-run! card card-test (plan true))
            (let [{run-id :id stored :test_definition_hash} (newest-run :card test-id)]
              (testing "premise: the run loaded the rows before the edit"
                (is (= [[{"id" 1}]] @loaded))
                (is (not= (hash-of [{"id" 1}]) (hash-of [{"id" 2}]))))
              (is (= (hash-of [{"id" 1}]) stored))
              (is (true? (:test_changed (run-detail run-id)))))))
        (finally
          (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id))))))

(deftest a-failure-computing-what-a-run-tested-does-not-stop-the-run-from-being-recorded-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (data-testing.test-util/table-query :people)}
                   :model/CardTest {test-id :id} {:card_id      card-id
                                                  :inputs       [(data-testing.test-util/people-rows-input "id")]
                                                  :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]}]
      (try
        (let [card              (t2/select-one :model/Card :id card-id)
              card-test         (t2/select-one :model/CardTest :id test-id)
              privilege-plan    (fn [& _]
                                  (throw (data-testing.errors/ex ::data-testing.errors/privilege-check-failed
                                                                 "the privilege query failed"
                                                                 {:database-id (mt/id)})))
              failing-revisions (fn [& _] (throw (RuntimeException. "the Revision lookup failed")))
              runs!             (fn [] (t2/count :model/DataTestRun :test_type "card" :test_id test-id))
              start!            (fn [plan-fn lookup-fails?]
                                  (let [before (runs!)
                                        resp   (if lookup-fails?
                                                 (mt/with-dynamic-fn-redefs [revisions/latest-revision failing-revisions]
                                                   (start-card-run! card card-test plan-fn))
                                                 (start-card-run! card card-test plan-fn))]
                                    {:response resp :new-runs (- (runs!) before)}))]
          (testing "a run whose Revision lookups work is recorded"
            (is (=? {:response {:status 500} :new-runs 1} (start! (constantly stub-plan) false))))
          (testing "a run whose Revision lookup fails is still recorded"
            (is (=? {:new-runs 1} (start! (constantly stub-plan) true))))
          (testing "a refused privilege check whose Revision lookups work is the typed refusal, recorded as an error run"
            (is (=? {:response {:status 422 :error-code "card-test.privilege-check-failed"} :new-runs 1}
                    (start! privilege-plan false)))
            (is (= :error (:status (newest-run :card test-id)))))
          (testing "a refused privilege check whose Revision lookup fails is still the typed refusal, recorded as an error run"
            (is (=? {:response {:status 422 :error-code "card-test.privilege-check-failed"} :new-runs 1}
                    (start! privilege-plan true)))
            (is (= :error (:status (newest-run :card test-id))))))
        (finally
          (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id))))))

(deftest repointing-a-test-to-another-subject-changes-the-test-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Card     {card-id :id}  {:dataset_query (data-testing.test-util/table-query :people)}
                   :model/Card     {other-id :id} {:dataset_query (data-testing.test-util/table-query :people)}
                   :model/CardTest {test-id :id}  {:card_id      card-id
                                                   :created_at   #t "2026-01-01T10:00:00Z"
                                                   :inputs       [(data-testing.test-util/people-rows-input "id")]
                                                   :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]}]
      (let [saved-test #(t2/select-one :model/CardTest :id test-id)
            hashes     (fn [id]
                         (data-testing.runner/definition-hashes :card (t2/select-one :model/Card :id id) (saved-test) {}))
            tested     (#'data-testing.runner/tested :card (t2/select-one :model/Card :id card-id) (saved-test) {})]
        (mt/with-temp [:model/DataTestRun {run-id :id} (merge {:test_type  :card
                                                               :test_id    test-id
                                                               :status     :failed
                                                               :start_time #t "2026-02-01T10:00:00Z"}
                                                              tested)]
          (testing "a run read right after it was recorded has not changed"
            (is (=? {:subject_changed false :test_changed false} (run-detail run-id))))
          (t2/update! :model/CardTest :id test-id {:card_id other-id})
          (testing "premise: the two cards have the same definition, so only the subject id differs"
            (is (= (:subject_definition_hash (hashes card-id)) (:subject_definition_hash (hashes other-id)))))
          (testing "the test hash changes, and the run detail reports the test as changed"
            (is (not= (:test_definition_hash tested) (:test_definition_hash (hashes other-id))))
            (is (true? (:test_changed (run-detail run-id))))))))))

(defn- check-type!
  "Record a run of the `test-type` test `test-id` as the runner records one, then apply each edit of `edits`
  (`[label f expect-changed?]`) to its subject, in order, and check the run detail after each."
  [test-type test-id edits]
  (let [{test-model :model :keys [subject]} (data-testing.test-type/spec test-type)
        saved-test (t2/select-one test-model :id test-id)
        tested     (#'data-testing.runner/tested test-type (subject saved-test) saved-test
                                                 (data-testing.fixture/fixtures-by-entity-id [(:inputs saved-test)]))]
    (mt/with-temp [:model/DataTestRun {run-id :id} (merge {:test_type  test-type
                                                           :test_id    test-id
                                                           :status     :failed
                                                           :start_time #t "2026-02-01T10:00:00Z"}
                                                          tested)]
      (testing "premise: the run recorded its hashes"
        (is (string? (:subject_definition_hash tested))))
      (testing "a run read right after it was recorded has not changed"
        (is (=? {:subject_changed false :test_changed false} (run-detail run-id))))
      (doseq [[label f expect-changed?] edits]
        (testing label
          (f)
          (is (=? {:subject_changed expect-changed? :test_changed false} (run-detail run-id))))))))

(deftest every-type-flags-an-edit-of-what-its-run-reads-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                      {:keys [action-id]} {}]
      (let [mp         (mt/metadata-provider)
            definition {:inputs       [(data-testing.test-util/people-rows-input "id")]
                        :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]
                        :created_at   #t "2026-01-01T10:00:00Z"}]
        (mt/with-temp [:model/Transform     {transform-id :id}   (data-testing.test-util/id-transform :people)
                       :model/Card          {card-id :id}        {:dataset_query (data-testing.test-util/table-query :people)}
                       :model/Segment       {segment-id :id}     (data-testing.test-util/from-google-segment)
                       :model/Measure       {measure-id :id}     (data-testing.test-util/from-google-measure)
                       :model/TransformTest {transform-test :id} (assoc definition :transform_id transform-id)
                       :model/CardTest      {card-test :id}      (assoc definition :card_id card-id)
                       :model/SegmentTest   {segment-test :id}   (assoc definition :segment_id segment-id)
                       :model/MeasureTest   {measure-test :id}   (assoc definition :measure_id measure-id)
                       :model/ActionTest    {action-test :id}    (assoc definition :action_id action-id
                                                                        :parameters {"id" 1 "name" "Wood"})]
          (testing :transform
            (check-type! :transform transform-test
                         [["a rename changes nothing a run reads"
                           #(t2/update! :model/Transform :id transform-id {:name "Renamed"}) false]
                          ["an edit of the target changes the subject"
                           #(t2/update! :model/Transform :id transform-id
                                        {:target (assoc (:target (t2/select-one :model/Transform :id transform-id))
                                                        :name "other_target")}) true]]))
          (testing :card
            (check-type! :card card-test
                         [["a rename changes nothing a run reads"
                           #(t2/update! :model/Card :id card-id {:name "Renamed"}) false]
                          ["an edit of the query changes the subject"
                           #(t2/update! :model/Card :id card-id {:dataset_query (data-testing.test-util/table-query :venues)}) true]]))
          (testing :segment
            (check-type! :segment segment-test
                         [["a rename changes nothing a run reads"
                           #(t2/update! :model/Segment :id segment-id {:name "Renamed"}) false]
                          ["an edit of the definition changes the subject"
                           #(t2/update! :model/Segment :id segment-id
                                        {:definition (:definition (data-testing.test-util/segment-on (mt/id :people) "x"))}) true]]))
          (testing :measure
            (check-type! :measure measure-test
                         [["a rename changes nothing a run reads"
                           #(t2/update! :model/Measure :id measure-id {:name "Renamed"}) false]
                          ["an edit of the definition changes the subject"
                           #(t2/update! :model/Measure :id measure-id
                                        {:definition (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                                                         (lib/aggregate (lib/count)))}) true]]))
          (testing :action
            (check-type! :action action-test
                         [["a rename changes nothing a run reads"
                           #(t2/update! :model/Action :id action-id {:name "Renamed"}) false]
                          ["an edit of the parameters changes the subject"
                           #(t2/update! :model/Action :id action-id
                                        {:parameters [{:id "other" :slug "other" :type :string/=}]}) true]])))))))

(deftest run-names-a-revision-whose-snapshot-lacks-a-key-the-test-holds-as-nil-test
  (testing "a Revision whose snapshot has no key that the test holds as nil is still what the run read"
    (mt/with-temp [:model/Transform     {transform-id :id} (data-testing.test-util/id-transform :people)
                   :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                            :now          nil
                                                            :inputs       []
                                                            :expectations [{:type :empty :name "none" :sql "SELECT 1"}]}]
      (let [saved-test  (t2/select-one :model/TransformTest :id test-id)
            revision-id (:id (t2/insert-returning-instance!
                              :model/Revision
                              {:model       "TransformTest"
                               :model_id    test-id
                               :user_id     (mt/user->id :crowberto)
                               :object      (dissoc (revisions/snapshot :model/TransformTest saved-test) :now)
                               :is_creation true}))]
        (testing "premise: the test holds `now` as nil, and the stored snapshot has no `now`"
          (is (=? {:now nil} saved-test))
          (is (not (contains? (t2/select-one-fn :object :model/Revision :id revision-id) :now))))
        (is (= revision-id
               (:test_revision_id (#'data-testing.runner/tested :transform
                                                                (t2/select-one :model/Transform :id transform-id)
                                                                saved-test
                                                                {}))))))))

(deftest a-legacy-transform-source-with-an-aggregation-ref-hashes-the-same-on-every-read-test
  (testing "a transform source stored in legacy MBQL, whose order-by refers to its aggregation, reads anew each time
            and still compares the same"
    (mt/with-temp [:model/Transform {transform-id :id} (data-testing.test-util/id-transform :venues)]
      (t2/update! (t2/table-name :model/Transform) {:id transform-id}
                  {:source (json/encode {:type  "query"
                                         :query {:database (mt/id)
                                                 :type     "query"
                                                 :query    {:source-table (mt/id :venues)
                                                            :aggregation  [[:count]]
                                                            :breakout     [[:field (mt/id :venues :price) nil]]
                                                            :order-by     [[:desc [:aggregation 0]]]}}})})
      (let [read-source #(:source (t2/select-one :model/Transform :id transform-id))
            [one two]   [(read-source) (read-source)]]
        (testing "premise: two reads differ in their uuids"
          (is (not= one two)))
        (is (= (revisions/comparable-definition one) (revisions/comparable-definition two)))))))

(deftest queries-sorted-by-different-aggregations-do-not-compare-as-equal-test
  (let [mp        (mt/metadata-provider)
        query     (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/aggregate (lib/count))
                      (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :venues :price)))))
        sorted-by (fn [index] (lib/order-by query (lib/aggregation-ref query index)))]
    (testing "control: one query, sorted twice by the same aggregation, compares as equal"
      (is (= (revisions/comparable-definition (sorted-by 0)) (revisions/comparable-definition (sorted-by 0)))))
    (is (not= (revisions/comparable-definition (sorted-by 0)) (revisions/comparable-definition (sorted-by 1))))))
