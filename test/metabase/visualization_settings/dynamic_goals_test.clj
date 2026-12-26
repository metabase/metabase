(ns metabase.visualization-settings.dynamic-goals-test
  (:require
   [clojure.test :refer :all]
   [metabase.visualization-settings.dynamic-goals :as dynamic-goals]))

(def ^:private ref-a {:id 1 :type "card" :column "total"})
(def ^:private ref-b {:id 2 :type "measure" :column "avg"})

(deftest ^:parallel goal-source-test
  (is (= ref-a (dynamic-goals/goal-source ref-a)))
  (is (= ref-a (dynamic-goals/goal-source (assoc ref-a :extra "ignored"))))
  (testing "a keyword type reads as the string it is saved as"
    (is (= ref-a (dynamic-goals/goal-source (assoc ref-a :type :card)))))
  (are [goal] (nil? (dynamic-goals/goal-source goal))
    5
    "column-name"
    nil
    {:id 1}
    {:id 1 :type "card"}
    {:column "total"}))

(deftest ^:parallel goal-values-test
  (testing "collects goal values across all goal-bearing settings"
    (is (= [5 ref-a 0 ref-b "col" 10]
           (dynamic-goals/goal-values
            {:graph.goal_value 5
             :gauge.segments   [{:min ref-a :max 0} {:min ref-b}]
             :scalar.segments  [{:min "col" :max 10}]
             :other.setting    ref-b}))))
  (testing "nil bounds and absent settings contribute nothing"
    (is (= [] (dynamic-goals/goal-values {})))
    (is (= [1] (dynamic-goals/goal-values {:gauge.segments [{:min nil :max 1}]})))))

(deftest ^:parallel update-goal-values-test
  (let [viz {:graph.goal_value ref-a
             :gauge.segments   [{:min 0 :max ref-b :color "#fff"} {:min nil :max 10}]
             :other.setting    ref-a}]
    (testing "rewrites every goal value, leaves everything else alone"
      (is (= {:graph.goal_value [:resolved ref-a]
              :gauge.segments   [{:min [:resolved 0] :max [:resolved ref-b] :color "#fff"}
                                 {:min nil :max [:resolved 10]}]
              :other.setting    ref-a}
             (dynamic-goals/update-goal-values viz (fn [goal] [:resolved goal])))))
    (testing "identity fn returns settings unchanged"
      (is (= viz (dynamic-goals/update-goal-values viz identity))))))

(def ^:private visualizer-dashcard-viz
  "A visualizer dashcard's settings: a goal at the top level, and two under `[:visualization :settings]`, one hidden."
  {:graph.goal_value ref-a
   :visualization    {:display  "line"
                      :settings {:graph.show_goal  false
                                 :graph.goal_value ref-b
                                 :gauge.segments   [{:min 0 :max ref-a}]}}})

(deftest ^:parallel dashcard-goal-values-test
  (testing "collects the top-level goals and those nested in a visualizer dashcard, hidden ones included"
    (is (= [ref-a ref-b 0 ref-a]
           (dynamic-goals/dashcard-goal-values visualizer-dashcard-viz))))
  (testing "settings without a nested visualization match goal-values"
    (are [viz] (= (dynamic-goals/goal-values viz) (dynamic-goals/dashcard-goal-values viz))
      {:graph.goal_value 5 :progress.goal ref-a}
      {})))

(deftest ^:parallel update-dashcard-goal-values-test
  (testing "rewrites the top-level goals and those nested in a visualizer dashcard, hidden ones included"
    (is (= {:graph.goal_value [:resolved ref-a]
            :visualization    {:display  "line"
                               :settings {:graph.show_goal  false
                                          :graph.goal_value [:resolved ref-b]
                                          :gauge.segments   [{:min [:resolved 0] :max [:resolved ref-a]}]}}}
           (dynamic-goals/update-dashcard-goal-values visualizer-dashcard-viz (fn [goal] [:resolved goal])))))
  (testing "settings without a nested visualization gain no :visualization key"
    (is (= {:graph.goal_value [:resolved ref-a]}
           (dynamic-goals/update-dashcard-goal-values {:graph.goal_value ref-a} (fn [goal] [:resolved goal]))))))

