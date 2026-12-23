(ns metabase.lib.notebook-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.core :as lib]
   [metabase.lib.notebook :as notebook]
   [metabase.lib.test-metadata :as meta]))

;;; Hand-built stages isolate the notebook rules for shapes such as inline join sources and empty stages.
;;; The production notebook tool supplies a resolved query.

(def ^:private table {:lib/type :mbql.stage/mbql, :source-table 1})
(def ^:private summary (assoc table :aggregation [[:count {}]]))
(def ^:private breakout [[:field {} 2]])

(defn- query [& stages]
  {:lib/type :mbql/query, :stages (vec stages)})

(defn- diagnostics [& stages]
  (notebook/hidden-clauses (apply query stages)))

(deftest ^:parallel join-source-test
  (let [join (fn [& stages] {:stages (vec stages), :fields :all})]
    (testing "Only operations inside the join source are hidden"
      (is (= [{:path [:stages 0 :joins 2 :stages 0 :aggregation], :reason :join-source}]
             (diagnostics (assoc table :joins [(join table) (join {:source-card 42}) (join summary)])))))
    (testing "Operations in later stages of a join source are also hidden"
      (is (= [{:path [:stages 0 :joins 0 :stages 1 :limit], :reason :join-source}]
             (diagnostics (assoc table :joins [(join table {:limit 3})])))))))

(deftest ^:parallel nested-join-source-test
  (let [inner (assoc table :joins [{:stages [(assoc summary :limit 3)]}])
        outer (assoc table :joins [{:stages [inner]}])]
    (is (= [{:path [:stages 0 :joins 0 :stages 0 :joins],                          :reason :join-source}
            {:path [:stages 0 :joins 0 :stages 0 :joins 0 :stages 0 :aggregation], :reason :join-source}
            {:path [:stages 0 :joins 0 :stages 0 :joins 0 :stages 0 :limit],       :reason :join-source}]
           (diagnostics outer)))))

(deftest ^:parallel later-stage-fields-test
  (let [projection {:fields [[:field {} 2]]}]
    (is (empty? (diagnostics (merge table projection))))
    (is (= [{:path [:stages 1 :fields], :reason :later-stage-fields}]
           (diagnostics table projection)))))

(deftest ^:parallel first-stage-join-fields-test
  (let [join  {:alias "People", :stages [table]}
        field [:field {:source-field 3, :join-alias "People"} 4]
        stage (assoc table :fields [[:field {} 2]
                                    [:field {:source-field 3, :source-field-join-alias "Accounts"} 4]
                                    field])]
    (testing "An explicit join field in the stage's fields is hidden, whatever the join selects"
      (doseq [fields [:none :all [[:field {:join-alias "People"} 4]]]]
        (is (= [{:path [:stages 0 :fields 1], :reason :implicit-join-field}
                {:path [:stages 0 :fields 2], :reason :explicit-join-field}]
               (diagnostics (assoc stage :joins [(assoc join :fields fields)]))))))
    (testing "A join that selects its own fields, with none in the stage's fields, is editable"
      (doseq [fields [:all [[:field {:join-alias "People"} 4]]]]
        (is (= []
               (diagnostics (assoc table :joins [(assoc join :fields fields)]))))))))

(deftest ^:parallel first-stage-transformed-join-fields-test
  (let [join  {:alias "People", :stages [table]}
        field [:field {:join-alias "People", :temporal-unit :default} 4]]
    (doseq [[label option] [["Temporal bucketing" {:temporal-unit :month}]
                            ["Binning" {:binning {:strategy :num-bins, :num-bins 10}}]]]
      (testing label
        (let [projected (update field 1 merge option)
              stage     (assoc table :fields [projected])]
          (doseq [fields [:all [field]]]
            (is (= [{:path [:stages 0 :fields 0], :reason :explicit-join-field}]
                   (diagnostics (assoc stage :joins [(assoc join :fields fields)])))))
          (let [transformed-join (assoc join :fields [projected])]
            (is (= [{:path [:stages 0 :fields 0],          :reason :explicit-join-field}
                    {:path [:stages 0 :joins 0 :fields 0], :reason :explicit-join-field}]
                   (diagnostics (assoc stage :joins [transformed-join]))))
            (is (= [{:path [:stages 0 :joins 0 :fields 0], :reason :explicit-join-field}]
                   (diagnostics (assoc table :joins [transformed-join]))))))))))

(deftest ^:parallel after-ungrouped-summary-test
  (let [filtered    {:filters [[:> {} [:field {} "count"] 1]]}
        empty-stage {:lib/type :mbql.stage/mbql}]
    (testing "Consecutive empty stages preserve the restriction and the original stage index"
      (let [subject (query summary empty-stage empty-stage filtered)]
        (is (= [{:path [:stages 3 :filters], :reason :after-ungrouped-summary}]
               (notebook/hidden-clauses subject)))
        (is (= :after-ungrouped-summary (notebook/step-restriction subject -1 :filters)))))
    (testing "A breakout after an ungrouped summary is hidden"
      (is (= [{:path [:stages 1 :breakout], :reason :after-ungrouped-summary}]
             (diagnostics summary {:breakout [[:field {} "count"]]}))))
    (testing "A nearer nonempty stage ends the restriction even when an empty stage follows it"
      (let [subject (query summary {:limit 2} empty-stage filtered)]
        (is (= [] (notebook/hidden-clauses subject)))
        (is (nil? (notebook/step-restriction subject -1 :filters)))))
    (testing "A grouped summary allows filtering in the next stage"
      (is (empty? (diagnostics (assoc summary :breakout breakout) filtered))))))

