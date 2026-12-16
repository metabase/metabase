(ns metabase.serialization.normalize
  "Normalizes entities as an export writes them, by the schemas of their models alone."
  (:require
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.mbql :as mbql]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(def ^:private transformer
  "Fills in defaults and normalizes, and only then drops the undeclared keys, since normalizing renames keys."
  (mtx/transformer
   (mtx/default-value-transformer)
   {:name :normalize}
   (mtx/strip-extra-keys-transformer)))

(defn- decode
  "`entity`, an entity of `model`, decoded by the `:schema` of its spec, without the keys the schema does not declare."
  [model entity]
  (let [schema (serialization.spec/schema model)]
    ((mr/cached ::decoder schema #(mc/decoder schema transformer)) entity)))

(defn- normalize-entity
  "`entity`, an entity of `model`, as an export writes it."
  [model entity]
  (->> (serialization.entity/external-entity model entity)
       (decode model)
       (serialization.entity/check-entity model)
       mbql/exported-queries
       (serialization.entity/without-defaults model)))

(defn normalize-all
  "An eduction of the `[k entity]` of each of the entities with the `[model ref]` keys `ks`, which `read-batch` reads as
  for [[metabase.serialization.load/load-all]], that an import loads. Each entity is as an export writes it: normalized
  by the schema of its model, without undeclared keys, nils and defaults. Throws a
  [[metabase.serialization.error/schema-error]] for an entity that does not match its schema."
  [ks read-batch]
  (eduction (mapcat (fn [[model :as k]]
                      (for [entity (serialization.spec/loaded-entities model (vec (read-batch [k])))]
                        [k (normalize-entity model entity)])))
            ks))
