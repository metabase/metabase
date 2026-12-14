(ns metabase.serialization.lint
  "Lint: the entities an import would load, checked against the schemas of their models without loading them."
  (:require
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.error :as serialization.error]
   [metabase.serialization.schema :as serialization.schema]))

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
      (if (#{::serialization.schema/read-error-type ::serialization.schema/schema-error-type}
           (serialization.error/error-type e))
        e
        (throw e)))))

(defn lint-all
  "Checks the entities with the `[model ref]` keys `ks` without loading them. `read-batch` is a fn of a batch of keys
  returning their entities, as for [[metabase.serialization.load/load-all]], which throws a
  [[serialization.error/read-error]] for an entity that does not read. Returns that error, or the
  [[serialization.error/schema-error]] of each entity that does not match the whole schema of its model, as every
  export is checked: its queries and references included, and with no other keys."
  [ks read-batch]
  (into [] (keep #(lint-entity % read-batch)) ks))
