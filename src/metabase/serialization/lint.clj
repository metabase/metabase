(ns metabase.serialization.lint
  "Lint: finds the entities that do not match the schemas of their models or refer to entities that are not among them,
  without loading them."
  (:require
   [metabase.serialization.dependencies :as serialization.dependencies]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.error :as serialization.error]
   [metabase.serialization.mbql :as mbql]
   [metabase.serialization.protocol.util :as protocol.util]
   [metabase.serialization.spec :as serialization.spec]))

(set! *warn-on-reflection* true)

(defn- lint-entity
  "The error of the entity with the `[model ref]` key `k` failing to read by `read-batch` or not matching the schema of
  `model`, or nil."
  [[model :as k] read-batch]
  (try
    (let [[entity] (read-batch [k])]
      (serialization.entity/check-entity model entity)
      nil)
    (catch Exception e
      (if (or (serialization.error/read-error? e) (serialization.error/schema-error? e))
        e
        (throw e)))))

(defn- checked-reference?
  "Whether a lint reports a reference to the row with the key `[model ref]`: when `ref` is an entity id, and not of an
  entity that every instance has."
  [[model ref]]
  (and (mbql/entity-id? ref)
       (= [:entity_id] (protocol.util/ref-columns model))
       (not (contains? (serialization.spec/built-in-refs model) ref))))

(defn- missing-references
  "The map from each `[model ref]` that the entities with the keys `ks`, which `read-batch` reads, refer to and that is
  not one of them or their child entities to the set of the keys of the entities referring to it."
  [ks read-batch]
  (serialization.dependencies/import-escapes
   (update-vals (group-by first ks) (fn [ks] (eduction (mapcat #(read-batch [%])) ks)))))

(defn lint-all
  "Checks the entities with the `[model ref]` keys `ks` without loading them. `read-batch` is a fn of a batch of keys
  returning their entities, as for [[metabase.serialization.load/load-all]], which throws a
  [[serialization.error/read-error]] for an entity that does not read. Returns a `[k e]` for each error `e` of the
  entity with the key `k`:

  - a [[serialization.error/read-error]] when it does not read
  - a [[serialization.error/schema-error]] when it does not match the whole schema of its model, as every export is
    checked: its queries and references included, and with no other keys
  - otherwise a [[serialization.error/target-not-found-error]] for each entity id it refers to that neither the entities
    nor their child entities have, unless every instance has it. References to Databases, Tables, Fields and Users are
    not checked."
  [ks read-batch]
  (let [errors  (into [] (keep (fn [k] (some->> (lint-entity k read-batch) (vector k)))) ks)
        invalid (into #{} (map first) errors)]
    (into errors
          (for [[[model ref :as reference] referrers] (missing-references (remove invalid ks) read-batch)
                :when                                 (and (checked-reference? reference) (not (invalid reference)))
                k                                     referrers]
            [k (serialization.error/target-not-found-error model ref)]))))
