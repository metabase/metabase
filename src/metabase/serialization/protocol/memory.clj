(ns metabase.serialization.protocol.memory
  "A [[metabase.serialization.protocol/Store]] in memory, which resolves the references of entities to primary keys of
  its own and back, without an app DB."
  (:require
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.protocol.util :as protocol.util]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn- ref-pk!
  "The primary key that `ref`, a ref of `model`, stands for in `state`."
  [state model ref]
  (or (get-in @state [:pks model ref])
      (let [pk (:last-pk (vswap! state update :last-pk inc))]
        (vswap! state #(-> %
                           (assoc-in [:pks model ref] pk)
                           (assoc-in [:refs model pk] ref)))
        pk)))

(defn- ref-columns
  "The columns of the row of `model` that `ref` names, with the root as the parent of a Collection."
  [state model ref]
  (case model
    :model/Collection {:entity_id ref :location "/"}
    :model/Table (let [[db-name schema table-name] ref]
                   {:db_id (ref-pk! state :model/Database db-name) :schema schema :name table-name})
    :model/Field {:table_id  (ref-pk! state :model/Table (subvec ref 0 3))
                  :parent_id (when (> (count ref) 4) (ref-pk! state :model/Field (pop ref)))
                  :name      (peek ref)}
    :model/User  {:email (u/lower-case-en ref)}
    (zipmap (protocol.util/ref-columns model) (if (vector? ref) ref [ref]))))

(defn add-row!
  "Adds `row`, a row of `model` that `ref` names, to the memory `store`, in place of the one with its primary key, and
  returns it with its primary key, which a child row keyed by its parent already has."
  [{:keys [state]} model ref row]
  (let [pk-column (serialization.spec/primary-key model)
        pk        (or (get row pk-column) (ref-pk! state model ref))
        row       (assoc row pk-column pk)]
    (vswap! state assoc-in [:rows model pk] row)
    row))

(defn add-entity!
  "Adds the row that `entity` of `model` imports to with `opts` (see [[serialization.entity/deserialize-entities]]) to
  the memory `store`, then those of its nested children. Returns the `[model ref row]` of each."
  [store model entity opts]
  (let [entity-ref (serialization.entity/entity-ref model entity)
        [row]      (serialization.entity/deserialize-entities model store [entity] opts)
        row        (add-row! store model entity-ref row)
        pk         (get row (serialization.spec/primary-key model))]
    (into [[model entity-ref row]]
          (for [[k child-model] (serialization.spec/children model)
                :let            [parent-key (:key (serialization.spec/parent child-model))]
                child           (get entity k)
                added           (add-entity! store child-model (assoc child parent-key pk) (assoc opts :nested? true))]
            added))))

(defn missing-keys
  "The `[model ref]` keys of the rows looked up in the memory `store` that [[add-row!]] did not add: what its entities
  refer to outside themselves."
  [{:keys [state]}]
  (let [{:keys [refs rows]} @state]
    (into #{}
          (for [[model pk->ref] refs
                [pk ref]        pk->ref
                :when           (not (contains? (get rows model) pk))]
            [model ref]))))

(defn rows
  "The rows of `model` that [[add-row!]] added to the memory `store`."
  [{:keys [state]} model]
  (vals (get-in @state [:rows model])))

(defrecord ^:private MemoryStore [state only-added?]
  protocol/Store
  (select-by-pks [_ model pks _columns]
    (into []
          (keep (fn [pk]
                  (or (get-in @state [:rows model pk])
                      (when-let [ref (when-not only-added? (get-in @state [:refs model pk]))]
                        (assoc (ref-columns state model ref) (serialization.spec/primary-key model) pk)))))
          pks))
  (select-by-refs [store model refs columns]
    (into {}
          (keep (fn [ref]
                  (let [pk (if only-added? (get-in @state [:pks model ref]) (ref-pk! state model ref))]
                    (some->> (first (protocol/select-by-pks store model [pk] columns)) (vector ref)))))
          refs))
  (select-by-parent-pks [store model parent-pks _columns]
    (let [parent-key (:key (serialization.spec/parent model))]
      (filterv #(contains? parent-pks (get % parent-key)) (rows store model))))
  (transact [_ _opts f]
    (f)))

(defn store
  "A new memory store, which finds a row for every ref: the one [[add-row!]] added, or one with only the columns the ref
  gives."
  []
  (->MemoryStore (volatile! {:last-pk 0 :pks {} :refs {} :rows {}}) false))

(defn only-added
  "The memory `store` finding only the rows [[add-row!]] added to it."
  [store]
  (assoc store :only-added? true))
