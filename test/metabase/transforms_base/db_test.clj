(ns metabase.transforms-base.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.transforms-base.db :as transforms-base.db]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest ^:synchronized reads-over-partitions-test
  (let [tables (t2/select [:model/Table :id :db_id :schema :name]
                          :id [:in [(mt/id :venues) (mt/id :checkins) (mt/id :users)]])
        refs   (mapv (juxt :db_id :schema :name) tables)
        by-ref (u/index-by (juxt :db_id :schema :name) :id tables)]
    (testing "each table once from partitions of repeated refs"
      (is (= by-ref
             (transforms-base.db/table-ids-by-ref (into refs refs))
             (mt/with-partition-size 2 (transforms-base.db/table-ids-by-ref (into refs refs))))))))

(deftest ^:parallel table-ids-by-ref-statements-test
  (testing "one statement matches at most 100 refs"
    (mt/with-temp [:model/Database {db :id} {}]
      (let [statement-count (fn [n]
                              (t2/with-call-count [call-count]
                                (transforms-base.db/table-ids-by-ref
                                 (mapv #(vector db "public" (str "table_" %)) (range n)))
                                (call-count)))]
        (statement-count 1)
        (is (= (statement-count 2) (statement-count 100)))
        (is (< (statement-count 100) (statement-count 101)))))))
