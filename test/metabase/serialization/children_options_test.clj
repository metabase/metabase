(ns metabase.serialization.children-options-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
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
   :children {:parts {:model :model/SerdesTestPart :when #(and (= "with-parts" (name (:kind %))) (not (:archived %)))}}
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
    ["what the children under a key depend on are dependencies of the entity, whether :when accepts it or not"
     #(serialization/import-escapes
       {:model/SerdesTestParent
        [(parent-entity "p1" "without-parts" :parts [(part "c1" :database "missing-db")])
         (parent-entity "p3" "with-parts" :parts [(part "c3" :database "missing-db")])]})
     {[:model/Database "missing-db"] #{[:model/SerdesTestParent "p1"] [:model/SerdesTestParent "p3"]}}]
    ["a parent loads without the children under a key :when refuses, judged on the entity as the file holds it"
     (writes-of inserted #(serialization/load :model/SerdesTestParent (parts-store [])
                                              [(parent-entity "p1" "without-parts" :parts [(part "c1")])
                                               (parent-entity "p2" "with-parts" :parts [(part "c2")])]
                                              {}))
     {:model/SerdesTestParent [{:entity_id "p1" :kind :without-parts :archived false}
                               {:entity_id "p2" :kind :with-parts :archived false}]
      :model/SerdesTestPart   [{:entity_id "c2" :parent_id 2}]}]]))
