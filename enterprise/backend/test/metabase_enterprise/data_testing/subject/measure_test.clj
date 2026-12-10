(ns metabase-enterprise.data-testing.subject.measure-test
  "The `:measure` subject plan: the database, the compiled SQL and the output names of a measure. Postgres only: data
  tests refuse H2."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.compile :as data-testing.compile]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.subject.measure :as data-testing.subject.measure]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- orders-query
  "An MBQL query of the orders table."
  []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :orders)))))

(defn- orders-total
  "The total column of the orders table."
  []
  (lib.metadata/field (mt/metadata-provider) (mt/id :orders :total)))

(defn- orders-measure
  "Measure attributes for a measure named `measure-name` of `aggregation` over the orders table."
  [measure-name aggregation]
  (data-testing.test-util/measure-on (mt/id :orders) measure-name aggregation))

(defn- selected-columns
  "The column aliases the compiled SQL of `plan` selects."
  [plan]
  (mapv second (re-seq #"AS \"([^\"]+)\"" (get-in plan [:compiled :query]))))

(defn- plan-of
  "The subject plan of the saved Measure `measure-id` for a test with `inputs`."
  [measure-id inputs]
  (data-testing.subject/subject-plan :measure (t2/select-one :model/Measure :id measure-id)
                                     {:inputs inputs :expectations []}))

(deftest measure-plan-test
  (mt/test-driver :postgres
    (mt/with-temp [:model/Measure {measure-id :id} (orders-measure "Revenue" (lib/sum (orders-total)))]
      (let [plan (plan-of measure-id [])]
        (testing "a measure runs on its table's database"
          (is (= (mt/id) (get-in plan [:database :id]))))
        (testing "its compiled SQL reads its table and aggregates it"
          (is (= #{{:schema "public" :name "orders"}}
                 (data-testing.compile/referenced-tables :postgres (get-in plan [:compiled :query]))))
          (is (re-find #"^SELECT SUM\(" (get-in plan [:compiled :query]))))
        (testing "expectation SQL names the output with `{{output}}`, and messages name it by the measure's name"
          (is (= "{{output}}" (:output-token plan)))
          (is (= [{:schema nil :name data-testing.compile/output-name}] (:output-tables plan)))
          (is (= "Revenue" (:output-label plan))))))))

(deftest measure-output-column-is-result-test
  (mt/test-driver :postgres
    (let [total (orders-total)]
      (doseq [[description aggregation] [["a sum, which the query names sum"           (lib/sum total)]
                                         ["a count, which the query names count"       (lib/count)]
                                         ["an unnamed custom expression"                (lib/* (lib/sum total) 2)]
                                         ["an aggregation with a name of its own"       (lib/with-expression-name (lib/sum total) "Revenue")]]]
        (mt/with-temp [:model/Measure {measure-id :id} (orders-measure "M" aggregation)]
          (testing (str description ": the output's one column is `result`")
            (is (= ["result"] (selected-columns (plan-of measure-id []))))))))))

(deftest measure-keeps-the-condition-of-its-aggregation-test
  (mt/test-driver :postgres
    (mt/with-temp [:model/Measure {measure-id :id} (orders-measure "Large orders" (lib/count-where (lib/> (orders-total) 10)))]
      (let [sql (get-in (plan-of measure-id []) [:compiled :query])]
        (testing "the condition of the measure's conditional aggregation stays in the compiled SQL"
          (is (re-find #"\"total\" > 10" sql) sql))))))

(deftest measure-using-a-measure-plan-test
  (mt/test-driver :postgres
    (mt/with-temp [:model/Measure {inner-id :id} (orders-measure "Revenue" (lib/sum (orders-total)))]
      (mt/with-temp [:model/Measure {outer-id :id} (orders-measure "Revenue"
                                                                   (lib/* (lib.metadata/measure (mt/metadata-provider) inner-id) 2))]
        (let [plan (plan-of outer-id [])
              sql  (get-in plan [:compiled :query])]
          (testing "the inner measure is expanded into the compiled SQL"
            (is (re-find #"SUM\(\"public\"\.\"orders\"\.\"total\"\) \* 2" sql) sql))
          (testing "the output's one column is still `result`"
            (is (= ["result"] (selected-columns plan)))))))))

(deftest measure-without-one-aggregation-is-refused-test
  (mt/test-driver :postgres
    (let [query (orders-query)
          total (orders-total)]
      (testing "control: a definition with one aggregation passes"
        (is (nil? (data-testing.test-util/refusal-type #(data-testing.subject.measure/check-testable
                                                         {:definition (lib/aggregate query (lib/count))})))))
      (testing "a definition with no aggregation is refused as uncompilable"
        (is (= ::data-testing.errors/uncompilable-subject
               (data-testing.test-util/refusal-type #(data-testing.subject.measure/check-testable {:definition query})))))
      (testing "a definition with two aggregations is refused as uncompilable"
        (is (= ::data-testing.errors/uncompilable-subject
               (data-testing.test-util/refusal-type #(data-testing.subject.measure/check-testable
                                                      {:definition (-> query (lib/aggregate (lib/count)) (lib/aggregate (lib/sum total)))})))))
      (testing "an empty definition is refused as uncompilable"
        (is (= ::data-testing.errors/uncompilable-subject
               (data-testing.test-util/refusal-type #(data-testing.subject.measure/check-testable {:definition {}})))))
      (testing "no measure passes"
        (is (nil? (data-testing.test-util/refusal-type #(data-testing.subject.measure/check-testable nil))))))))

(deftest measure-whose-definition-cannot-compile-is-refused-test
  (mt/test-driver :postgres
    (mt/with-temp [:model/Measure {measure-id :id} (orders-measure "Missing field" (lib/sum [:field
                                                                                             {:lib/uuid  (str (random-uuid))
                                                                                              :base-type :type/Float}
                                                                                             Integer/MAX_VALUE]))
                   :model/Measure {control-id :id} (orders-measure "Revenue" (lib/sum (orders-total)))]
      (testing "control: a measure whose fields exist compiles"
        (is (nil? (data-testing.test-util/refusal #(plan-of control-id [])))))
      (testing "a measure whose definition names a field that does not exist is refused as uncompilable"
        (let [{:keys [error-type message]} (data-testing.test-util/refusal #(plan-of measure-id []))]
          (is (= ::data-testing.errors/uncompilable-subject error-type))
          (is (re-find #"^The query under test could not be compiled to SQL: " (str message)) message))))))

(deftest saveable-measure-refuses-an-unsaveable-definition-test
  (mt/test-driver :postgres
    (testing "control: a definition of a plain count is accepted"
      (let [measure {:name "Count" :table_id (mt/id :orders) :definition (lib/aggregate (orders-query) (lib/count))}]
        (is (= measure (data-testing.test-util/saveable-measure measure)))))
    (testing "a definition with a filter is refused, as no user could save it"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No user could save this Measure definition"
                            (data-testing.test-util/saveable-measure
                             {:name       "Filtered"
                              :table_id   (mt/id :orders)
                              :definition (-> (orders-query)
                                              (lib/filter (lib/> (orders-total) 0))
                                              (lib/aggregate (lib/count)))}))))))

(deftest measure-on-a-database-without-testing-is-refused-test
  (mt/test-driver :postgres
    (mt/with-temp [:model/Measure {measure-id :id} (orders-measure "Revenue" (lib/count))]
      (let [supports? driver/database-supports?]
        (with-redefs [driver/database-supports? (fn [driver feature database]
                                                  (and (not= :transforms/testing feature)
                                                       (supports? driver feature database)))]
          (testing "a measure on a database whose driver cannot run tests is refused"
            (is (= ::data-testing.errors/unsupported-driver (data-testing.test-util/refusal-type #(plan-of measure-id []))))))))))
