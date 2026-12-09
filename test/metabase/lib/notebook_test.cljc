(ns metabase.lib.notebook-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.notebook :as notebook]))

(def ^:private table {:lib/type :mbql.stage/mbql, :source-table 1})
(def ^:private summary (assoc table :aggregation [[:count {}]]))
(def ^:private breakout [[:field {} 2]])

(defn- diagnostics [& stages]
  (notebook/hidden-clauses {:stages (vec stages)}))

(deftest ^:parallel join-source-test
  (let [join (fn [& stages] {:stages (vec stages), :fields :all})]
    (testing "Only operations inside the join source are hidden"
      (is (= [{:path [:stages 0 :joins 2 :stages 0 :aggregation], :reason :join-source}]
             (diagnostics (assoc table :joins [(join table) (join {:source-card 42}) (join summary)])))))
    (testing "Operations in later stages of a join source are also hidden"
      (is (= [{:path [:stages 0 :joins 0 :stages 1 :limit], :reason :join-source}]
             (diagnostics (assoc table :joins [(join table {:limit 3})])))))))

(deftest ^:parallel later-stage-fields-test
  (let [projection {:fields [[:field {} 2]]}]
    (is (empty? (diagnostics (merge table projection))))
    (is (= [{:path [:stages 1 :fields], :reason :later-stage-fields}]
           (diagnostics table projection)))))

(deftest ^:parallel after-ungrouped-summary-test
  (let [filtered    {:filters [[:> {} [:field {} "count"] 1]]}
        empty-stage {:lib/type :mbql.stage/mbql}]
    (testing "Empty intervening stages preserve the restriction and the input stage index"
      (is (= [{:path [:stages 2 :filters], :reason :after-ungrouped-summary}]
             (diagnostics summary empty-stage filtered))))
    (testing "A breakout after an ungrouped summary is hidden"
      (is (= [{:path [:stages 1 :breakout], :reason :after-ungrouped-summary}]
             (diagnostics summary {:breakout [[:field {} "count"]]}))))
    (testing "A nonempty intervening stage ends the restriction"
      (is (empty? (diagnostics summary {:limit 2} filtered))))
    (testing "A grouped summary allows filtering in the next stage"
      (is (empty? (diagnostics (assoc summary :breakout breakout) filtered))))))

(deftest ^:parallel ungrouped-summary-test
  (let [agg-id  (str (random-uuid))
        stage   (assoc table :aggregation [[:count {:lib/uuid agg-id}]])
        clauses {:order-by [[:asc {} [:aggregation {} agg-id]]], :limit 1}]
    (is (= [{:path [:stages 0 :limit],    :reason :ungrouped-summary}
            {:path [:stages 0 :order-by], :reason :ungrouped-summary}]
           (diagnostics (merge stage clauses))))
    (is (empty? (diagnostics (merge stage clauses {:breakout breakout}))))))
