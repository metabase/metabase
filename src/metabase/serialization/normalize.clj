(ns metabase.serialization.normalize
  "Normalizes entities by the schemas of their models."
  (:require
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.malli.decoder :as mu.decoder]))

(set! *warn-on-reflection* true)

(defn- decode-entity
  "`entity`, an entity of `model`, decoded by the `:schema` of its spec without the keys it does not declare. Throws the
  [[metabase.serialization.error/schema-error]] of an entity too malformed to decode."
  [model entity]
  (try
    ((mu.decoder/decoder (serialization.spec/schema model)) entity)
    (catch Exception e
      (serialization.entity/check-entity model entity)
      (throw e))))

(defn- normalize-entity
  "`entity`, an entity of `model`, decoded by the `:schema` of its spec, which fills in the defaults that an import
  sets, without what an export leaves out."
  [model entity]
  (->> (serialization.entity/external-entity model entity)
       (decode-entity model)
       (serialization.entity/check-entity model)
       (serialization.entity/without-defaults model)))

(defn normalize-all
  "An eduction of the `[k entity]` of each of the entities with the `[model ref]` keys `ks`, which `read-batch` reads as
  for [[metabase.serialization.load/load-all]], that an import loads, normalized by the schema of its model. Throws a
  [[metabase.serialization.error/schema-error]] for an entity that does not match its schema."
  [ks read-batch]
  (eduction (mapcat (fn [[model :as k]]
                      (for [entity (serialization.spec/loaded-entities model (vec (read-batch [k])))]
                        [k (normalize-entity model entity)])))
            ks))
