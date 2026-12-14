(ns metabase.serialization.normalize
  "Normalize: the entities an export writes for entities once an import loads them, without keeping the import."
  (:require
   [metabase.serialization.export :as serialization.export]
   [metabase.serialization.files :as serialization.files]
   [metabase.serialization.load :as serialization.load]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.protocol.app-db :as protocol.app-db]
   [metabase.serialization.spec :as serialization.spec]))

(set! *warn-on-reflection* true)

(defn- export-loaded
  "The rows of the app DB that the entities with the `[model ref]` keys `ks` loaded into, exported as entities, a
  model at a time in the order of the models, and in the order of their refs within a model."
  [ks]
  (into []
        (mapcat (fn [[model ks]]
                  (let [refs (into #{} (map second) ks)
                        rows (protocol/select-by-refs protocol.app-db/store model refs (serialization.spec/columns model))]
                    (serialization.export/export model (keep rows (sort-by str refs))))))
        (sort-by key (group-by first ks))))

(defn normalize-all
  "Loads the entities with the `[model ref]` keys `ks` into the app DB as [[serialization.load/load-all]] does, with
  the same `read-batch`, exports the rows they loaded into, and rolls the transaction back. The rollback keeps the
  primary key values the import used, and does not undo what a model schedules outside the app DB. Returns the
  exported `:entities`, each `[resolved entity]` with its resolved storage path (see
  [[serialization.files/resolve-storage-paths]]), which the app DB gives only while they are loaded, and the `:errors`
  of the entities that failed to load, which have no exported entity."
  [ks read-batch]
  (protocol/transact
   protocol.app-db/store
   {:rollback-only true}
   (fn []
     (let [errors   (serialization.load/load-all ks read-batch :continue-on-error true)
           failed   (into #{} (map (comp (juxt :model :id) ex-data)) errors)
           entities (export-loaded (remove failed ks))]
       {:entities (mapv vector
                        (serialization.files/resolve-storage-paths (serialization.files/file-namer) entities)
                        entities)
        :errors   errors}))))
