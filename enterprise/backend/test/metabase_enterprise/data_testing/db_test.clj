(ns metabase-enterprise.data-testing.db-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.test :as mt]))

(deftest ^:synchronized reads-over-partitions-test
  (let [later #(t/plus (t/instant) (t/minutes %))]
    (mt/with-temp [:model/Transform     {tf :id}     {}
                   :model/TransformTest {test1 :id}  {:transform_id tf}
                   :model/TransformTest {test2 :id}  {:transform_id tf}
                   :model/TransformTest {test3 :id}  {:transform_id tf}
                   :model/DataTestRun   _            {:test_id test1 :start_time (later 1)}
                   :model/DataTestRun   _            {:test_id test2 :start_time (later 2)}
                   :model/DataTestRun   _            {:test_id test3 :start_time (later 3)}
                   :model/DataTestRun   _            {:test_id test1 :start_time (later 4)}
                   :model/DataTestRun   _            {:test_id test3 :start_time (later 5)}
                   :model/TestSuite     {suite1 :id} {}
                   :model/TestSuite     {suite2 :id} {}
                   :model/TestSuite     {suite3 :id} {}]
      (let [filters {:test-type :transform :test-ids #{test1 test2 test3}}]
        (testing "a page sorted and limited over partitions"
          (is (= (mapv :id (data-testing.db/test-runs filters 2 1))
                 (mapv :id (mt/with-partition-size 2 (data-testing.db/test-runs filters 2 1)))))
          (is (= 2 (count (mt/with-partition-size 2 (data-testing.db/test-runs filters 2 1))))))
        (testing "a count summed over partitions"
          (is (= 5
                 (data-testing.db/test-run-count filters)
                 (mt/with-partition-size 2 (data-testing.db/test-run-count filters)))))
        (testing "the newest run of each test over partitions"
          (is (= (set (map :id (data-testing.db/latest-test-runs :transform #{test1 test2 test3})))
                 (set (map :id (mt/with-partition-size 2 (data-testing.db/latest-test-runs :transform #{test1 test2 test3})))))))
        (testing "rows locked in id order over partitions"
          (is (= (sort [suite1 suite2 suite3])
                 (mapv :id (data-testing.db/test-suites-for-update [suite3 suite1 suite2]))
                 (mapv :id (mt/with-partition-size 2 (data-testing.db/test-suites-for-update [suite3 suite1 suite2])))))))))
  (mt/with-temp [:model/Collection        {coll :id} {}
                 :model/Measure           {m1 :id}   (data-testing.test-util/from-google-measure)
                 :model/Measure           {m2 :id}   (data-testing.test-util/from-google-measure)
                 :model/Measure           {m3 :id}   (data-testing.test-util/from-google-measure)
                 :model/MeasureTest       {mt1 :id}  {:measure_id m1}
                 :model/MeasureTest       {mt2 :id}  {:measure_id m2}
                 :model/MeasureTest       {mt3 :id}  {:measure_id m3}
                 :model/MeasureTest       {mt4 :id}  {:measure_id m3}
                 ;; Remote sync lists the tests of measures on a table published in a collection.
                 :model/TableUserSettings _          {:table_id (mt/id :people) :is_published true :collection_id coll}]
    (let [same-over-partitions (fn [f]
                                 (let [whole       (sort-by :id (f))
                                       partitioned (sort-by :id (mt/with-partition-size 2 (f)))]
                                   (testing "premise: the read finds every row"
                                     (is (= 3 (count (distinct (map :id whole))))))
                                   (is (= whole partitioned))))]
      (testing "measures by ids over partitions"
        (same-over-partitions #(data-testing.db/measures-by-ids [m3 m1 m2])))
      (testing "the measure tests remote sync lists, with their measures, over partitions"
        (same-over-partitions #(data-testing.db/synced-measure-test-items [mt4 mt1 mt2])))
      (testing "the ids of the tests of measures over partitions"
        (is (= #{mt1 mt2 mt3 mt4}
               (set (data-testing.db/saved-test-ids-of-subjects :model/MeasureTest :measure_id [m3 m1 m2]))
               (set (mt/with-partition-size 2
                      (data-testing.db/saved-test-ids-of-subjects :model/MeasureTest :measure_id [m3 m1 m2])))))))))
