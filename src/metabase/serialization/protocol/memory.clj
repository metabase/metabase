(ns metabase.serialization.protocol.memory
  "A [[metabase.serialization.protocol/Store]] in memory, for an import that writes nothing. It resolves every ref, by
  an entry with a primary key of its own, and keeps track of which of them the import confirms to exist."
  (:require
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.protocol.util :as protocol.util]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defprotocol MemoryStore
  "What a store in memory does besides a [[metabase.serialization.protocol/Store]]. A key is the `[model ref]` of a
  row."
  (confirm! [store k]
    "Confirms that the row with the key `k` exists, as writing it would. Returns its primary key.")
  (referring-from [store k]
    "The same store, taking the rows it resolves as what the entity with the key `k` refers to.")
  (unconfirmed [store]
    "The map from the key of each row resolved but not confirmed to the set of the keys of the entities referring to it."))

(defn- entry-pk!
  "The primary key of the entry of the row with the key `k` in `state`, adding an entry when it has none."
  [state [model ref :as k]]
  (or (get-in @state [:pks k])
      (let [pk (inc (count (:pks @state)))]
        (vswap! state #(-> % (assoc-in [:pks k] pk) (assoc-in [:refs model pk] ref)))
        pk)))

(defn- resolve-pk!
  "The primary key of the entry of the row with the key `k` in `state`, which the entity with the key `referrer` refers
  to."
  [state referrer k]
  (vswap! state update-in [:referrers k] (fnil conj #{}) referrer)
  (entry-pk! state k))

(defn- ref-columns
  "The columns of the row of `model` that `ref` names, `resolve-pk` returning the primary key of the row with a key. The
  parent of a Collection is the root."
  [model ref resolve-pk]
  (case model
    :model/Collection {:entity_id ref :location "/"}
    :model/Table      (let [[db-name schema table-name] ref]
                        {:db_id (resolve-pk [:model/Database db-name]) :schema schema :name table-name})
    :model/Field      {:table_id  (resolve-pk [:model/Table (subvec ref 0 3)])
                       :parent_id (when (> (count ref) 4) (resolve-pk [:model/Field (pop ref)]))
                       :name      (peek ref)}
    :model/User       {:email (u/lower-case-en ref)}
    (zipmap (protocol.util/ref-columns model) (if (vector? ref) ref [ref]))))

(defrecord ^:private Store [state referrer]
  protocol/Store
  (select-by-pks [_ model pks _columns]
    (into []
          (keep (fn [pk]
                  (when-let [ref (get-in @state [:refs model pk])]
                    (assoc (ref-columns model ref #(resolve-pk! state referrer %))
                           (serialization.spec/primary-key model) pk))))
          pks))
  (select-by-refs [store model refs columns]
    (into {}
          (map (fn [ref]
                 [ref (first (protocol/select-by-pks store model [(resolve-pk! state referrer [model ref])] columns))]))
          refs))
  (select-by-parent-pks [_ _model _parent-pks _columns]
    [])
  (transact [_ _opts f]
    (f))

  MemoryStore
  (confirm! [_ k]
    (vswap! state update :confirmed conj k)
    (entry-pk! state k))
  (referring-from [store k]
    (assoc store :referrer k))
  (unconfirmed [_]
    (let [{:keys [referrers confirmed]} @state]
      (into {} (remove (comp confirmed key)) referrers))))

(defn store
  "A new, empty store."
  []
  (->Store (volatile! {:pks {} :refs {} :referrers {} :confirmed #{}}) nil))
