(ns ^:mb/driver-tests metabase.driver.sql.query-processor-drivers-test
  "The tests from [[metabase.driver.sql.query-processor-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.sql.query-processor-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.sql.query-processor-drivers-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test]
   [metabase.driver.sql.query-processor.deprecated]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.data.env :as tx.env]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest day-of-week-inline-numbers-test
  (testing "Numbers should be returned inline, even when targeting Honey SQL 2."
    (mt/test-drivers (filter #(isa? driver/hierarchy (driver/the-driver %) :sql)
                             (tx.env/test-drivers))
      (mt/with-metadata-provider (mt/id)
        (doseq [day [:sunday
                     :monday
                     :tuesday
                     :wednesday
                     :thursday
                     :friday
                     :saturday]]
          (mt/with-temporary-setting-values [start-of-week day]
            (let [sql-args (-> (sql.qp/format-honeysql driver/*driver* (sql.qp/date driver/*driver* :day-of-week :x))
                               vec
                               (update 0 #(str/split-lines (driver/prettify-native-form driver/*driver* %))))]
              (testing "this query should not have any parameters"
                (is (mr/validate [:cat [:sequential :string]] sql-args))))))))))

(deftest ^:parallel uuid-value-honeysql-test
  (testing "->honeysql for [:value <UUID> {:base_type :type/UUID}] handles UUID instances without throwing (#73758)"
    (doseq [driver (mt/normal-drivers-with-feature :uuid-type)]
      (testing driver
        (let [uuid #uuid "4f01dcfd-13f7-430c-8e6f-e505c0851027"]
          (is (= uuid
                 (sql.qp/->honeysql driver
                                    [:value {:base_type :type/UUID :effective_type :type/UUID} uuid]))))))))

(deftest ^:parallel order-by-aggregate-custom-expression-test
  (mt/test-drivers (mt/normal-driver-select)
    (let [mp (mt/metadata-provider)
          orders-table (lib.metadata/table mp (mt/id :orders))
          id-field (lib.metadata/field mp (mt/id :orders :id))
          created-at (lib.metadata/field mp (mt/id :orders :created_at))
          query (-> (lib/query mp orders-table)
                    (lib/aggregate (lib.options/update-options
                                    (lib/distinct id-field)
                                    assoc :name "a b"))
                    (lib/breakout (lib/with-temporal-bucket created-at :month))
                    (as-> $query
                          (lib/order-by $query
                                        (m/find-first (comp #{"a b"} :name)
                                                      (lib/orderable-columns $query))))
                    (lib/limit 3))]
      (is (= [1 19 37]
             (->> (qp/process-query query)
                  (mt/formatted-rows [identity int])
                  (map second)))))))
