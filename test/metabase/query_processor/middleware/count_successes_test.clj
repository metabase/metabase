(ns metabase.query-processor.middleware.count-successes-test
  (:require
   [clojure.test :refer :all]
   [metabase.query-processor.middleware.count-successes :as count-successes]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.reducible :as qp.reducible]
   [metabase.test :as mt]))

(defn- success-counts!
  "Run a query with `info` through the middleware, with a QP that calls `*reduce*` directly, as the cache does."
  [info]
  (mt/with-prometheus-system! [_ system]
    (let [qp (count-successes/count-successes
              (fn [_query rff]
                (qp.pipeline/*reduce* rff {:cols [{:name "a"}]} [[1] [2]])))]
      (mt/with-driver :h2
        (is (= [[1] [2]]
               (mt/rows (qp {:database 1, :type :query, :query {:source-table 1}, :info info}
                            qp.reducible/default-rff)))))
      (into {}
            (map (fn [is-stats]
                   [is-stats (mt/metric-value system :metabase-query-processor/query
                                              {:driver :h2, :status "success", :is-stats is-stats})]))
            [true false]))))

(deftest count-successes-test
  (testing "the label comes from the query, not from what the results are reduced with"
    (is (= {true 1.0, false 0.0}
           (success-counts! {:context :filter-stats})))
    (is (= {true 0.0, false 1.0}
           (success-counts! {:context :ad-hoc})))
    (is (= {true 0.0, false 1.0}
           (success-counts! nil))))
  (testing "the subqueries of a pivot query are not counted"
    (is (= {true 0.0, false 0.0}
           (success-counts! {:context :ad-hoc, :pivot/subquery? true})))))
