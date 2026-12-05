(ns ^:mb/driver-tests metabase-enterprise.data-testing.measure-runner-test
  "Runs of saved measure tests."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- orders-field
  "The metadata of the field `orders`.`field-key`."
  [field-key]
  (lib.metadata/field (mt/metadata-provider) (mt/id :orders field-key)))

(defn- orders-rows
  "An input standing in for the orders table, declaring only its id and total columns, with `rows` of `[id total]`."
  [rows]
  (let [[int-type] (data-testing.test-util/cast-types)
        id         (:name (orders-field :id))
        total      (:name (orders-field :total))]
    {:table   (data-testing.test-util/table-ref :orders)
     :format  :rows
     :columns [{:name id :cast_type int-type} {:name total :cast_type int-type}]
     :rows    (mapv (fn [[i t]] {id i total t}) rows)}))

(def ^:private two-orders
  [[1 10] [2 100]])

(defn- measure
  "Measure attributes for `aggregation` over the orders table."
  [aggregation]
  (let [mp (mt/metadata-provider)]
    (data-testing.test-util/saveable-measure
     {:name       "Revenue"
      :definition (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :orders))) aggregation)})))

(defn- run-measure-test!
  "Save a Measure with the attributes `measure` and a MeasureTest of it with `inputs` and `expectations`, and run the
  test, started by crowberto."
  [measure inputs expectations]
  (mt/with-temp [:model/Measure     {measure-id :id} measure
                 :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                      :inputs       inputs
                                                      :expectations expectations}]
    (data-testing.test-util/run-as-admin! :measure
                                          (t2/select-one :model/Measure :id measure-id)
                                          (t2/select-one :model/MeasureTest :id test-id))))

(deftest measure-expectations-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (let [[int-type] (data-testing.test-util/cast-types)
          result     (run-measure-test!
                      (measure (lib/sum (orders-field :total)))
                      [(orders-rows two-orders)]
                      [{:type :equals :name "the sum, as SQL" :format :sql :sql "SELECT 110 AS result"}
                       {:type :equals :name "the sum, as rows" :format :rows
                        :columns [{:name "result" :cast_type int-type}]
                        :rows    [{"result" 110}]}
                       {:type :equals :name "equals fails" :format :sql :sql "SELECT 10 AS result"}
                       {:type :empty :name "never negative" :sql "SELECT * FROM {{output}} WHERE result < 0"}
                       {:type :empty :name "empty fails" :sql "SELECT * FROM {{output}}"}])]
      (testing "the output is one row, with the measure's value over the input rows in a column named result"
        (is (= {"the sum, as SQL"  :passed
                "the sum, as rows" :passed
                "equals fails"     :failed
                "never negative"   :passed
                "empty fails"      :failed}
               (data-testing.test-util/outcomes result)))
        (is (= :failed (:status result)))))))

(deftest measure-condition-and-aggregation-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (testing "the condition of a measure's conditional aggregation applies to the input rows"
      (is (= {"one large order" :passed}
             (data-testing.test-util/outcomes (run-measure-test! (measure (lib/count-where (lib/> (orders-field :total) 50)))
                                                                 [(orders-rows two-orders)]
                                                                 [{:type :equals :name "one large order" :format :sql
                                                                   :sql  "SELECT 1 AS result"}])))))
    (testing "a measure that is a custom expression still names its column result"
      (is (= {"twice the sum" :passed}
             (data-testing.test-util/outcomes (run-measure-test! (measure (lib/* (lib/sum (orders-field :total)) 2))
                                                                 [(orders-rows two-orders)]
                                                                 [{:type :equals :name "twice the sum" :format :sql
                                                                   :sql  "SELECT 220 AS result"}])))))
    (testing "an expectation naming the column as the query would, sum, is an error that names the output's column"
      (let [[{:keys [status error]}] (:expectations (run-measure-test! (measure (lib/sum (orders-field :total)))
                                                                       [(orders-rows two-orders)]
                                                                       [{:type :equals :name "named sum" :format :sql
                                                                         :sql  "SELECT 110 AS sum"}]))]
        (is (= :error status))
        (is (re-find #"(?i)It has: result" (str (:message error))) (pr-str error))))))

(deftest measure-guards-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (testing "a measure test without an input for the measure's table is refused, naming it"
      (let [{:keys [error-type message]} (data-testing.test-util/refusal
                                          #(run-measure-test! (measure (lib/count))
                                                              []
                                                              [{:type :empty :name "e" :sql "SELECT * FROM {{output}}"}]))]
        (is (= ::data-testing.errors/missing-inputs error-type))
        (is (re-find (re-pattern (str "(?i)" (:name (data-testing.test-util/table-ref :orders)))) message))))))

(deftest measure-run-is-persisted-test
  (mt/test-drivers (data-testing.test-util/data-test-drivers)
    (mt/with-temp [:model/Measure     {measure-id :id} (measure (lib/count))
                   :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                        :inputs       [(orders-rows two-orders)]
                                                        :expectations [{:type :equals :name "two orders" :format :sql
                                                                        :sql  "SELECT 2 AS result"}]}]
      (is (= :passed (:status (data-testing.test-util/run-as-admin! :measure
                                                                    (t2/select-one :model/Measure :id measure-id)
                                                                    (t2/select-one :model/MeasureTest :id test-id)))))
      (testing "the run is recorded under the test as a measure test run, with its outcome"
        (is (=? [{:test_type    :measure
                  :status       :passed
                  :initiated_by (mt/user->id :crowberto)
                  :end_time     some?}]
                (t2/select :model/DataTestRun :test_type "measure" :test_id test-id)))))))
