(ns metabase.serialization.normalize
  "Normalize: the entities an export writes for entities once an import loads them, from the entities alone.

  The spec of each model imports its entities to rows and exports the rows again, resolving references in a
  [[metabase.serialization.protocol.memory]] store, and the insert hook of the model, which runs no statement, derives
  the columns an import derives. So this reads and writes nothing in the app DB."
  (:require
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.error :as serialization.error]
   [metabase.serialization.files :as serialization.files]
   [metabase.serialization.load :as serialization.load]
   [metabase.serialization.protocol.memory :as protocol.memory]
   [metabase.serialization.spec :as serialization.spec]
   [toucan2.core :as t2]
   [toucan2.tools.before-insert :as t2.before-insert]))

(set! *warn-on-reflection* true)

(defn- add-entity!
  "Adds the row that `entity` of `model` imports to with `opts` to `store`, then those of its nested children. Returns
  the `[model ref row]` of each."
  [store model entity opts]
  (let [entity-ref (serialization.entity/entity-ref model entity)
        [row]      (serialization.entity/deserialize-entities model store [entity] opts)
        row        (protocol.memory/add-row! store model entity-ref row)
        pk         (get row (serialization.spec/primary-key model))]
    (into [[model entity-ref row]]
          (for [[k child-model] (serialization.spec/children model)
                :let            [parent-key (:key (serialization.spec/parent child-model))]
                child           (get entity k)
                added           (add-entity! store child-model (assoc child parent-key pk) (assoc opts :nested? true))]
            added))))

(defn- derived-row
  "`row`, a row of `model` in `store`, as an insert stores it, but for the entity id an insert generates for a row
  without one."
  [store model row]
  (let [ctx {:store store, :rows (protocol.memory/rows store model)}
        row (serialization.spec/derived-row model (into {} (filter (comp some? val)) row) ctx)]
    (cond-> row
      (isa? model ::t2.before-insert/before-insert) (->> (t2/instance model) (t2.before-insert/before-insert model))
      (nil? (:entity_id row))                       (dissoc :entity_id))))

(defn- map-loaded
  "`loaded`, the `[k x]` of each entity with the `[model ref]` key `k`, with what `f` returns for `x` in its place, or
  the [[serialization.error/load-error]] of an entity `f` throws for, or that already has one."
  [f loaded]
  (mapv (fn [[[model ref :as k] x]]
          [k (if (serialization.error/load-error? x)
               x
               (try
                 (f model x)
                 (catch Exception e
                   (serialization.error/load-error (format "Failed to load %s %s" (name model) (pr-str ref))
                                                   {:model model :id ref}
                                                   e))))])
        loaded))

(defn normalize-all
  "Normalizes the entities with the `[model ref]` keys `ks`, which `read-batch` reads as for
  [[metabase.serialization.load/load-all]]. Returns the exported `:entities`, each `[resolved entity]` with its resolved
  storage path (see [[serialization.files/resolve-storage-paths]]), a model at a time in the order of the models and by
  ref within a model, as remote sync names them, and the `:errors` of the entities that fail to load.

  The columns of a row derive from other rows, so they wait until the rows of all entities are in the store, and those
  of a parent come first."
  [ks read-batch]
  (let [store                        (protocol.memory/store)
        add-rows!                    (fn [model entity] (add-entity! store model entity {}))
        derive-rows!                 (fn [_model added]
                                       (first (mapv (fn [[model ref row]]
                                                      (protocol.memory/add-row! store model ref (derived-row store model row)))
                                                    added)))
        export                       (fn [model row] (first (serialization.entity/serialize-rows model store [row])))
        {errors true exported false} (->> (for [[model :as k] (distinct (mapcat :keys (serialization.load/load-order ks read-batch)))
                                                entity        (serialization.spec/loaded-entities model (read-batch [k]))]
                                            [k entity])
                                          (map-loaded add-rows!)
                                          (map-loaded derive-rows!)
                                          (sort-by (fn [[[model ref]]] [model (str ref)]))
                                          (map-loaded export)
                                          (group-by (comp boolean serialization.error/load-error? second)))
        entities                     (mapv second exported)]
    {:entities (mapv vector
                     (serialization.files/resolve-storage-paths (serialization.files/file-namer) entities
                                                                (protocol.memory/only-added store))
                     entities)
     :errors   (mapv second errors)}))