(def ^:private goal-values
  {"card"    {"1" {:status "completed"
                   :data   {:cols [{:name "count"} {:name "total"}]
                            :rows [[3 100]]}}
              "2" {:status "failed"
                   :error  "boom"}}
   "measure" {"1" {:status "completed"
                   :data   {:cols [{:name "avg"}]
                            :rows [[7]]}}}})

(defn- thrown-reason [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:reason (ex-data e)))))

(defn- unresolved-reason [goal refs]
  (thrown-reason #(dynamic-goals/resolve-goal-value goal refs)))

(deftest ^:parallel resolve-goal-value-passthrough-test
  (are [goal] (= goal (dynamic-goals/resolve-goal-value goal goal-values))
    5
    2.5
    "self-column"
    nil))

(deftest ^:parallel resolve-goal-value-test
  (testing "card ref resolves to the referenced column's first-row value"
    (is (= 100 (dynamic-goals/resolve-goal-value {:id 1 :type "card" :column "total"} goal-values)))
    (is (= 3 (dynamic-goals/resolve-goal-value {:id 1 :type "card" :column "count"} goal-values))))
  (testing "a measure ref resolves out of the measure sub-map, not the card one"
    (is (= 7 (dynamic-goals/resolve-goal-value {:id 1 :type "measure" :column "avg"} goal-values))))
  (testing "same id, different type, different value"
    (is (= 100 (dynamic-goals/resolve-goal-value {:id 1 :type "card" :column "total"} goal-values)))
    (is (= 7 (dynamic-goals/resolve-goal-value {:id 1 :type "measure" :column "avg"} goal-values))))
  (testing "a type with no results at all is :never-ran"
    (is (= :never-ran (unresolved-reason {:id 1 :type "dashboard" :column "avg"} goal-values))))
  (testing "keyword statuses are accepted too"
    (is (= 100 (dynamic-goals/resolve-goal-value
                {:id 1 :type "card" :column "total"}
                (update-in goal-values ["card" "1" :status] keyword))))))

(deftest ^:parallel resolve-goal-value-unresolved-test
  (testing ":never-ran when the entity has no entry at all"
    (are [refs] (= :never-ran (unresolved-reason {:id 1 :type "card" :column "total"} refs))
      nil
      (dissoc goal-values "card")
      (update goal-values "card" dissoc "1")))
  (testing ":query-failed"
    (are [refs] (= :query-failed (unresolved-reason {:id 1 :type "card" :column "total"} refs))
      {"card" {"1" (get-in goal-values ["card" "2"])}}
      {"card" {"1" {:status "completed"}}}))
  (testing ":too-many-rows"
    (are [error-type] (= :too-many-rows
                         (unresolved-reason {:id 1 :type "card" :column "total"}
                                            {"card" {"1" {:status "failed" :error_type error-type :error "boom"}}}))
      "too-many-rows"
      :too-many-rows))
  (testing ":column-not-found"
    (is (= :column-not-found (unresolved-reason {:id 1 :type "card" :column "nope"} goal-values))))
  (testing ":not-a-number"
    (are [value] (= :not-a-number
                    (unresolved-reason {:id 1 :type "card" :column "total"}
                                       (assoc-in goal-values ["card" "1" :data :rows] [[3 value]])))
      nil
      "a string"
      ##Inf))
  (testing ":not-a-number when the referenced result has no rows"
    (is (= :not-a-number (unresolved-reason {:id 1 :type "card" :column "total"}
                                            (assoc-in goal-values ["card" "1" :data :rows] []))))))

(def ^:private self-data
  {:cols [{:name "count"} {:name "total"} {:name "name"}]
   :rows [[3 100 "x"]]})

(deftest ^:parallel resolve-self-column-value-test
  (testing "a column name resolves to that column's first-row value"
    (is (= 100 (dynamic-goals/resolve-self-column-value "total" self-data)))
    (is (= 3 (dynamic-goals/resolve-self-column-value "count" self-data))))
  (testing "numbers and nil pass through"
    (are [goal] (= goal (dynamic-goals/resolve-self-column-value goal self-data))
      5
      2.5
      nil))
  (testing "unresolvable"
    (are [reason goal data] (= reason (thrown-reason #(dynamic-goals/resolve-self-column-value goal data)))
      :column-not-found "nope"  self-data
      :not-a-number     "name"  self-data
      :not-a-number     "total" (assoc self-data :rows [])
      :not-a-number     "total" (assoc self-data :rows [[3 nil "x"]])
      :not-a-number     "total" (assoc self-data :rows [[3 ##Inf "x"]])
      :never-ran        ref-a   self-data)))

(deftest ^:parallel resolve-dynamic-goals-test
  (let [viz {:graph.show_goal  true
             :graph.goal_value {:id 1 :type "card" :column "total"}
             :progress.goal    {:id 1 :type "card" :column "count"}
             :gauge.segments   [{:min 0 :max {:id 1 :type "card" :column "total"} :color "#fff"}]
             :scalar.segments  [{:min {:id 1 :type "card" :column "count"} :max "self-col"}]}]
    (testing "substitutes referenced values in the goal settings the display draws, leaving the rest as stored"
      (are [display expected] (= (merge viz expected)
                                 (dynamic-goals/resolve-dynamic-goals display viz goal-values))
        :line       {:graph.goal_value 100}
        "bar"       {:graph.goal_value 100}
        :progress   {:progress.goal 3}
        :gauge      {:gauge.segments [{:min 0 :max 100 :color "#fff"}]}
        :scalar     {:scalar.segments [{:min 3 :max "self-col"}]}
        :table      {}
        :custom:foo {}
        nil         {})))
  (testing "no-op when settings hold no refs"
    (let [viz {:graph.show_goal true :graph.goal_value 5}]
      (is (= viz (dynamic-goals/resolve-dynamic-goals :line viz nil))))))

(deftest ^:parallel resolve-dynamic-goals-hidden-goal-test
  (let [ref {:id 2 :type "card" :column "total"} ; entity 2 failed
        viz {:graph.goal_value ref}]
    (testing "a goal line the chart doesn't show is left alone, even when its reference failed"
      (are [show-goal] (= (assoc viz :graph.show_goal show-goal)
                          (dynamic-goals/resolve-dynamic-goals
                           :line (assoc viz :graph.show_goal show-goal) goal-values))
        false
        nil))
    (testing "and keeps its reference once the goal line is shown"
      (is (= ref (:graph.goal_value (dynamic-goals/resolve-dynamic-goals
                                     :line (assoc viz :graph.show_goal true) goal-values)))))
    (testing "toggles can come from a separate effective-settings map"
      (is (= viz (dynamic-goals/resolve-dynamic-goals :line viz goal-values {:graph.show_goal false})))
      (is (= ref (:graph.goal_value (dynamic-goals/resolve-dynamic-goals
                                     :line viz goal-values {:graph.show_goal true})))))))

(deftest ^:parallel resolve-dynamic-goals-unresolved-test
  (let [failed {:id 2 :type "card" :column "total"}]
    (testing "a graph goal value that can't resolve keeps its reference, any other falls back to 0"
      (is (= {:graph.show_goal true :graph.goal_value failed}
             (dynamic-goals/resolve-dynamic-goals :line {:graph.show_goal true :graph.goal_value failed}
                                                  goal-values)))
      (is (= {:progress.goal 0}
             (dynamic-goals/resolve-dynamic-goals :progress {:progress.goal {:id 9 :type "card" :column "x"}}
                                                  goal-values))))
    (testing "a segment bound that can't resolve becomes unset, the rest still resolve"
      (is (= {:gauge.segments [{:min 0 :max 100}
                               {:min 100 :max nil}]}
             (dynamic-goals/resolve-dynamic-goals
              :gauge
              {:gauge.segments [{:min 0 :max {:id 1 :type "card" :column "total"}}
                                {:min {:id 1 :type "card" :column "total"} :max failed}]}
              goal-values)))
      (is (= {:scalar.segments [{:min nil :max 3}
                                {:min nil :max nil}]}
             (dynamic-goals/resolve-dynamic-goals
              :scalar
              {:scalar.segments [{:min nil :max {:id 1 :type "card" :column "count"}}
                                 {:min {:id 1 :type "card" :column "nope"} :max nil}]}
              goal-values))))))

(deftest ^:parallel resolve-segments-test
  (let [self-data {:cols [{:name "count"}] :rows [[3]]}
        resolve   #(dynamic-goals/resolve-self-column-value % self-data)]
    (is (= [{:min 0 :max 3} {:min nil :max 10} {:min nil :max 10}]
           (dynamic-goals/resolve-segments [{:min 0 :max "count"}
                                            {:min "missing" :max 10}
                                            {:min nil :max 10}]
                                           resolve)))
    (testing "an error other than an unresolved goal still throws"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                            (dynamic-goals/resolve-segments [{:min 0 :max 1}]
                                                            (fn [_] (throw (ex-info "boom" {})))))))))

(deftest ^:parallel shown-goal-values-test
  (let [ref {:id 1 :type "card" :column "total"}]
    (testing "graph.goal_value only counts when graph.show_goal is on"
      (is (= [ref] (dynamic-goals/shown-goal-values :line {:graph.show_goal true :graph.goal_value ref})))
      (is (= [] (dynamic-goals/shown-goal-values :line {:graph.goal_value ref})))
      (is (= [] (dynamic-goals/shown-goal-values :line {:graph.show_goal false :graph.goal_value ref}))))
    (testing "untoggled settings are always in play"
      (is (= [ref] (dynamic-goals/shown-goal-values :gauge {:gauge.segments [{:max ref}]}))))
    (testing "only the goal settings the display draws count"
      (let [viz {:graph.show_goal  true
                 :graph.goal_value ref
                 :progress.goal    ref
                 :gauge.segments   [{:max ref}]
                 :scalar.segments  [{:min ref}]}]
        (are [display n] (= n (count (dynamic-goals/shown-goal-values display viz)))
          :area        1
          :bar         1
          :boxplot     1
          :combo       1
          :gauge       1
          :line        1
          :progress    1
          :row         1
          :scalar      1
          :scatter     1
          :waterfall   1
          "gauge"      1
          :table       0
          :pivot       0
          :funnel      0
          :smartscalar 0
          :custom:foo  0
          "custom:foo" 0
          nil          0)))))

(def ^:private card-viz {:graph.show_goal true :graph.goal_value ref-a})
(def ^:private dash-viz {:graph.show_goal false})

(deftest ^:parallel goal-scope-test
  (let [card {:id 1 :display :line :visualization_settings card-viz}]
    (testing "a card on its own draws its own settings"
      (is (= {:display :line :effective-settings card-viz}
             (dynamic-goals/goal-scope card nil))))
    (testing "a dashcard's settings extend the card's and win the toggles"
      (is (= {:display            :line
              :effective-settings {:graph.show_goal false :graph.goal_value ref-a}}
             (dynamic-goals/goal-scope card {:card_id 1 :visualization_settings dash-viz}))))
    (testing "a series card of a multi-series dashcard draws no goals"
      (is (nil? (dynamic-goals/goal-scope card {:card_id 2 :visualization_settings dash-viz}))))
    (testing "a visualizer dashcard draws its nested chart, extended by the dashcard's settings, not the card's"
      (let [chart-viz {:progress.goal ref-b}]
        (is (= {:display            "progress"
                :effective-settings (merge chart-viz dash-viz)}
               (dynamic-goals/goal-scope card {:card_id                1
                                               :visualization_settings (assoc dash-viz :visualization
                                                                              {:display  "progress"
                                                                               :settings chart-viz})})))
        (testing "as a bar chart when it has no display"
          (is (= :bar (:display (dynamic-goals/goal-scope card {:card_id                1
                                                                :visualization_settings {:visualization
                                                                                         {:settings chart-viz}}})))))
        (testing "and none for its other cards"
          (is (nil? (dynamic-goals/goal-scope card {:card_id                2
                                                    :visualization_settings {:visualization
                                                                             {:display  "progress"
                                                                              :settings chart-viz}}}))))))))

(deftest ^:parallel resolve-drawn-goals-test
  (let [data {:viz-settings {:graph.show_goal true :graph.goal_value ref-a}}]
    (testing "a card's goals resolve in the card's settings and in the result's merge of them"
      (let [card              {:id 1 :display :line :visualization_settings card-viz}
            [card' _ data'] (dynamic-goals/resolve-drawn-goals card nil data goal-values)]
        (is (= 100 (get-in card' [:visualization_settings :graph.goal_value])))
        (is (= 100 (get-in data' [:viz-settings :graph.goal_value])))))
    (testing "goals the display doesn't draw are left as stored"
      (let [card              {:id 1 :display :custom:foo :visualization_settings card-viz}
            [card' _ data'] (dynamic-goals/resolve-drawn-goals card nil data goal-values)]
        (is (= card card'))
        (is (= data data'))))
    (testing "the card's settings take the goals the dashcard overrides, and keep their other settings"
      (let [never-ran {:id 3 :type "card" :column "total"}
            card      {:id                     1
                       :display                :gauge
                       :visualization_settings {:gauge.segments [{:min 0 :max never-ran}] :card.title "Gauge"}}
            dashcard  {:card_id 1 :visualization_settings {:gauge.segments [{:min 0 :max ref-a}]}}
            [card']   (dynamic-goals/resolve-drawn-goals card dashcard nil goal-values)]
        (is (= {:gauge.segments [{:min 0 :max 100}] :card.title "Gauge"}
               (:visualization_settings card')))
        (testing "a goal the dashcard sets to nil shadows the card's too"
          (let [[card'] (dynamic-goals/resolve-drawn-goals card
                                                           {:card_id 1 :visualization_settings {:gauge.segments nil}}
                                                           nil
                                                           goal-values)]
            (is (= {:gauge.segments nil :card.title "Gauge"} (:visualization_settings card')))))
        (testing "a goal the chart doesn't draw stays as stored"
          (let [dashcard {:card_id 1 :visualization_settings {:graph.goal_value ref-a}}
                [card']  (dynamic-goals/resolve-drawn-goals card dashcard nil goal-values)]
            (is (not (contains? (:visualization_settings card') :graph.goal_value)))))))
    (testing "a card with no settings is left as stored, alone or on a dashcard with none"
      (let [card {:id 1 :display :line :visualization_settings nil}]
        (is (= card (first (dynamic-goals/resolve-drawn-goals card nil nil goal-values))))
        (is (= card (first (dynamic-goals/resolve-drawn-goals
                            card {:card_id 1 :visualization_settings {}} nil goal-values))))))
    (testing "a visualizer resolves its nested chart and the dashcard's settings, leaving the card's alone"
      (let [card                 {:id 1 :display :line :visualization_settings card-viz}
            dashcard             {:card_id                1
                                  :visualization_settings {:progress.goal ref-a
                                                           :visualization {:display  "progress"
                                                                           :settings {:progress.goal ref-a}}}}
            [card' dashcard' data'] (dynamic-goals/resolve-drawn-goals card dashcard data goal-values)]
        (is (= card card'))
        (is (= data data'))
        (is (= 100 (get-in dashcard' [:visualization_settings :progress.goal])))
        (is (= 100 (get-in dashcard' [:visualization_settings :visualization :settings :progress.goal])))))
    (testing "a series card resolves nothing"
      (let [card     {:id 2 :display :line :visualization_settings card-viz}
            dashcard {:card_id 1 :visualization_settings card-viz}]
        (is (= [card dashcard data] (dynamic-goals/resolve-drawn-goals card dashcard data goal-values)))))))

(deftest ^:parallel unresolved-goals-test
  (let [failed {:id 2 :type "card" :column "total"}
        data   {:cols [{:name "total"} {:name "label"}]
                :rows [[5 "x"]]}]
    (testing "every failing goal the chart draws, with its setting and reason"
      (is (= [{:setting :scalar.segments :reason :query-failed :entity-type "card" :entity-id 2 :column "total"}
              {:setting :scalar.segments :reason :column-not-found :entity-type nil :entity-id nil :column "nope"}
              {:setting :scalar.segments :reason :not-a-number :entity-type nil :entity-id nil :column "label"}]
             (dynamic-goals/unresolved-goals
              {:id 1 :display :scalar :visualization_settings {:scalar.segments [{:min ref-a :max failed}
                                                                                 {:min "total" :max "nope"}
                                                                                 {:min "label"}]}}
              nil
              data
              goal-values))))
    (testing "a goal in both the card's and the dashcard's settings is listed once"
      (is (= [{:setting :graph.goal_value :reason :query-failed :entity-type "card" :entity-id 2 :column "total"}]
             (dynamic-goals/unresolved-goals
              {:id 1 :display :line :visualization_settings {:graph.show_goal true :graph.goal_value failed}}
              {:card_id 1 :visualization_settings {:graph.goal_value failed}}
              data
              goal-values))))
    (testing "a card's goal the dashcard overrides isn't checked, the dashcard's is"
      (let [never-ran {:id 3 :type "card" :column "total"}
            card      {:id                     1
                       :display                :line
                       :visualization_settings {:graph.show_goal true :graph.goal_value never-ran}}]
        (is (empty? (dynamic-goals/unresolved-goals
                     card {:card_id 1 :visualization_settings {:graph.goal_value ref-a}} data goal-values)))
        (is (= [{:setting :graph.goal_value :reason :query-failed :entity-type "card" :entity-id 2 :column "total"}]
               (dynamic-goals/unresolved-goals
                card {:card_id 1 :visualization_settings {:graph.goal_value failed}} data goal-values)))))
    (testing "nothing for goals the chart doesn't draw, literals, or series cards"
      (are [card dashcard] (empty? (dynamic-goals/unresolved-goals card dashcard data goal-values))
        {:id 1 :display :line :visualization_settings {:graph.show_goal false :graph.goal_value failed}}  nil
        {:id 1 :display :gauge :visualization_settings {:graph.show_goal true :graph.goal_value failed}}  nil
        {:id 1 :display :custom:foo :visualization_settings {:progress.goal failed}}                     nil
        {:id 1 :display :progress :visualization_settings {:progress.goal 10}}                           nil
        {:id 2 :display :progress :visualization_settings {:progress.goal failed}}                       {:card_id 1}))
    (testing "a visualizer checks its nested references but not its column names, which name merged columns"
      (is (= [{:setting :progress.goal :reason :query-failed :entity-type "card" :entity-id 2 :column "total"}]
             (dynamic-goals/unresolved-goals
              {:id 1 :display :line :visualization_settings {:graph.show_goal true :graph.goal_value ref-b}}
              {:card_id                1
               :visualization_settings {:visualization {:display  "progress"
                                                        :settings {:progress.goal failed}}}}
              data
              goal-values)))
      (is (empty? (dynamic-goals/unresolved-goals
                   {:id 1 :display :progress}
                   {:card_id                1
                    :visualization_settings {:visualization {:display  "progress"
                                                             :settings {:progress.goal "COLUMN_9"}}}}
                   data
                   goal-values))))))

(deftest ^:parallel goal-references-test
  (testing "every referenced entity column, hidden and visualizer-nested goals included, once each"
    (is (= #{["card" 1 "a"] ["measure" 2 "b"] ["card" 1 "c"] ["card" 3 "d"]}
           (dynamic-goals/goal-references
            {:graph.show_goal  false
             :graph.goal_value {:id 1 :type "card" :column "a"}
             :gauge.segments   [{:min {:id 2 :type "measure" :column "b"}
                                 :max {:id 1 :type "card" :column "c"}}]
             :visualization    {:settings {:progress.goal {:id 3 :type "card" :column "d"}}}}))))
  (testing "literal goals reference nothing"
    (is (= #{} (dynamic-goals/goal-references {:graph.goal_value 100})))))

(deftest ^:parallel swap-goal-source-skips-measure-goal-test
  (testing "a card swap leaves a measure goal with the old card's id as it is"
    (let [card-goal    {:id 1 :type "card" :column "count"}
          measure-goal {:id 1 :type "measure" :column "count"}]
      (is (= {:gauge.segments [{:min (assoc card-goal :id 2) :max measure-goal :color "red"}]}
             (dynamic-goals/swap-goal-source {:gauge.segments [{:min card-goal :max measure-goal :color "red"}]}
                                             [:card 1]
                                             [:card 2]))))))

(deftest ^:parallel goal-view-test
  (let [settings {:graph.goal_value ref-a :graph.show_goal false :card.title "Revenue" :graph.dimensions ["x"]}]
    (testing "keeps the goal settings and their toggles"
      (is (= {:graph.goal_value ref-a :graph.show_goal false} (dynamic-goals/goal-view settings))))
    (testing "a change to another setting leaves it the same"
      (is (= (dynamic-goals/goal-view settings)
             (dynamic-goals/goal-view (assoc settings :card.title "Costs" :graph.dimensions ["y"])))))
    (testing "turning on a goal line changes it"
      (is (not= (dynamic-goals/goal-view settings)
                (dynamic-goals/goal-view (assoc settings :graph.show_goal true))))))
  (testing "a visualizer dashcard's chart counts with its display"
    (let [visualizer #(hash-map :visualization {:display % :settings {:progress.goal ref-b :card.title "x"}})]
      (is (= {:visualization {:display "progress" :settings {:progress.goal ref-b}}}
             (dynamic-goals/goal-view (visualizer "progress"))))
      (is (not= (dynamic-goals/goal-view (visualizer "progress"))
                (dynamic-goals/goal-view (visualizer "scalar")))))))
