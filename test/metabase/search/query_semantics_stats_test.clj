(ns metabase.search.query-semantics-stats-test
  "Checks of how the search engines' results relate, and how closely they match the correct results.
  The corpus is hand-picked, so these numbers say nothing about production traffic or ranking quality."
  (:require
   [clojure.test :refer :all]
   [metabase.search.query-semantics :as fixtures]
   [metabase.search.query-semantics-stats :as stats]))

(deftest ^:parallel result-set-relation-test
  ;; Equal sets, containment in either direction, and overlapping sets.
  (are [expected left right] (= expected (stats/relation left right))
    :equal         #{}      #{}
    :equal         #{:A :B} #{:B :A}
    :left-superset #{:A :B} #{:A}
    :left-subset   #{:A}    #{:A :B}
    :incomparable  #{:A :B} #{:B :C}))

(deftest ^:parallel result-groups-test
  ;; Every grouping six engines can form, including distinct groupings with the same number of matching pairs.
  (are [pairs groups hits] (let [results (zipmap stats/engines hits)]
                             (and (= pairs (stats/matching-pair-count results))
                                  (= groups (stats/result-group-sizes results))))
    15 [6]             [#{} #{}   #{}   #{}   #{}   #{}]
    10 [5 1]           [#{} #{}   #{}   #{}   #{}   #{:A}]
    7  [4 2]           [#{} #{}   #{}   #{}   #{:A} #{:A}]
    6  [4 1 1]         [#{} #{}   #{}   #{}   #{:A} #{:B}]
    6  [3 3]           [#{} #{}   #{}   #{:A} #{:A} #{:A}]
    4  [3 2 1]         [#{} #{}   #{}   #{:A} #{:A} #{:B}]
    3  [3 1 1 1]       [#{} #{}   #{}   #{:A} #{:B} #{:C}]
    3  [2 2 2]         [#{} #{}   #{:A} #{:A} #{:B} #{:B}]
    2  [2 2 1 1]       [#{} #{}   #{:A} #{:A} #{:B} #{:C}]
    1  [2 1 1 1 1]     [#{} #{}   #{:A} #{:B} #{:C} #{:D}]
    0  [1 1 1 1 1 1]   [#{} #{:A} #{:B} #{:C} #{:D} #{:E}]))

(deftest ^:parallel conforming-engines-test
  ;; Every engine, selected engines, and no engines return the correct set.
  (are [expected hits] (= expected (stats/conforming-engines #{:A} (zipmap stats/engines hits)))
    stats/engines                         [#{:A} #{:A} #{:A} #{:A}    #{:A} #{:A}]
    [:appdb-h2 :appdb-mysql :semantic-only] [#{}   #{:A} #{:A} #{:A :B} #{:A} #{:A :B}]
    []                                   [#{}   #{:B} #{:B} #{:A :B} #{}   #{:B}]))

(deftest ^:parallel correct-score-test
  ;; Empty sets, missing and extra hits, and disjoint sets.
  (are [expected correct hits] (= expected (stats/score correct hits))
    {:precision 1,   :recall 1,   :f1 1}   #{}      #{}
    {:precision 0,   :recall 0,   :f1 0}   #{:A}    #{}
    {:precision 0,   :recall 0,   :f1 0}   #{}      #{:A}
    {:precision 1,   :recall 1/2, :f1 2/3} #{:A :B} #{:A}
    {:precision 1/2, :recall 1,   :f1 2/3} #{:A}    #{:A :B}
    {:precision 0,   :recall 0,   :f1 0}   #{:A}    #{:B}))

(deftest ^:parallel translation-row-scores-test
  (let [scenario {:id          "case"
                  :query       "typed"
                  :expect      {:in-place       [:A :B]
                                :appdb-h2       [:A]
                                :appdb-mysql    [:B]
                                :appdb-postgres []
                                :semantic       {:vector [:B]}}
                  :comparisons [{:focus        "goal"
                                 :kind         :or
                                 :correct      [:A]
                                 :alternatives {:in-place    {:query "adapted", :hits [:A]}
                                                :appdb-mysql {:query "adapted mysql", :hits [:A]}}}]}]
    (is (=? [{:scores {:in-place               {:typed {:f1 2/3}, :best {:f1 1}}
                       :appdb-h2               {:typed {:f1 1}, :best {:f1 1}}
                       :appdb-mysql            {:typed {:f1 0}, :best {:f1 1}}
                       :appdb-postgres         {:typed {:f1 0}, :best {:f1 0}}
                       :semantic-only          {:typed {:f1 0}, :best {:f1 0}}
                       :semantic-with-fallback {:typed {:f1 0}, :best {:f1 0}}}}]
            (stats/translation-rows [scenario])))))

(deftest ^:parallel alternatives-score-no-worse-test
  ;; An adapted query that scores below the scenario query would understate the engine.
  (doseq [{:keys [scenario-id focus scores]} (stats/translation-rows fixtures/cases)
          engine                             stats/engines
          :let [{:keys [best typed]} (scores engine)]]
    (is (<= (:f1 typed) (:f1 best))
        (str scenario-id " / " focus " / " (name engine) " scores worse than the scenario query"))))

(defn- compact
  "The summary with each pairwise count and score map as a vector, so the snapshot fits one row per entry."
  [summary]
  (let [rows #(update-vals % (apply juxt %2))]
    (cond-> (update summary :pairwise rows [:equal :left-superset :left-subset :incomparable])
      (:scores summary) (-> (update :scores rows [:precision :recall :f1 :exact])
                            (update :typed-scores rows [:precision :recall :f1 :exact])))))

(deftest ^:parallel corpus-statistics-test
  ;; Pairwise counts are [equal left-superset left-subset incomparable].
  ;; Scores are [precision recall f1 exact].
  (let [{:keys [same-query translations]} (stats/summary fixtures/cases)]
    (testing "same query"
      (is (= {:count     72
              :all-equal 8
              :mean-hits {:in-place               61/24
                          :appdb-h2               55/36
                          :appdb-mysql            131/72
                          :appdb-postgres         65/36
                          :semantic-only          247/72
                          :semantic-with-fallback 43/12}
              :pairwise  {[:in-place :appdb-h2]                     [44 28 0 0]
                          [:in-place :appdb-mysql]                  [21 39 11 1]
                          [:in-place :appdb-postgres]               [22 37 10 3]
                          [:in-place :semantic-only]                [24 15 32 1]
                          [:in-place :semantic-with-fallback]       [26 13 33 0]
                          [:appdb-h2 :appdb-mysql]                  [34 17 18 3]
                          [:appdb-h2 :appdb-postgres]               [32 17 20 3]
                          [:appdb-h2 :semantic-only]                [9 9 53 1]
                          [:appdb-h2 :semantic-with-fallback]       [11 7 54 0]
                          [:appdb-mysql :appdb-postgres]            [61 6 5 0]
                          [:appdb-mysql :semantic-only]             [13 8 49 2]
                          [:appdb-mysql :semantic-with-fallback]    [20 1 51 0]
                          [:appdb-postgres :semantic-only]          [14 7 49 2]
                          [:appdb-postgres :semantic-with-fallback] [21 0 51 0]
                          [:semantic-only :semantic-with-fallback]  [63 0 9 0]}}
             (compact same-query))))
    (testing "adapted queries and the original queries scored against the correct results"
      (is (= {:count        20
              :all-equal    1
              :mean-hits    {:in-place               69/20
                             :appdb-h2               59/20
                             :appdb-mysql            13/5
                             :appdb-postgres         13/5
                             :semantic-only          41/10
                             :semantic-with-fallback 83/20}
              :pairwise     {[:in-place :appdb-h2]                     [10 10 0 0]
                             [:in-place :appdb-mysql]                  [6 14 0 0]
                             [:in-place :appdb-postgres]               [6 14 0 0]
                             [:in-place :semantic-only]                [8 1 8 3]
                             [:in-place :semantic-with-fallback]       [8 1 9 2]
                             [:appdb-h2 :appdb-mysql]                  [8 8 4 0]
                             [:appdb-h2 :appdb-postgres]               [8 8 4 0]
                             [:appdb-h2 :semantic-only]                [5 0 12 3]
                             [:appdb-h2 :semantic-with-fallback]       [5 0 13 2]
                             [:appdb-mysql :appdb-postgres]            [20 0 0 0]
                             [:appdb-mysql :semantic-only]             [3 1 16 0]
                             [:appdb-mysql :semantic-with-fallback]    [3 1 16 0]
                             [:appdb-postgres :semantic-only]          [3 1 16 0]
                             [:appdb-postgres :semantic-with-fallback] [3 1 16 0]
                             [:semantic-only :semantic-with-fallback]  [19 0 1 0]}
              :scores       {:in-place               [877/1200 1 114397/138600 6]
                             :appdb-h2               [511/600 47/50 17147/19800 8]
                             :appdb-mysql            [59/60 1 99/100 19]
                             :appdb-postgres         [59/60 1 99/100 19]
                             :semantic-only          [241/400 99/100 198643/277200 3]
                             :semantic-with-fallback [119/200 99/100 98579/138600 3]}
              :typed-scores {:in-place               [1403/2400 187/240 135731/225225 1]
                             :appdb-h2               [57/80 253/600 2071/4200 3]
                             :appdb-mysql            [923/1200 803/1200 67/100 7]
                             :appdb-postgres         [291/400 143/200 409/600 8]
                             :semantic-only          [117/200 99/100 195343/277200 2]
                             :semantic-with-fallback [227/400 99/100 13759/19800 2]}}
             (compact translations))))))
