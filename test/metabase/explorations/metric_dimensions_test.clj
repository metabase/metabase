(ns metabase.explorations.metric-dimensions-test
  (:require
   [clojure.test :refer :all]
   [metabase.core.init-test :as init-test]
   [metabase.explorations.metric-dimensions :as explorations.metric-dimensions]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest ^:parallel init-namespace-loads-the-method-test
  (testing "a start of Metabase loads the method, so that what asks every method of the multimethod asks explorations"
    (is (contains? (init-test/ns-requires 'metabase.explorations.init)
                   'metabase.explorations.metric-dimensions))))

(deftest dimension-ids-in-use-test
  (let [in-use (fn [card-ids]
                 (metrics/dimension-ids-in-use ::explorations.metric-dimensions/explorations card-ids))
        metric {:type :metric, :dataset_query (metrics.tu/count-metric-query :orders)}]
    (mt/with-temp [:model/Card              {used-id :id}        metric
                   :model/Card              {other-id :id}       metric
                   :model/Card              {unused-id :id}      metric
                   :model/Exploration       {exploration-id :id} {:name       "Uses dimensions"
                                                                  :creator_id (mt/user->id :crowberto)}
                   :model/ExplorationThread {thread-id :id}      {:exploration_id exploration-id, :position 0}
                   :model/ExplorationBlock  {block-id :id}       {:exploration_thread_id thread-id}
                   :model/ExplorationPage   {page-id :id}        {:exploration_block_id block-id
                                                                  :card_id              used-id
                                                                  :dimension_id         "on a page"
                                                                  :query_type           "default"}
                   :model/ExplorationPage   {other-page-id :id}  {:exploration_block_id block-id
                                                                  :card_id              other-id
                                                                  :dimension_id         "on a page of another metric"
                                                                  :query_type           "default"}
                   :model/ExplorationQuery  _                    {:exploration_thread_id thread-id
                                                                  :card_id               used-id
                                                                  :page_id               page-id
                                                                  :database_id           (mt/id)
                                                                  :dimension_id          "on a query"
                                                                  :status                "done"
                                                                  :position              0}
                   :model/ExplorationQuery  _                    {:exploration_thread_id thread-id
                                                                  :card_id               other-id
                                                                  :page_id               other-page-id
                                                                  :database_id           (mt/id)
                                                                  :dimension_id          "on a query of another metric"
                                                                  :status                "done"
                                                                  :position              1}]
      (testing "the dimensions on the pages and on the queries of the metrics asked for, and of no other metric"
        (is (= #{"on a page" "on a query"}
               (in-use [used-id unused-id])))
        (is (= #{"on a page" "on a query" "on a page of another metric" "on a query of another metric"}
               (in-use [used-id other-id]))))
      (testing "a metric that no exploration uses has none"
        (is (= #{} (in-use [unused-id]))))
      (testing "metrics read with more than one statement give the pages and the queries of each statement"
        ;; The second statement reads only the metric `other-id`.
        (is (= #{"on a page" "on a query" "on a page of another metric" "on a query of another metric"}
               (mt/with-partition-size 2
                 (in-use [used-id unused-id other-id]))))))))
