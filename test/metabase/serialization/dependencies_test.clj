(ns metabase.serialization.dependencies-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest export-dependencies-test
  (testing "card depends on its collection and on cards its query uses"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Collection {coll-id :id}   {}
                     :model/Card       {source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                     :model/Card       card            {:collection_id coll-id
                                                        :dataset_query (lib/query mp (lib.metadata/card mp source-id))}]
        (is (= [#{[:model/Collection coll-id] [:model/Card source-id]}]
               (mapv #(set (filter (comp #{:model/Collection :model/Card} first) %))
                     (serialization/export-dependencies :model/Card [card]))))))))

(deftest import-dependencies-test
  (testing "exported card depends on its collection and on cards its query uses"
    (is (= #{[:model/Collection "c"] [:model/Card "AAAAAAAAAAAAAAAAAAAAA"]}
           (first (serialization/import-dependencies :model/Card [{:serdes/meta   [{:model "Card"}]
                                                                   :collection_id "c"
                                                                   :dataset_query {:lib/type :mbql/query
                                                                                   :stages   [{:lib/type    :mbql.stage/mbql
                                                                                               :source-card "AAAAAAAAAAAAAAAAAAAAA"}]}}]))))))

(deftest ^:parallel import-dependencies-earlier-dimensions-test
  (testing "a metric of an earlier export depends on the Tables and Fields of its dimension list"
    (is (= #{[:model/Field ["db" nil "t" "source"]]
             [:model/Field ["db" nil "t" "target"]]
             [:model/Table ["db" nil "t"]]}
           (first (serialization/import-dependencies
                   :model/Card
                   [{:serdes/meta        [{:model "Card"}]
                     :dimensions         [{:id "a", :sources [{:type "field", :field-id ["db" nil "t" "source"]}]}]
                     :dimension_mappings [{:dimension-id "a"
                                           :table-id     ["db" nil "t"]
                                           :target       ["field" {} ["db" nil "t" "target"]]}]}]))))))

(deftest ^:parallel visualization-settings-dependencies-test
  (let [eid (fn [c] (apply str (repeat 21 c)))]
    (testing "excluded events of older exports' [timeline-eid eid] pairs depend on the events by their entity ids"
      (is (= #{[:model/TimelineEvent (eid \b)] [:model/TimelineEvent (eid \d)]}
             (serialization/import-visualization-settings-dependencies
              {:timeline.excluded_timeline_event_ids [[(eid \a) (eid \b)] [(eid \c) (eid \d)]]}))))
    (testing "values that are not numeric ids are no dependencies"
      (is (= #{[:model/Timeline 1] [:model/TimelineEvent 2]}
             (serialization/export-visualization-settings-dependencies
              {:timeline.selected_timeline_ids       [1 "abc" nil]
               :timeline.excluded_timeline_event_ids [2 -1 "xyz"]}))))
    (testing "setting holding scalar instead of list counts as no ids"
      (is (= #{}
             (serialization/export-visualization-settings-dependencies
              {:timeline.selected_timeline_ids 7 :timeline.excluded_timeline_event_ids true}))))))

(deftest ^:parallel template-tag-table-id-dependencies-test
  (testing "template tag :table-id is dependency on its Table"
    (is (= #{[:model/Table ["DB" "SCHEMA" "TABLE"]]}
           (serialization/import-mbql-dependencies
            {:stages [{:template-tags [{:type "table", :table-id ["DB" "SCHEMA" "TABLE"]}]}]})))))

