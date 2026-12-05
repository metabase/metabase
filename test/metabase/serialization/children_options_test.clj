(ns metabase.serialization.children-options-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.load :as serialization.load]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.malli.registry :as mr]))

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
              [:archived {:optional true} :boolean]
              [:parts {:optional true} [:maybe [:sequential [:map {:closed true}
                                                             [:serdes/meta {:optional true} :any]
                                                             [:entity_id :string]]]]]]
   :copy     [:entity_id :kind :archived]
   :skip     []
   :defaults {:archived false}
   :children {:parts {:model :model/SerdesTestPart :when #(and (= :with-parts (:kind %)) (false? (:archived %)))}}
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

(defn- part [eid & {:as more}]
  (merge {:serdes/meta [{:model "SerdesTestPart"}] :entity_id eid} more))

(defn- app-entity [eid & {:as more}]
  (merge {:serdes/meta [{:model "SerdesTestApp"}] :entity_id eid} more))

(defn- message-of
  "A fn of no arguments returning the message of what `thunk` throws, or nil."
  [thunk]
  #(try (thunk) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))

(defn- writes-of
  "A fn of no arguments returning what `thunk` writes to `log`, [[inserted]] or [[deleted]]."
  [log thunk]
  (fn [] (reset! log {}) (thunk) @log))

(defn- check-table
  "Check each `[what f expected]` of `rows`: that `f`, a fn of no arguments, returns `expected`."
  [rows]
  (doseq [[what f expected] rows]
    (testing what
      (is (= expected (f))))))

(deftest when-table-test
  (check-table
   [["a row :when refuses exports without the key, children or not; one it accepts with it, empty without children"
     #(serialization/export-batch :model/SerdesTestParent
                                  (parts-store [{:id 20 :parent_id 2 :entity_id "c2"}
                                                {:id 30 :parent_id 3 :entity_id "c3"}])
                                  [{:id 1 :entity_id "p1" :kind :without-parts}
                                   {:id 2 :entity_id "p2" :kind :without-parts}
                                   {:id 3 :entity_id "p3" :kind :with-parts}
                                   {:id 4 :entity_id "p4" :kind :with-parts :archived false}])
     [(parent-entity "p1" :without-parts)
      (parent-entity "p2" :without-parts)
      (parent-entity "p3" :with-parts :parts [(part "c3")])
      (parent-entity "p4" :with-parts :parts [])]]
    ["an entity holding a key :when refuses is invalid, naming the entity"
     (message-of #(serialization/load :model/SerdesTestParent (parts-store [])
                                      [(parent-entity "p1" "without-parts" :parts [])] {}))
     "Invalid SerdesTestParent \"p1\": {:parts [\"disallowed key\"]}"]
    ["the :when gets the copied columns normalized, so a kind YAML holds as a string passes, and an absent column at
      its default"
     #(serialization.entity/deserialize-entities :model/SerdesTestParent (parts-store [])
                                                 [(parent-entity "p1" "with-parts" :parts [(part "c1")])] {})
     [{:entity_id "p1" :kind :with-parts :archived false}]]
    ["what the children under a refused key depend on is no dependency of the entity, so its import fails on the key;
      under an accepted key, with an absent column at its default, they are"
     #(serialization/import-escapes
       {:model/SerdesTestParent
        [(parent-entity "p1" "without-parts" :parts [(part "c1" :database "missing-db")])
         (parent-entity "p2" "with-parts" :archived true :parts [(part "c2" :database "missing-db")])
         (parent-entity "p3" "with-parts" :parts [(part "c3" :database "missing-db")])]})
     {[:model/Database "missing-db"] #{[:model/SerdesTestParent "p3"]}}]
    ["with schema validation skipped, a parent loads without the children under a key :when refuses"
     (writes-of inserted #(serialization/load :model/SerdesTestParent (parts-store [])
                                              [(parent-entity "p1" "without-parts" :parts [(part "c1")])
                                               (parent-entity "p2" "with-parts" :parts [(part "c2")])]
                                              {:skip-schema-validation? true}))
     {:model/SerdesTestParent [{:entity_id "p1" :kind :without-parts :archived false}
                               {:entity_id "p2" :kind :with-parts :archived false}]
      :model/SerdesTestPart   [{:entity_id "c2" :parent_id 2}]}]]))

(deftest value-table-test
  (check-table
   [["a child with a :value exports as the list of that key of each child, sorted by the :order of its parent"
     #(serialization/export-batch :model/SerdesTestApp
                                  (rows-store {:model/SerdesTestAllowedAction
                                               [{:id 10 :app_id 1 :action_entity_id "b"}
                                                {:id 11 :app_id 1 :action_entity_id "a"}]})
                                  [{:id 1 :entity_id "app1"}])
     [(app-entity "app1" :allowed_actions ["a" "b"])]]
    ["each value under the key of a child with a :value loads as a child row holding it under that key"
     (writes-of inserted #(serialization/load :model/SerdesTestApp (rows-store {})
                                              [(app-entity "app1" :allowed_actions ["a" "b"])] {}))
     {:model/SerdesTestApp           [{:entity_id "app1"}]
      :model/SerdesTestAllowedAction [{:action_entity_id "a" :app_id 1} {:action_entity_id "b" :app_id 1}]}]]))

(deftest omit-empty-table-test
  (let [app-store    (rows-store {:model/SerdesTestApp           [{:id 1 :entity_id "app1"}]
                                  :model/SerdesTestAllowedAction [{:id 10 :app_id 1 :action_entity_id "a"}
                                                                  {:id 11 :app_id 1 :action_entity_id "b"}]})
        parent-store (rows-store {:model/SerdesTestParent [{:id 1 :entity_id "p1" :kind :with-parts}]
                                  :model/SerdesTestPart   [{:id 10 :parent_id 1 :entity_id "c1"}]})]
    (check-table
     [["a row with no children of an :omit-empty? child exports without the child's key"
       #(serialization/export-batch :model/SerdesTestApp (rows-store {}) [{:id 1 :entity_id "app1"}])
       [(app-entity "app1")]]
      ["an entity without the key of an :omit-empty? child deletes every child of the row it loads to"
       (writes-of deleted #(serialization/load :model/SerdesTestApp app-store [(app-entity "app1")] {}))
       {:model/SerdesTestAllowedAction #{10 11}}]
      ["an entity without the key of a child that is not :omit-empty? keeps the children of its row"
       (writes-of deleted #(serialization/load :model/SerdesTestParent parent-store
                                               [(parent-entity "p1" "with-parts")] {}))
       {}]])))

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
