(ns ^:mb/driver-tests metabase.driver.sql.source-sequence-test
  "Compiling and running stages whose source is a `:source-sequence`."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]))

(deftest ^:parallel sequence-rows-test
  (mt/test-drivers (mt/normal-drivers-with-feature :row-generators)
    (testing "a sequence has the integers from 0 up to its count, in a column with its name"
      (let [query  (lib/sequence-query (mt/metadata-provider) 5 {:column-name "offset"})
            result (qp/process-query query)]
        (is (= ["offset"] (map :name (mt/cols result))))
        (is (= [0 1 2 3 4] (sort (map first (mt/rows result)))))))
    (testing "the integers are signed, so arithmetic can go below 0"
      (let [query (lib/sequence-query (mt/metadata-provider) 3)
            [n]   (lib/visible-columns query)
            query (lib/expression query "minus_one" (lib/- n 1))]
        (is (= [[0 -1] [1 0] [2 1]]
               (sort (mt/formatted-rows [int int] (qp/process-query query)))))))))

(deftest ^:parallel sequence-joined-to-table-test
  (mt/test-drivers (mt/normal-drivers-with-feature :row-generators)
    (testing "a sequence joined to a table gives a row for each integer, matched or not"
      (let [mp        (mt/metadata-provider)
            seq-query (lib/sequence-query mp 6 {:column-name "price"})
            [price]   (lib/returned-columns seq-query)
            venues    (lib/query mp (lib.metadata/table mp (mt/id :venues)))
            venue-id  (lib.metadata/field mp (mt/id :venues :id))
            query     (-> seq-query
                          (lib/join (-> (lib/join-clause venues [(lib/= price (lib.metadata/field mp (mt/id :venues :price)))]
                                                         :left-join)
                                        (lib/with-join-alias "v")))
                          (as-> q (lib/aggregate q (lib/count (lib/with-join-alias venue-id "v"))))
                          (lib/breakout price))]
        (mt/with-native-query-testing-context query
          ;; test-data venues have prices 1 to 4
          (is (= [[0 0] [1 22] [2 59] [3 13] [4 6] [5 0]]
                 (mt/formatted-rows [int int] (qp/process-query query)))))))))

(deftest ^:parallel sequence-unsupported-test
  (mt/test-drivers (mt/normal-driver-select {:-features [:row-generators]})
    (testing "a driver without :row-generators refuses a sequence before running anything"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"row-generators is not supported"
                            (qp/process-query (lib/sequence-query (mt/metadata-provider) 5)))))))
