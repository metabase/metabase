(ns metabase.lib.notebook-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.notebook :as notebook]))

(deftest ^:parallel hidden-clauses-test
  (let [table   {:lib/type :mbql.stage/mbql, :source-table 1}
        summary (assoc table :aggregation [[:count {}]])
        join    (fn [source] {:stages [source], :fields :all})
        issues  (fn [& stages]
                  (mapv (juxt :path :reason) (notebook/hidden-clauses {:stages stages})))]
    (testing "The notebook shows the joined source and outer join fields, but hides operations inside the source"
      (is (= [[[:stages 0 :joins 2 :stages 0 :aggregation] :join-source]]
             (issues (assoc table :joins [(join table) (join {:source-card 42}) (join summary)])))))
    (testing "A second join stage can hide logic even if the first stage is just a source"
      (is (= [[[:stages 0 :joins 0 :stages 1 :limit] :join-source]]
             (issues (assoc table :joins [{:stages [table {:limit 3}]}])))))
    (testing "The notebook drops empty stages before deciding which steps it can show"
      (let [filtered {:filters [[:> {} [:field {} "count"] 1]]}]
        (is (= [[[:stages 2 :filters] :after-ungrouped-summary]]
               (issues summary {:lib/type :mbql.stage/mbql} filtered)))
        (is (empty? (issues (assoc summary :breakout [[:field {} 2]]) filtered)))))
    (testing "Sorting or limiting a grouped result has notebook controls"
      (is (= [[[:stages 0 :limit] :ungrouped-summary]]
             (issues (assoc summary :limit 1))))
      (is (empty? (issues (assoc summary :breakout [[:field {} 2]], :limit 1)))))))
