(ns metabase.serialization.children-options-test
  (:require
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [metabase.lib.core :as lib]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(def ^:private inserted
  "The rows the `:insert!` of the specs below inserted, by model."
  (atom {}))

(defn- insert-rows!
  "The `:insert!` of the spec of `model`, which records `rows` in [[inserted]] and returns them with ids."
  [model]
  (fn [rows]
    (swap! inserted update model (fnil into []) rows)
    (map-indexed (fn [i row] (assoc row :id (inc i))) rows)))

(defmethod serialization/spec :model/SerdesTestParent [_]
  {:schema   [:map {:closed true}
              [:serdes/meta {:optional true} :any]
              [:entity_id :string]
              [:kind [:enum {:decode/normalize keyword} :with-parts :without-parts]]
              [:parts {:optional true} [:maybe [:sequential [:map {:closed true}
                                                             [:serdes/meta {:optional true} :any]
                                                             [:entity_id :string]]]]]]
   :copy     [:entity_id :kind]
   :skip     []
   :children {:parts {:model :model/SerdesTestPart :when (comp #{:with-parts} :kind)}}
   :insert!  (insert-rows! :model/SerdesTestParent)})

(defmethod serialization/spec :model/SerdesTestPart [_]
  {:schema    [:map {:closed true}
               [:serdes/meta {:optional true} :any]
               [:entity_id :string]]
   :copy      [:entity_id]
   :skip      []
   :transform {:parent_id serialization/import-only-transform}
   :parent    {:model :model/SerdesTestParent :key :parent_id}
   :insert!   (insert-rows! :model/SerdesTestPart)})

(defn- parts-store
  "A store holding `parts`, rows of SerdesTestPart whose `:parent_id` is the id of their SerdesTestParent, and no other
  rows."
  [parts]
  (reify protocol/Store
    (select-by-pks [_ _model _pks _columns] [])
    (select-by-refs [_ _model _refs _columns] {})
    (select-by-parent-pks [_ _model parent-pks _columns]
      (filterv #(contains? parent-pks (:parent_id %)) parts))
    (transact [_ _opts f] (f))))

(defn- parent-entity [eid kind & {:as more}]
  (merge {:serdes/meta [{:model "SerdesTestParent"}] :entity_id eid :kind kind} more))

(deftest ^:parallel children-map-form-matches-spec-schema-test
  (testing "a child is its model, or a map of its model and its options"
    (is (mr/validate ::serialization.spec/spec (serialization/spec :model/SerdesTestParent)))
    (is (mr/validate ::serialization.spec/spec {:schema :any :children {:parts :model/SerdesTestPart}}))
    (is (not (mr/validate ::serialization.spec/spec {:schema   :any
                                                     :children {:parts {:model :model/SerdesTestPart :if odd?}}})))))

(deftest ^:parallel when-false-omits-key-test
  (testing "a parent row the :when of a child refuses exports without the child's key, whether it has children or not"
    (is (= [(parent-entity "p1" :without-parts)
            (parent-entity "p2" :without-parts)
            (parent-entity "p3" :with-parts :parts [{:serdes/meta [{:model "SerdesTestPart"}] :entity_id "c3"}])]
           (serialization/export-batch :model/SerdesTestParent
                                       (parts-store [{:id 20 :parent_id 2 :entity_id "c2"}
                                                     {:id 30 :parent_id 3 :entity_id "c3"}])
                                       [{:id 1 :entity_id "p1" :kind :without-parts}
                                        {:id 2 :entity_id "p2" :kind :without-parts}
                                        {:id 3 :entity_id "p3" :kind :with-parts}])))))

(deftest ^:parallel when-true-keeps-empty-key-test
  (testing "a parent row the :when of a child accepts exports the child's key, empty when it has no children"
    (is (= [(parent-entity "p1" :with-parts :parts [])]
           (serialization/export-batch :model/SerdesTestParent
                                       (parts-store [])
                                       [{:id 1 :entity_id "p1" :kind :with-parts}])))))

(deftest ^:parallel when-false-refuses-key-on-import-test
  (testing "an entity holding the key of a child whose :when refuses its row is invalid, naming the entity"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Invalid SerdesTestParent \"p1\": \{:parts \[\"disallowed key\"\]\}"
                          (serialization/load :model/SerdesTestParent (parts-store [])
                                              [(parent-entity "p1" "without-parts" :parts [])]
                                              {}))))
  (testing "the :when gets the row the entity deserializes to, whose kind is a keyword though YAML holds a string"
    (is (= [{:entity_id "p1" :kind :with-parts} {:entity_id "p2" :kind :without-parts}]
           (serialization.entity/deserialize-entities :model/SerdesTestParent (parts-store [])
                                                      [(parent-entity "p1" "with-parts" :parts [{:entity_id "c1"}])
                                                       (parent-entity "p2" "without-parts")]
                                                      {})))))

(deftest when-false-loads-no-children-test
  (testing "when schema validation is skipped, a parent loads without the children under a key its :when refuses"
    (reset! inserted {})
    (serialization/load :model/SerdesTestParent (parts-store [])
                        [(parent-entity "p1" "without-parts" :parts [{:entity_id "c1"}])
                         (parent-entity "p2" "with-parts" :parts [{:entity_id "c2"}])]
                        {:skip-schema-validation? true})
    (is (= {:model/SerdesTestParent [{:entity_id "p1" :kind :without-parts} {:entity_id "p2" :kind :with-parts}]
            :model/SerdesTestPart   [{:entity_id "c2" :parent_id 2}]}
           @inserted))))

(defn- yaml-of
  "The text of the YAML file of `entity`, with its keys sorted."
  [entity]
  (yaml/generate-string (walk/postwalk #(cond->> % (map? %) (into (sorted-map-by (fn [a b] (compare (str a) (str b))))))
                                       (serialization/storable entity))
                        {:dumper-options {:flow-style :block :split-lines false}}))

(defn- unchanged-yaml
  "The YAML files of a query Action and of a Dashboard with two tabs and a dashcard on the Database named `db-name`, as
  exports wrote them before a child could have options."
  [db-name]
  [(str "creator_id: crowberto@metabase.com\n"
        "entity_id: aaaaaaaaaaaaaaaaaaaaa\n"
        "implicit: []\n"
        "model_id: mmmmmmmmmmmmmmmmmmmmm\n"
        "name: Query action\n"
        "query:\n"
        "- database_id: " db-name "\n"
        "  dataset_query:\n"
        "    database: " db-name "\n"
        "    lib/type: mbql/query\n"
        "    stages:\n"
        "    - lib/type: mbql.stage/native\n"
        "      native: UPDATE venues SET name = 'x'\n"
        "serdes/meta:\n"
        "- model: Action\n"
        "type: query\n")
   (str "creator_id: rasta@metabase.com\n"
        "dashcards:\n"
        "- card_id: mmmmmmmmmmmmmmmmmmmmm\n"
        "  col: 0\n"
        "  dashboard_tab_id: ttttttttttttttttttttt\n"
        "  entity_id: ccccccccccccccccccccc\n"
        "  inline_parameters: []\n"
        "  parameter_mappings: []\n"
        "  row: 0\n"
        "  series: []\n"
        "  size_x: 4\n"
        "  size_y: 4\n"
        "  visualization_settings: {}\n"
        "entity_id: ddddddddddddddddddddd\n"
        "name: Dashboard\n"
        "parameters: []\n"
        "serdes/meta:\n"
        "- model: Dashboard\n"
        "tabs:\n"
        "- entity_id: ttttttttttttttttttttt\n"
        "  name: Tab 1\n"
        "  position: 0\n"
        "- entity_id: uuuuuuuuuuuuuuuuuuuuu\n"
        "  name: Tab 2\n"
        "  position: 1\n"
        "width: fixed\n")])

(deftest keyword-children-unchanged-test
  (let [eid #(apply str (repeat 21 %))]
    (mt/with-temp [:model/Card          {model-id :id}  {:type          :model
                                                         :entity_id     (eid \m)
                                                         :name          "Model"
                                                         :dataset_query (mt/native-query {:query "SELECT 1"})}
                   :model/Action        {action-id :id} {:type       :query
                                                         :entity_id  (eid \a)
                                                         :name       "Query action"
                                                         :model_id   model-id
                                                         :creator_id (mt/user->id :crowberto)}
                   :model/QueryAction   _               {:action_id     action-id
                                                         :database_id   (mt/id)
                                                         :dataset_query (lib/native-query (mt/metadata-provider)
                                                                                          "UPDATE venues SET name = 'x'")}
                   :model/Dashboard     {dash-id :id}   {:entity_id (eid \d) :name "Dashboard"}
                   :model/DashboardTab  {tab-id :id}    {:dashboard_id dash-id :entity_id (eid \t) :name "Tab 1"
                                                         :position 0}
                   :model/DashboardTab  _               {:dashboard_id dash-id :entity_id (eid \u) :name "Tab 2"
                                                         :position 1}
                   :model/DashboardCard _               {:dashboard_id dash-id :entity_id (eid \c) :card_id model-id
                                                         :dashboard_tab_id tab-id}]
      (let [export   (fn []
                       (mapv (fn [[model id]]
                               (yaml-of (u/rfirst (serialization/export model (t2/select model :id id)))))
                             [[:model/Action action-id] [:model/Dashboard dash-id]]))
            expected (unchanged-yaml (:name (mt/db)))]
        (testing "specs that name each child by its model export the same files as before"
          (is (= expected (export))))
        (testing "naming each child in a map of its model alone exports the same files"
          (let [spec serialization.spec/spec]
            (with-redefs [serialization.spec/spec (fn [model]
                                                    (let [s (spec model)]
                                                      (cond-> s
                                                        (:children s) (update :children update-vals
                                                                              (fn [child] {:model child})))))]
              (is (= expected (export))))))))))
