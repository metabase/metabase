(ns ^:mb/driver-tests metabase-enterprise.data-testing.measure-runner-test
  "Runs of saved measure tests."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.api.common :as api]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- table-ref
  "The `{:schema :name}` of a test-data table, as compiled SQL references it."
  [table-key]
  (let [{:keys [schema name]} (lib.metadata/table (mt/metadata-provider) (mt/id table-key))]
    {:schema schema :name name}))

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
    {:table   (table-ref :orders)
     :format  :rows
     :columns [{:name id :cast_type int-type} {:name total :cast_type int-type}]
     :rows    (mapv (fn [[i t]] {id i total t}) rows)}))

(def ^:private two-orders
  [[1 10] [2 100]])

(defn- measure
  "Measure attributes for `aggregation` over the orders table, after `filters`."
  [aggregation & filters]
  (let [mp     (mt/metadata-provider)
        orders (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
    {:name       "Revenue"
     :definition (lib/aggregate (reduce lib/filter orders filters) aggregation)}))

(defn- run-measure-test!
  "Save a Measure with the attributes `measure` and a MeasureTest of it with `inputs` and `expectations`, and run the
  test, started by crowberto."
  [measure inputs expectations]
  (mt/with-temp [:model/Measure     {measure-id :id} measure
                 :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                      :inputs       inputs
                                                      :expectations expectations}]
    (binding [api/*current-user-id* (mt/user->id :crowberto)]
      (data-testing.runner/run-test! :measure
                                     (t2/select-one :model/Measure :id measure-id)
                                     (t2/select-one :model/MeasureTest :id test-id)))))

(defn- outcomes
  "Each expectation of the run `result` by name: its status."
  [result]
  (into {} (map (juxt :name :status)) (:expectations result)))

(deftest measure-expectations-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/testing)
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
               (outcomes result)))
        (is (= :failed (:status result)))))))

(deftest measure-filter-and-aggregation-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/testing)
    (testing "a measure's filter applies to the input rows"
      (is (= {"one large order" :passed}
             (outcomes (run-measure-test! (measure (lib/count) (lib/> (orders-field :total) 50))
                                          [(orders-rows two-orders)]
                                          [{:type :equals :name "one large order" :format :sql
                                            :sql  "SELECT 1 AS result"}])))))
    (testing "a measure that is a custom expression still names its column result"
      (is (= {"twice the sum" :passed}
             (outcomes (run-measure-test! (measure (lib/* (lib/sum (orders-field :total)) 2))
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
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/testing)
    (testing "a measure test without an input for the measure's table is refused, naming it"
      (let [{:keys [error-type message]} (data-testing.test-util/refusal
                                          #(run-measure-test! (measure (lib/count))
                                                              []
                                                              [{:type :empty :name "e" :sql "SELECT * FROM {{output}}"}]))]
        (is (= ::data-testing.errors/missing-inputs error-type))
        (is (re-find (re-pattern (str "(?i)" (:name (table-ref :orders)))) message))))))

(deftest measure-run-is-persisted-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/testing)
    (mt/with-temp [:model/Measure     {measure-id :id} (measure (lib/count))
                   :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                        :inputs       [(orders-rows two-orders)]
                                                        :expectations [{:type :equals :name "two orders" :format :sql
                                                                        :sql  "SELECT 2 AS result"}]}]
      (binding [api/*current-user-id* (mt/user->id :crowberto)]
        (is (= :passed (:status (data-testing.runner/run-test! :measure
                                                               (t2/select-one :model/Measure :id measure-id)
                                                               (t2/select-one :model/MeasureTest :id test-id))))))
      (testing "the run is recorded under the test as a measure test run, with its outcome"
        (is (=? [{:test_type    :measure
                  :status       :passed
                  :initiated_by (mt/user->id :crowberto)
                  :end_time     some?}]
                (t2/select :model/DataTestRun :test_type "measure" :test_id test-id)))))))
