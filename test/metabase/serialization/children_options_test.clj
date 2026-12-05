(ns metabase.serialization.children-options-test
  (:require
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [metabase.lib.core :as lib]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.load :as serialization.load]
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

(def ^:private deleted
  "The primary keys the `:delete!` of the specs below deleted, by model."
  (atom {}))

(defn- delete-rows!
  "The `:delete!` of the spec of `model`, which records `pks` in [[deleted]]."
  [model]
  (fn [pks]
    (swap! deleted update model (fnil into #{}) pks)))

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
   :insert!  (insert-rows! :model/SerdesTestParent)
   :update!  identity
   :delete!  (delete-rows! :model/SerdesTestParent)})

(defn- part-dependencies
  "The `:import-dependencies` of SerdesTestPart: the Database its `:database` names."
  [entities]
  (mapv (fn [{:keys [database]}] (if database #{[:model/Database database]} #{})) entities))

(defmethod serialization/spec :model/SerdesTestPart [_]
  {:schema              [:map {:closed true}
                         [:serdes/meta {:optional true} :any]
                         [:entity_id :string]]
   :copy                [:entity_id]
   :skip                []
   :transform           {:parent_id serialization/import-only-transform}
   :parent              {:model :model/SerdesTestParent :key :parent_id}
   :import-dependencies part-dependencies
   :insert!             (insert-rows! :model/SerdesTestPart)
   :update!             identity
   :delete!             (delete-rows! :model/SerdesTestPart)})

(defn- peer-dependencies
  "The `:import-dependencies` of SerdesTestApp: the app its `:peer` names."
  [entities]
  (mapv (fn [{:keys [peer]}] (if peer #{[:model/SerdesTestApp peer]} #{})) entities))

(defmethod serialization/spec :model/SerdesTestApp [_]
  {:schema              [:map {:closed true}
                         [:serdes/meta {:optional true} :any]
                         [:entity_id :string]
                         [:peer {:optional true} [:maybe :string]]
                         [:allowed_actions {:optional true} [:sequential :string]]]
   :copy                [:entity_id :peer]
   :skip                []
   :children            {:allowed_actions {:model       :model/SerdesTestAllowedAction
                                           :value       :action_entity_id
                                           :omit-empty? true}}
   :import-dependencies peer-dependencies
   :insert!             (insert-rows! :model/SerdesTestApp)
   :update!             identity
   :delete!             (delete-rows! :model/SerdesTestApp)})

(defmethod serialization/spec :model/SerdesTestAllowedAction [_]
  {:schema    [:map {:closed true}
               [:serdes/meta {:optional true} :any]
               [:action_entity_id :string]]
   :copy      [:action_entity_id]
   :skip      []
   :identity  [:app_id :action_entity_id]
   :transform {:app_id serialization/import-only-transform}
   :parent    {:model :model/SerdesTestApp :key :app_id :order :action_entity_id}
   :insert!   (insert-rows! :model/SerdesTestAllowedAction)
   :update!   identity
   :delete!   (delete-rows! :model/SerdesTestAllowedAction)})

(defn- rows-store
  "A store holding `rows`, a map from a model to its rows, which finds a row by its entity id, and a row of a child
  model by the `:key` of its spec's `:parent`."
  [rows]
  (reify protocol/Store
    (select-by-pks [_ _model _pks _columns] [])
    (select-by-refs [_ model refs _columns]
      (into {} (keep #(when (contains? refs (:entity_id %)) [(:entity_id %) %])) (get rows model)))
    (select-by-parent-pks [_ model parent-pks _columns]
      (let [k (:key (serialization.spec/parent model))]
        (filterv #(contains? parent-pks (get % k)) (get rows model))))
    (transact [_ _opts f] (f))))

(defn- parts-store
  "A store holding `parts`, rows of SerdesTestPart whose `:parent_id` is the id of their SerdesTestParent, and no other
  rows."
  [parts]
  (rows-store {:model/SerdesTestPart parts}))

(defn- parent-entity [eid kind & {:as more}]
  (merge {:serdes/meta [{:model "SerdesTestParent"}] :entity_id eid :kind kind} more))

(deftest ^:parallel children-map-form-matches-spec-schema-test
  (testing "a child is its model, or a map of its model and its options"
    (let [writes {:insert! identity :update! identity :delete! identity}]
      (is (mr/validate ::serialization.spec/spec (serialization/spec :model/SerdesTestParent)))
      (is (mr/validate ::serialization.spec/spec (assoc writes :schema :any :children {:parts :model/SerdesTestPart})))
      (is (not (mr/validate ::serialization.spec/spec
                            (assoc writes :schema :any :children {:parts {:model :model/SerdesTestPart :if odd?}})))))))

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

(deftest ^:parallel when-false-children-have-no-dependencies-test
  (let [part {:entity_id "c1" :database "missing-db"}]
    (testing "what the children under a key whose :when refuses the row depend on is no dependency of the entity, so
             its import fails on the disallowed key"
      (is (= {}
             (serialization/import-escapes
              {:model/SerdesTestParent [(parent-entity "p1" "without-parts" :parts [part])]}))))
    (testing "the :when gets the columns the spec copies, normalized, as the row has them"
      (is (= {[:model/Database "missing-db"] #{[:model/SerdesTestParent "p1"]}}
             (serialization/import-escapes
              {:model/SerdesTestParent [(parent-entity "p1" "with-parts" :parts [part])]}))))))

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

(defn- app-entity [eid & {:as more}]
  (merge {:serdes/meta [{:model "SerdesTestApp"}] :entity_id eid} more))

(deftest ^:parallel value-exports-flat-list-test
  (testing "a child with a :value exports as the list of that key of each child, sorted by the :order of its parent"
    (is (= [(app-entity "app1" :allowed_actions ["a" "b"])]
           (serialization/export-batch :model/SerdesTestApp
                                       (rows-store {:model/SerdesTestAllowedAction
                                                    [{:id 10 :app_id 1 :action_entity_id "b"}
                                                     {:id 11 :app_id 1 :action_entity_id "a"}]})
                                       [{:id 1 :entity_id "app1"}])))))

(deftest value-imports-scalars-test
  (testing "each value under the key of a child with a :value loads as a child row holding it under that key"
    (reset! inserted {})
    (serialization/load :model/SerdesTestApp (rows-store {}) [(app-entity "app1" :allowed_actions ["a" "b"])] {})
    (is (= {:model/SerdesTestApp            [{:entity_id "app1"}]
            :model/SerdesTestAllowedAction [{:action_entity_id "a" :app_id 1} {:action_entity_id "b" :app_id 1}]}
           @inserted))))

(deftest ^:parallel omit-empty-export-test
  (testing "a row with no children of an :omit-empty? child exports without the child's key"
    (is (= [(app-entity "app1")]
           (serialization/export-batch :model/SerdesTestApp (rows-store {}) [{:id 1 :entity_id "app1"}])))))

(deftest omit-empty-absent-deletes-test
  (testing "an entity without the key of an :omit-empty? child deletes every child of the row it loads to"
    (reset! deleted {})
    (serialization/load :model/SerdesTestApp
                        (rows-store {:model/SerdesTestApp           [{:id 1 :entity_id "app1"}]
                                     :model/SerdesTestAllowedAction [{:id 10 :app_id 1 :action_entity_id "a"}
                                                                     {:id 11 :app_id 1 :action_entity_id "b"}]})
                        [(app-entity "app1")]
                        {})
    (is (= {:model/SerdesTestAllowedAction #{10 11}} @deleted)))
  (testing "an entity without the key of a child that is not :omit-empty? keeps the children of its row"
    (reset! deleted {})
    (serialization/load :model/SerdesTestParent
                        (rows-store {:model/SerdesTestParent [{:id 1 :entity_id "p1" :kind :with-parts}]
                                     :model/SerdesTestPart   [{:id 10 :parent_id 1 :entity_id "c1"}]})
                        [(parent-entity "p1" "with-parts")]
                        {})
    (is (= {} @deleted))))

(deftest omit-empty-stripped-keeps-test
  (testing "an entity loading without the key of an :omit-empty? child to close a dependency cycle keeps its children"
    (let [entities   {[:model/SerdesTestApp "app1"] (app-entity "app1" :peer "app2" :allowed_actions ["a" "b"])
                      [:model/SerdesTestApp "app2"] (app-entity "app2" :peer "app1")}
          read-batch (partial mapv entities)
          store      (rows-store {:model/SerdesTestApp           [{:id 1 :entity_id "app1" :peer "app2"}
                                                                  {:id 2 :entity_id "app2" :peer "app1"}]
                                  :model/SerdesTestAllowedAction [{:id 10 :app_id 1 :action_entity_id "a"}
                                                                  {:id 11 :app_id 1 :action_entity_id "b"}]})]
      (with-redefs [serialization.load/circular-keys (assoc @#'serialization.load/circular-keys
                                                            :model/SerdesTestApp #{:peer :allowed_actions})]
        (testing "app1 loads first without the keys that close the cycle, and again whole after app2"
          (is (= [{:model :model/SerdesTestApp :keys [[:model/SerdesTestApp "app1"]] :strip #{:peer :allowed_actions}}
                  {:model :model/SerdesTestApp :keys [[:model/SerdesTestApp "app2"]] :strip nil}
                  {:model :model/SerdesTestApp :keys [[:model/SerdesTestApp "app1"]] :strip nil}]
                 (serialization/load-order (keys entities) read-batch))))
        (reset! inserted {})
        (reset! deleted {})
        (is (= [] (serialization/load-all (keys entities) read-batch :store store)))
        (is (= {} @deleted))
        (is (= {} @inserted))))))

(defn- yaml-of
  "The text of the YAML file of `entity`, with its keys sorted."
  [entity]
  (yaml/generate-string (walk/postwalk #(cond->> % (map? %) (into (sorted-map-by (fn [a b] (compare (str a) (str b))))))
                                       (serialization/storable entity))
                        {:dumper-options {:flow-style :block :split-lines false}}))

(defn- unchanged-yaml
  "The YAML files of a query Action, of a model action, of a table action in a data actions folder and of a Dashboard
  with two tabs and a dashcard on the Database named `db-name`, as exports wrote them before a child could have options
  and before HTTP actions."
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
   (str "creator_id: crowberto@metabase.com\n"
        "entity_id: iiiiiiiiiiiiiiiiiiiii\n"
        "implicit:\n"
        "- kind: row/update\n"
        "model_id: mmmmmmmmmmmmmmmmmmmmm\n"
        "name: Implicit action\n"
        "query: []\n"
        "serdes/meta:\n"
        "- model: Action\n"
        "type: implicit\n")
   (str "collection_id: fffffffffffffffffffff\n"
        "creator_id: rasta@metabase.com\n"
        "description: Creates a venue\n"
        "entity_id: jjjjjjjjjjjjjjjjjjjjj\n"
        "implicit:\n"
        "- kind: row/create\n"
        "  table_id:\n"
        "  - " db-name "\n"
        "  - PUBLIC\n"
        "  - VENUES\n"
        "name: Table action\n"
        "parameters:\n"
        "- id: name\n"
        "  slug: name\n"
        "  target:\n"
        "  - variable\n"
        "  - - template-tag\n"
        "    - name\n"
        "  type: string/=\n"
        "query: []\n"
        "serdes/meta:\n"
        "- model: Action\n"
        "type: implicit\n"
        "visualization_settings:\n"
        "  name: Create venue\n")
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
  (let [eid   #(apply str (repeat 21 %))
        query (lib/native-query (mt/metadata-provider) "UPDATE venues SET name = 'x'")
        param {:id "name" :slug "name" :type :string/= :target [:variable [:template-tag "name"]]}]
    (mt/with-temp [:model/Card           {model-id :id}     {:type          :model
                                                             :entity_id     (eid \m)
                                                             :name          "Model"
                                                             :dataset_query (mt/native-query {:query "SELECT 1"})}
                   :model/Action         {action-id :id}    {:type       :query
                                                             :entity_id  (eid \a)
                                                             :name       "Query action"
                                                             :model_id   model-id
                                                             :creator_id (mt/user->id :crowberto)}
                   :model/QueryAction    _                  {:action_id     action-id
                                                             :database_id   (mt/id)
                                                             :dataset_query query}
                   :model/Action         {model-action :id} {:type       :implicit
                                                             :entity_id  (eid \i)
                                                             :name       "Implicit action"
                                                             :model_id   model-id
                                                             :creator_id (mt/user->id :crowberto)}
                   :model/ImplicitAction _                  {:action_id model-action :kind "row/update"}
                   :model/Collection     {coll-id :id}      {:name      "Actions folder"
                                                             :namespace "data-actions"
                                                             :entity_id (eid \f)}
                   :model/Action         {table-action :id} {:type                   :implicit
                                                             :entity_id              (eid \j)
                                                             :name                   "Table action"
                                                             :description            "Creates a venue"
                                                             :collection_id          coll-id
                                                             :creator_id             (mt/user->id :rasta)
                                                             :parameters             [param]
                                                             :visualization_settings {:name "Create venue"}}
                   :model/ImplicitAction _                  {:action_id table-action
                                                             :kind      "row/create"
                                                             :table_id  (mt/id :venues)}
                   :model/Dashboard      {dash-id :id}      {:entity_id (eid \d) :name "Dashboard"}
                   :model/DashboardTab   {tab-id :id}       {:dashboard_id dash-id :entity_id (eid \t) :name "Tab 1"
                                                             :position 0}
                   :model/DashboardTab   _                  {:dashboard_id dash-id :entity_id (eid \u) :name "Tab 2"
                                                             :position 1}
                   :model/DashboardCard  _                  {:dashboard_id dash-id :entity_id (eid \c) :card_id model-id
                                                             :dashboard_tab_id tab-id}]
      (let [export   (fn []
                       (mapv (fn [[model id]]
                               (yaml-of (u/rfirst (serialization/export model (t2/select model :id id)))))
                             [[:model/Action action-id]
                              [:model/Action model-action]
                              [:model/Action table-action]
                              [:model/Dashboard dash-id]]))
            expected (unchanged-yaml (:name (mt/db)))]
        (testing "the specs export the same files as before"
          (is (= expected (export))))
        (testing "naming each child that is a model in a map of its model alone exports the same files"
          (let [spec serialization.spec/spec]
            (with-redefs [serialization.spec/spec (fn [model]
                                                    (let [s (spec model)]
                                                      (cond-> s
                                                        (:children s) (update :children update-vals
                                                                              (fn [child]
                                                                                (if (keyword? child)
                                                                                  {:model child}
                                                                                  child))))))]
              (is (= expected (export))))))))))
