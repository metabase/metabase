(ns metabase.metrics.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.metrics.db :as metrics.db]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest partitioned-reads-match-whole-reads-test
  (let [metric {:type :metric, :dataset_query (metrics.tu/count-metric-query :orders)}]
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Card       {a :id}             metric
                   :model/Card       {b :id}             metric
                   :model/Card       {c :id}             (assoc metric :collection_id collection-id)
                   :model/Card       {d :id}             (assoc metric :type :question)]
      (metrics.tu/store-unedited-default-list! a)
      (metrics.tu/store-unedited-default-list! c)
      (let [ids   [a b c d]
            reads {:metric-cards       #(into #{} (map :id) (metrics.db/metric-cards-by-ids ids))
                   :curated-dimensions #(metrics.db/curated-dimensions-by-card-id ids)
                   :locked-dimensions  #(t2/with-transaction [_conn]
                                          (metrics.db/locked-curated-dimensions-by-card-id ids))
                   :collection-ids     #(metrics.db/collection-ids-by-card-id ids)}]
        (testing "premise: the reads of metrics and of lists leave out a Card, so that a partition can come back empty"
          (is (= #{a b c} ((:metric-cards reads))))
          (is (= #{a c} (set (keys ((:curated-dimensions reads)))))))
        (testing "premise: the read of Collection ids has a Card in the root Collection and one in a Collection"
          (is (= {a nil, b nil, c collection-id, d nil} ((:collection-ids reads)))))
        (doseq [[read-name read-fn] reads]
          (testing read-name
            (let [whole (read-fn)]
              (is (seq whole))
              (is (= whole (mt/with-partition-size 2
                             (read-fn)))))))))))