(deftest ^:parallel mbql-dependencies-format-parity-test
  (testing "MBQL dependencies find each reference on both exported and raw form of query"
    (let [models (fn [deps] (into #{} (map first) deps))
          query  (fn [stage] {:lib/type :mbql/query, :stages [stage]})
          clause (fn [clause] (query {:filters [[:= {} clause 1]]}))
          eid    (fn [c] (apply str (repeat 21 c)))]
      (testing "MBQL ref clauses"
        (doseq [[label serialized raw ser-models raw-models]
                [["field (MBQL 5)" [:field {} ["DB" "S" "T" "F"]] [:field {} 53]   #{:model/Field}   #{:model/Field}]
                 ["field (legacy)" [:field ["DB" "S" "T" "F"] {}] [:field 53 {}]   #{:model/Field}   #{:model/Field}]
                 ["metric"         [:metric {} (eid \a)]          [:metric {} 99]  #{:model/Card}    #{:model/Card}]
                 ["segment"        [:segment {} (eid \b)]         [:segment {} 5]  #{:model/Segment} #{:model/Segment}]
                 ["measure"        [:measure {} (eid \c)]         [:measure {} 3]  #{:model/Measure} #{:model/Measure}]]]
          (testing label
            (is (= ser-models (models (serialization/import-mbql-dependencies (clause serialized)))) "exported form")
            (is (= raw-models (models (serialization/export-mbql-dependencies (clause raw)))) "raw form"))))
      (testing "MBQL map keys"
        (doseq [[label serialized raw ser-models raw-models]
                [["source-table" {:source-table ["DB" "S" "T"]} {:source-table 9} #{:model/Table}              #{:model/Table}]
                 ["source-card"  {:source-card (eid \d)}        {:source-card 7}  #{:model/Card}               #{:model/Card}]
                 ["snippet-id"   {:template-tags [{:snippet-id (eid \e)}]} {:template-tags [{:snippet-id 2}]} #{:model/NativeQuerySnippet} #{:model/NativeQuerySnippet}]]]
          (testing label
            (is (= ser-models (models (serialization/import-mbql-dependencies (query serialized)))) "exported form")
            (is (= raw-models (models (serialization/export-mbql-dependencies (query raw)))) "raw form")))))))

(deftest export-escapes-test
  (testing "escapes are dependencies outside given rows, with rows depending on them"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Collection {inside-id :id}  {}
                     :model/Collection {outside-id :id} {}
                     :model/Card       {source-id :id}  {:collection_id outside-id
                                                         :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                     :model/Card       {card-id :id}    {:collection_id inside-id
                                                         :dataset_query (lib/query mp (lib.metadata/card mp source-id))}]
        (let [escapes (serialization/export-escapes
                       {:model/Collection (t2/select :model/Collection :id inside-id)
                        :model/Card       (t2/select :model/Card :id [:in [source-id card-id]])})]
          (is (= #{[:model/Card source-id]} (get escapes [:model/Collection outside-id])))
          (is (contains? (get escapes [:model/Table (mt/id :venues)]) [:model/Card source-id]))
          (is (not (contains? escapes [:model/Collection inside-id])))
          (is (not (contains? escapes [:model/Card source-id]))))))))

(deftest import-escapes-test
  (testing "escapes are dependencies outside given entities and those they own, with keys depending on them"
    (let [eid       (fn [c] (apply str (repeat 21 c)))
          card      {:serdes/meta   [{:model "Card"}]
                     :entity_id     (eid \a)
                     :collection_id (eid \b)}
          dashboard {:serdes/meta   [{:model "Dashboard"}]
                     :entity_id     (eid \c)
                     :collection_id (eid \d)
                     :dashcards     [{:entity_id (eid \e) :card_id (eid \a)}
                                     {:entity_id (eid \f) :card_id (eid \g)}]}
          escapes   (serialization/import-escapes {:model/Card [card] :model/Dashboard [dashboard]})]
      (is (= {[:model/Collection (eid \b)] #{[:model/Card (eid \a)]}
              [:model/Collection (eid \d)] #{[:model/Dashboard (eid \c)]}
              [:model/Card (eid \g)]       #{[:model/Dashboard (eid \c)]}}
             escapes)))))

(deftest import-escapes-data-model-test
  (let [card     (fn [eid & stage]
                   {:serdes/meta   [{:model "Card"}]
                    :entity_id     (apply str (repeat 21 eid))
                    :dataset_query {:lib/type "mbql/query"
                                    :database "db"
                                    :stages   [(apply hash-map :lib/type "mbql.stage/mbql" stage)]}})
        a        (card \a :source-table ["db" "s" "t"] :fields [["field" {} ["db" "s" "t" "f"]]])
        b        (card \b :source-table ["db" nil "u"])
        a-key    (serialization/key-of a)
        b-key    (serialization/key-of b)
        database {:serdes/meta [{:model "Database"}] :name "db"}
        table    {:serdes/meta [{:model "Table"}] :db_id "db" :schema "s" :name "t"}
        field    {:serdes/meta [{:model "Field"}] :table_id ["db" "s" "t"] :name "f"}
        escapes  (fn [by-model] (serialization/import-escapes by-model {:data-model? true}))]
    (testing "databases, tables and fields are dependencies only with the option"
      (is (= {} (serialization/import-escapes {:model/Card [a b]}))))
    (testing "missing ones are escapes"
      (is (= {[:model/Database "db"]            #{a-key b-key}
              [:model/Table ["db" "s" "t"]]     #{a-key}
              [:model/Table ["db" nil "u"]]     #{b-key}
              [:model/Field ["db" "s" "t" "f"]] #{a-key}}
             (escapes {:model/Card [a b]})))
      (is (= {[:model/Field ["db" "s" "t" "f"]] #{a-key}}
             (escapes {:model/Card [a] :model/Database [database] :model/Table [table]}))))
    (testing "present ones are no escapes"
      (is (= {} (escapes {:model/Card [a] :model/Database [database] :model/Table [table] :model/Field [field]}))))
    (testing "references in visualization settings and result metadata count"
      (is (= #{[:model/Field ["db" "s" "t" "key"]] [:model/Field ["db" "s" "t" "column"]]}
             (set (keys (escapes {:model/Card     [(assoc a
                                                          :visualization_settings
                                                          {:column_settings
                                                           {(keyword "[\"ref\",[\"field\",[\"db\",\"s\",\"t\",\"key\"],null]]") {}}}
                                                          :result_metadata
                                                          [{:name "c" :id ["db" "s" "t" "column"]}])]
                                  :model/Database [database]
                                  :model/Table    [table]
                                  :model/Field    [field]}))))))))

(deftest ^:parallel click-behavior-dependencies-test
  (let [dashboard-eid "dash00000000000000001"
        tab-eid       "tab000000000000000001"
        link          (fn [dashboard tab]
                        {:click_behavior {:type "link" :linkType "dashboard" :targetId dashboard :tabId tab}})]
    (testing "import dependencies of a link to a dashboard tab are the dashboard and the tab"
      (is (= #{[:model/Dashboard dashboard-eid] [:model/DashboardTab tab-eid]}
             (serialization/import-visualization-settings-dependencies (link dashboard-eid tab-eid))
             (serialization/import-visualization-settings-dependencies (link dashboard-eid [dashboard-eid tab-eid])))))
    (testing "its only export dependency is the dashboard, whose export contains the tab"
      (is (= #{[:model/Dashboard 1]}
             (serialization/export-visualization-settings-dependencies (link 1 2)))))))

(deftest ^:parallel action-click-behavior-dependencies-test
  (let [dashcard-eid "dashcard0000000000001"
        action       (fn [table dashcard]
                       {:click_behavior {:type "action" :tableId table :objectDetailDashCardId dashcard}})]
    (testing "import dependencies of an action are the table and the dashcard"
      (is (= #{[:model/Table ["db" "s" "t"]] [:model/DashboardCard dashcard-eid]}
             (serialization/import-visualization-settings-dependencies (action ["db" "s" "t"] dashcard-eid)))))
    (testing "its only export dependency is the table, as the export of the dashboard contains the dashcard"
      (is (= #{[:model/Table 1]}
             (serialization/export-visualization-settings-dependencies (action 1 2)))))))

(deftest ^:parallel dynamic-goals-dependencies-test
  (let [card-eid    "card00000000000000001"
        measure-eid "meas00000000000000007"
        goals       (fn [card measure]
                      {:graph.goal_value {:id card :type "card" :column "total"}
                       :progress.goal    {:id measure :type "measure" :column "avg"}
                       :gauge.segments   [{:min 0 :max {:id card :type "card" :column "total"}}]})
        visualizer  (fn [settings] {:visualization {:display "line" :settings settings}})]
    (testing "export dependencies are the numeric ids"
      (is (= #{[:model/Card 1] [:model/Measure 7]}
             (serialization/export-visualization-settings-dependencies (goals 1 7)))))
    (testing "import dependencies are the entity ids"
      (is (= #{[:model/Card card-eid] [:model/Measure measure-eid]}
             (serialization/import-visualization-settings-dependencies (goals card-eid measure-eid)))))
    (testing "numeric ids are no dependencies at import"
      (is (= #{} (serialization/import-visualization-settings-dependencies (goals 1 7)))))
    (testing "literal goals are no dependencies"
      (is (= #{} (serialization/export-visualization-settings-dependencies {:graph.goal_value 100}))))
    (testing "goals nested in a visualizer dashcard are dependencies too"
      (is (= #{[:model/Card 1] [:model/Measure 7]}
             (serialization/export-visualization-settings-dependencies (visualizer (goals 1 7)))))
      (is (= #{[:model/Card card-eid] [:model/Measure measure-eid]}
             (serialization/import-visualization-settings-dependencies
              (visualizer (goals card-eid measure-eid))))))))