(deftest ^:parallel ungrouped-summary-test
  (let [agg-id  (str (random-uuid))
        stage   (assoc table :aggregation [[:count {:lib/uuid agg-id}]])
        clauses {:order-by [[:asc {} [:aggregation {} agg-id]]], :limit 1}]
    (is (= [{:path [:stages 0 :limit],    :reason :ungrouped-summary, :rewrite :remove-clause}
            {:path [:stages 0 :order-by], :reason :ungrouped-summary, :rewrite :remove-clause}]
           (diagnostics (merge stage clauses))))
    (testing "An existing zero limit remains visible on a summary"
      (is (= [{:path [:stages 0 :order-by], :reason :ungrouped-summary, :rewrite :remove-clause}]
             (diagnostics (merge stage clauses {:limit 0})))))
    (is (empty? (diagnostics (merge stage clauses {:breakout breakout}))))))

(deftest ^:parallel keep-window-and-saved-aggregation-sort-and-limit-test
  (let [created-at (meta/field-metadata :orders :created-at)
        total      (meta/field-metadata :orders :total)
        offset     (lib/offset total -1)
        base-query (lib/query meta/metadata-provider (meta/table-metadata :orders))]
    (doseq [[description aggregation] [["Offset" offset]
                                       ["Offset in an arithmetic expression" (lib/+ offset 1)]
                                       ["Saved metric" [:metric {:lib/uuid (str (random-uuid))} 100]]
                                       ["Saved measure" [:measure {:lib/uuid (str (random-uuid))} 100]]]]
      (testing description
        (is (= [{:path [:stages 0 :limit], :reason :ungrouped-summary}
                {:path [:stages 0 :order-by], :reason :ungrouped-summary}]
               (-> base-query
                   (lib/aggregate aggregation)
                   (lib/order-by created-at :asc)
                   (lib/limit 2)
                   notebook/hidden-clauses)))))))

(deftest ^:parallel later-stage-summary-fields-rewrite-test
  (is (= [{:path [:stages 1 :fields], :reason :later-stage-fields, :rewrite :remove-clause}]
         (diagnostics table {:aggregation [[:count {}]], :fields [[:field {} 2]]}))))

(deftest ^:parallel remove-redundant-clauses-test
  (let [agg-id (str (random-uuid))
        stage  (assoc table :aggregation [[:count {:lib/uuid agg-id}]])
        sorted {:order-by [[:asc {} [:aggregation {} agg-id]]]}]
    (testing "A sort and a positive limit on one row go, and a limit of 0 stays"
      (is (= (query stage)
             (notebook/remove-redundant-clauses (query (merge stage sorted {:limit 1})))))
      (is (= (query (assoc stage :limit 0))
             (notebook/remove-redundant-clauses (query (merge stage sorted {:limit 0}))))))
    (testing "A column selection in a later stage that summarizes goes"
      (is (= (query table {:aggregation [[:count {}]]})
             (notebook/remove-redundant-clauses (query table {:aggregation [[:count {}]], :fields [[:field {} 2]]})))))
    (testing "Clauses that change the result stay"
      (doseq [q [(query (merge stage sorted {:limit 1, :breakout breakout}))
                 ;; The joined column would bring in an implicit join, which can repeat the counted rows.
                 (query (assoc stage :order-by [[:asc {} [:max {} [:field {:source-field 3} 4]]]]))
                 (query table {:fields [[:field {} 2]]})
                 (query (assoc table :joins [{:strategy :inner-join, :stages [(assoc summary :limit 1)]}]))]]
        (is (= q (notebook/remove-redundant-clauses q)))))))

(deftest ^:parallel keep-join-source-clauses-test
  (doseq [strategy [:inner-join :left-join :right-join :full-join]]
    (testing (str strategy)
      (let [source (assoc summary :breakout breakout :limit 1)
            join   {:strategy strategy, :stages [source]}]
        (is (= (mapv (fn [clause] {:path [:stages 0 :joins 0 :stages 0 clause], :reason :join-source})
                     [:aggregation :breakout :limit])
               (diagnostics (assoc table :joins [join]))))))))

(deftest ^:parallel step-restriction-stage-number-test
  (let [q (query summary {:filters [[:> {} [:field {} "count"] 1]]})]
    (testing "A negative stage number counts from the last stage"
      (is (= [:after-ungrouped-summary :later-stage-fields nil]
             [(notebook/step-restriction q -1 :filters)
              (notebook/step-restriction q -1 :data)
              (notebook/step-restriction q -2 :data)])))
    (testing "A stage that does not exist is an error"
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"Stage -3 does not exist"
                            (notebook/step-restriction q -3 :filters))))))
