(ns ^:mb/driver-tests metabase.query-processor.streaming.csv-drivers-test
  "The tests from [[metabase.query-processor.streaming.csv-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.streaming.csv-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.query-processor.streaming.csv-test :as csv-test]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defmethod driver/database-supports? [::driver/driver ::date-columns-should-be-emitted-without-time]
  [_driver _feature _database]
  true)

;; The following drivers are excluded from this test because their date types are acutally date times
(defmethod driver/database-supports? [:mongo ::date-columns-should-be-emitted-without-time]
  [_driver _feature _database]
  false)

(defmethod driver/database-supports? [:oracle ::date-columns-should-be-emitted-without-time]
  [_driver _feature _database]
  false)

(deftest ^:parallel date-columns-should-be-emitted-without-time
  (mt/test-drivers (mt/normal-drivers-with-feature ::date-columns-should-be-emitted-without-time)
    (is (= [["1" "April 7, 2014"      "5" "12"]
            ["2" "September 18, 2014" "1" "31"]
            ["3" "September 15, 2014" "8" "56"]
            ["4" "March 11, 2014"     "5" "4"]
            ["5" "May 5, 2013"        "3" "49"]]
           (let [result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                              {:query       (mt/mbql-query checkins {:order-by [[:asc $id]], :limit 5})
                                               :format_rows true})]
             (take 5 (csv-test/parse-and-sort-csv result)))))))

(deftest ^:parallel datetime-fields-are-untouched-when-exported
  (mt/test-drivers (mt/normal-drivers)
    (let [result (mt/user-http-request :crowberto :post 200 "dataset/csv"
                                       {:query       (mt/mbql-query users {:order-by [[:asc $id]], :limit 5})
                                        :format_rows true})]
      (is (= [["1" "Plato Yeshua" "April 1, 2014, 8:30 AM"]
              ["2" "Felipinho Asklepios" "December 5, 2014, 3:15 PM"]
              ["3" "Kaneonuskatew Eiran" "November 6, 2014, 4:15 PM"]
              ["4" "Simcha Yan" "January 1, 2014, 8:30 AM"]
              ["5" "Quentin Sören" "October 3, 2014, 5:30 PM"]]
             (csv-test/parse-and-sort-csv result))))))
