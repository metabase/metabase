(ns ^:mb/driver-tests metabase.warehouse-schema.models.field-values-drivers-test
  "The tests from [[metabase.warehouse-schema.models.field-values-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.field-values.distinct-batch :as distinct-batch]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

;;; ---------------------------------- UNION DISTINCT primitive ----------------------------------

(defn- sql-test-drivers
  "Normal drivers that generate SQL. `run-distinct-batch` builds and runs a SQL query, so it
  only applies to SQL drivers — non-SQL drivers (e.g. Mongo) go through the per-field fallback
  at the sync layer and aren't exercised by these direct-call tests."
  []
  (into #{}
        (filter #(isa? driver/hierarchy % :sql))
        (mt/normal-drivers-with-feature :basic-aggregations)))

(deftest ^:parallel ^:mb/driver-tests run-distinct-batch-integration-test
  (testing "run-distinct-batch returns correct distinct values for each field"
    (mt/test-drivers (sql-test-drivers)
      (mt/dataset test-data
        (let [table   (t2/select-one :model/Table :id (mt/id :people))
              fields  [(t2/select-one :model/Field :id (mt/id :people :state))
                       (t2/select-one :model/Field :id (mt/id :people :source))]
              results (distinct-batch/run-distinct-batch driver/*driver* table fields)]
          (is (map? results) "Returns a map keyed by field-id")
          (is (= (set (map :id fields)) (set (keys results))))
          (testing "people.state distinct values"
            (let [{:keys [values raw-count]} (get results (mt/id :people :state))]
              (is (pos? raw-count))
              (is (every? string? values))
              (is (every? #(= 2 (count %)) values) "US state abbreviations are 2-char")))
          (testing "people.source distinct values"
            (let [{:keys [values]} (get results (mt/id :people :source))]
              (is (seq values))
              (is (every? string? values)))))))))

(deftest ^:parallel ^:mb/driver-tests run-distinct-batch-matches-per-field-test
  (testing "run-distinct-batch returns the same value set per column as the per-field DISTINCT path"
    ;; Cover Text (state), Boolean-shaped low-cardinality (source), and Float (rating). Only fields whose
    ;; distinct count is below the per-column LIMIT — for columns that hit the cap, both paths return a
    ;; valid subset but the warehouse is free to pick *which* 1000, and the subsets may differ across
    ;; paths/engines without either being wrong.
    (mt/test-drivers (sql-test-drivers)
      (mt/dataset test-data
        (let [people-table   (t2/select-one :model/Table :id (mt/id :people))
              products-table (t2/select-one :model/Table :id (mt/id :products))
              text-fields    (mapv #(t2/select-one :model/Field :id (mt/id :people %)) [:state :source])
              float-fields   (mapv #(t2/select-one :model/Field :id (mt/id :products %)) [:rating])
              expected-set   (fn [f] (set (map first (-> (field-values/distinct-values f) :values))))
              per-field-results (into {} (map (fn [f] [(:id f) (expected-set f)])) (concat text-fields float-fields))
              people-results    (distinct-batch/run-distinct-batch driver/*driver* people-table text-fields)
              products-results  (distinct-batch/run-distinct-batch driver/*driver* products-table float-fields)
              union-results     (merge people-results products-results)]
          (doseq [field (concat text-fields float-fields)]
            (testing (format "field %s (%s)" (:name field) (name (:base_type field)))
              (let [expected (get per-field-results (:id field))
                    actual   (set (:values (get union-results (:id field))))]
                (is (= expected actual)
                    (format "UNION distinct values differ from per-field DISTINCT for %s on %s"
                            (:name field) (name driver/*driver*)))))))))))

(deftest ^:parallel ^:mb/driver-tests run-distinct-batch-cross-driver-test
  (testing "run-distinct-batch produces correct results on every supported SQL driver"
    (mt/test-drivers (sql-test-drivers)
      (mt/dataset test-data
        (let [table        (t2/select-one :model/Table :id (mt/id :people))
              state-field  (t2/select-one :model/Field :id (mt/id :people :state))
              source-field (t2/select-one :model/Field :id (mt/id :people :source))
              results      (distinct-batch/run-distinct-batch driver/*driver* table [state-field source-field])]
          (testing "Result map is keyed by field-id with :values / :raw-count entries"
            (is (map? results))
            (is (= #{(:id state-field) (:id source-field)} (set (keys results)))))
          (testing "Returned values are non-empty Clojure values, not raw JDBC objects"
            (let [{:keys [values]} (get results (:id state-field))]
              (is (pos? (count values)))
              (is (every? string? values)
                  (str "state-field values should decode to strings, got: " (pr-str (take 3 values))))))
          (testing "Sources column returns a small distinct set"
            (let [{:keys [values raw-count]} (get results (:id source-field))]
              (is (< raw-count field-values/*distinct-limit*)
                  "source has few enough distinct values to not hit the LIMIT")
              (is (every? string? values)))))))))
