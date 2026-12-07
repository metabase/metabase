(ns ^:mb/driver-tests metabase.warehouses.models.database-drivers-test
  "The tests from [[metabase.warehouses.models.database-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.util :as driver.u]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouses.models.database :as database]
   [metabase.warehouses.models.database-test]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :plugins :test-drivers))

(deftest check-health!-test
  (mt/test-drivers (mt/normal-drivers)
    (let [original-select (mt/original-fn #'t2/select)]
      (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))
                                  ;; make the startup candidate fetch return only the test DB
                                  t2/select (fn [model & args]
                                              (if (= model :model/Database)
                                                [(mt/db)]
                                                (apply original-select model args)))]
        (binding [driver.settings/*allow-testing-h2-connections* true]
          (testing "status gauge resets"
            (mt/with-prometheus-system! [_ system]
              (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
                (database/check-health!)
                (is (== 1.0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})))
                (database/check-health!)
                (is (== 1.0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})))))))))))

(deftest health-check-database-test
  (mt/test-drivers (mt/normal-drivers)
    (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
      (binding [driver.settings/*allow-testing-h2-connections* true]
        (testing "successes"
          (mt/with-prometheus-system! [_ system]
            (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
              (database/health-check-database! (mt/db))
              (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception"))))
        (testing "skip audit"
          (mt/with-prometheus-system! [_ system]
            (database/health-check-database! (assoc (mt/db) :is_audit true))
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception")))
        (testing "skip sample"
          (mt/with-prometheus-system! [_ system]
            (database/health-check-database! (assoc (mt/db) :is_sample true))
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
            (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception")))
        (testing "failures for timeout"
          (mt/with-prometheus-system! [_ system]
            (mt/with-temporary-setting-values [db-connection-timeout-ms 1]
              (with-redefs [driver/can-connect? (fn [& _args] (Thread/sleep 500) true)]
                (database/health-check-database! (mt/db)))
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
              (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception"))))
        (testing "failures for bad connections"
          (when-let [bad-conn (tx/bad-connection-details driver/*driver*)]
            (mt/with-prometheus-system! [_ system]
              (database/health-check-database! (update (mt/db) :details merge bad-conn))
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
              (is (or (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"}))
                      (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"}))) "unhealthy user-input or exception"))))
        (testing "failures for exception"
          (with-redefs [driver/can-connect? (fn [& _args] (throw (Exception. "boom")))]
            (mt/with-prometheus-system! [_ system]
              (database/health-check-database! (mt/db))
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"})) "healthy")
              (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "user-input" :connection-type "default"})) "unhealthy user-input")
              (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "default"})) "unhealthy exception"))))))))

(deftest health-check-write-connection-test
  (mt/test-drivers (mt/normal-drivers)
    (when config/ee-available?
      (mt/with-premium-features #{:writable-connection}
        (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
          (binding [driver.settings/*allow-testing-h2-connections* true]
            (testing "database with write_data_details checks both connections"
              (mt/with-prometheus-system! [_ system]
                (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
                  (database/health-check-database! (assoc (mt/db) :write_data_details (:details (mt/db))))
                  (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"}))
                      "default connection healthy")
                  (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "write-data"}))
                      "write-data connection healthy"))))
            (testing "database without write_data_details only checks default connection"
              (mt/with-prometheus-system! [_ system]
                (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
                  (database/health-check-database! (mt/db))
                  (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"}))
                      "default connection healthy")
                  (is (== 0 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "write-data"}))
                      "no write-data connection checked"))))
            (testing "write connection failure does not prevent default check"
              (let [call-count (atom 0)]
                (with-redefs [driver/can-connect? (fn [& _args]
                                                    (if (< (swap! call-count inc) 2)
                                                      true
                                                      (throw (Exception. "write connection failed"))))]
                  (mt/with-prometheus-system! [_ system]
                    (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
                      (database/health-check-database! (assoc (mt/db) :write_data_details (:details (mt/db))))
                      (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy true :connection-type "default"}))
                          "default connection healthy")
                      (is (== 1 (mt/metric-value system :metabase-database/status {:driver driver/*driver* :healthy false :reason "exception" :connection-type "write-data"}))
                          "write-data connection failed"))))))))))))

(deftest driver-supports-actions-and-database-enable-actions-test
  (mt/test-drivers #{:sqlite}
    (testing "Updating database-enable-actions to true should fail if the engine doesn't support actions"
      (mt/with-temp [:model/Database database {:engine :sqlite}]
        (is (= false (driver.u/supports? :sqlite :actions database)))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Setting database-enable-actions requires driver feature :actions"
             (t2/update! :model/Database :id (:id database) {:settings {:database-enable-actions true}})))))
    (testing "Updating the engine when database-enable-actions is true should fail if the engine doesn't support actions"
      (mt/with-temp [:model/Database database {:engine :h2 :settings {:database-enable-actions true}}]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Setting database-enable-actions requires driver feature :actions"
             (t2/update! :model/Database :id (:id database) {:engine :sqlite})))))
    (testing "Inserting a database with database-enable-actions should fail if the engine doesn't support actions"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Setting database-enable-actions requires driver feature :actions"
           (t2/insert! :model/Database {:name     "Test Database"
                                        :engine   :sqlite
                                        :details  {}
                                        :settings {:database-enable-actions true}}))))))
