(ns ^:mb/driver-tests metabase-enterprise.data-testing.remapping-drivers-test
  "The tests from [[metabase-enterprise.data-testing.remapping-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sql-tools.macaw.references]
   [metabase.test :as mt]
   [metabase.util :as u]))

;; The Database's synced `default_schema` decides whether a bare table key is registered. Identifier normalization
;; still dispatches on an initialized driver; these tests parse and rewrite SQL only, so no connection is needed.
(use-fixtures :once (fn [f] (driver/the-initialized-driver :h2) (driver/the-initialized-driver :postgres) (f)))

;;; ------------------------------------------- End to end -------------------------------------------

(deftest case-mismatched-run-must-not-report-on-real-data-test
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

(deftest target-table-is-never-created-test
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
