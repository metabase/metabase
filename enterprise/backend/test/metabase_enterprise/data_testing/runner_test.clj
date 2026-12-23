(ns ^:mb/driver-tests metabase-enterprise.data-testing.runner-test
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer :all]
   [malli.core :as mc]
   [medley.core :as m]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.expectations.report :as expectations.report]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.data-testing.util :as data-testing.u]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util.metadata-providers.mock :as providers.mock]
   [metabase.query-processor :as qp]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.sql-tools.settings :as sql-tools.settings]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.connection :as u.connection]
   [metabase.util.malli.registry :as mr]
   [next.jdbc]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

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
                  (is (= :passed (:status (data-testing.test-util/run-as-admin!
                                           :card (t2/select-one :model/Card :id card-id) card-test))))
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
  (testing "an action test on a database with no writable connection gets the unsupported driver's refusal first"
    (mt/test-driver :h2
      (mt/with-premium-features #{:transforms-testing :writable-connection}
        (mt/with-actions-test-data-and-actions-enabled
          (mt/with-actions [_                   {:type          :model
                                                 :dataset_query (data-testing.test-util/table-query :categories)}
                            {:keys [action-id]} {}]
            (testing "premise: the database has no writable connection"
              (is (nil? (t2/select-one-fn :write_data_details :model/Database :id (mt/id)))))
            (is (=? {:error-code "action-test.unsupported-driver"}
                    (mt/user-http-request :crowberto :post 422 "ee/action-test"
                                          {:action_id    action-id
                                           :name         "My test"
                                           :parameters   {"id" 1 "name" "Wood"}
                                           :inputs       [(data-testing.test-util/categories-input)]
                                           :expectations [(data-testing.test-util/categories-named "Wood Shop"
                                                                                                   "Food")]})))))))))

(deftest cancel-stops-a-statement-in-the-database-test
  (testing "a value on the cancel channel stops the statement of a data test, and the next one has no limit"
    (mt/test-drivers (into #{}
                           (filter #(driver.u/supports? % :jdbc/set-query-timeout nil))
                           (data-testing.test-util/data-test-drivers))
      (let [people   (data-testing.test-util/qualified :people)
            ;; Rows by the ten trillions, none of them kept: it needs no disk, and would run for hours.
            endless  (str "SELECT COUNT(*) FROM " people " a CROSS JOIN " people " b CROSS JOIN " people " c"
                          " CROSS JOIN " people " d WHERE a.id + b.id + c.id + d.id < 0")
            canceled (a/promise-chan)
            timer    (u/start-timer)]
        (driver/do-with-test-connection
         driver/*driver* (mt/id)
         (fn [conn]
           (testing "stopped by the channel alone, where the server rejects a statement timeout"
             (mt/with-dynamic-fn-redefs [u.connection/set-query-timeout! (constantly false)]
               (binding [qp.pipeline/*canceled-chan* canceled]
                 (a/go (a/<! (a/timeout 2000)) (a/>! canceled ::stop))
                 (is (thrown? Exception
                              (driver/query-on-connection driver/*driver* conn [endless []] {:max-rows 1})))
                 (is (< 1900 (u/since-ms timer) 60000)))))))
        (driver/do-with-test-connection
         driver/*driver* (mt/id)
         (fn [conn]
           (is (= 1 (count (:rows (driver/query-on-connection
                                   driver/*driver* conn
                                   [(str "SELECT COUNT(*) FROM " people) []] {:max-rows 1})))))))))))
