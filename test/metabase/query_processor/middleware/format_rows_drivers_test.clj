(ns ^:mb/driver-tests metabase.query-processor.middleware.format-rows-drivers-test
  "The tests from [[metabase.query-processor.middleware.format-rows-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.format-rows-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.middleware.format-rows-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.query-processor.middleware.format-rows-test :as format-rows-test]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defmethod driver/database-supports? [::driver/driver ::format-rows-test]
  [_driver _feature _database]
  true)

;;; DBs to skip the tests below for.
;;;
;;; TIMEZONE FIXME — why are so many databases not running these tests? Most of these should be able to pass with a few
;;; tweaks. Some of them are excluded because they do not have a TIME data type and can't load the `time-test-data`
;;; dataset; but that's not true of ALL of these. Please make sure you add a note as to why a certain database is
;;; explicitly skipped if you skip it -- Cam
(doseq [driver #{:bigquery-cloud-sdk :oracle :mongo :redshift :sparksql :snowflake}]
  (defmethod driver/database-supports? [driver ::format-rows-test]
    [_driver _feature _database]
    false))

(deftest ^:parallel format-rows-without-report-timezone-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/time-type ::format-rows-test)
    (mt/dataset time-test-data
      (testing "without report timezone"
        (is (= (format-rows-test/format-rows-without-report-timezone-test-expected-rows driver/*driver*)
               (mt/rows
                (mt/run-mbql-query users
                  {:order-by [[:asc $id]]
                   :limit    5}))))))))

(deftest format-rows-with-report-timezone-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/time-type ::format-rows-test)
    (mt/dataset time-test-data
      (testing "with report timezone"
        (mt/with-report-timezone-id! "America/Los_Angeles"
          (is (= (format-rows-test/format-rows-with-report-timezone-test-expected-rows driver/*driver*)
                 (mt/rows
                  (mt/run-mbql-query users
                    {:order-by [[:asc $id]]
                     :limit    5})))))))))
