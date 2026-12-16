(ns metabase.serialization.lint
  "Finds the errors of entities without loading them."
  (:require
   [metabase.serialization.dependencies :as serialization.dependencies]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.error :as serialization.error]
   [metabase.serialization.load :as serialization.load]
   [metabase.serialization.mbql :as mbql]
   [metabase.serialization.protocol.util :as protocol.util]
   [metabase.serialization.spec :as serialization.spec]))

(set! *warn-on-reflection* true)

(defn- loaded-entities
  "The entity with the key `k`, as a list, empty when an import skips it."
  [read-batch [model :as k]]
  (serialization.spec/loaded-entities model (vec (read-batch [k]))))

(defn- lint-entity
  "The read or schema error of the entity with the key `k`, or nil."
  [[model :as k] read-batch]
  (try
    (doseq [entity (loaded-entities read-batch k)]
      (serialization.entity/check-entity model (serialization.entity/external-entity model entity)))
    (catch Exception e
      (if (or (serialization.error/read-error? e) (serialization.error/schema-error? e))
        e
        (throw e)))))

(def ^:private dropped-models
  "The models whose missing entities an import drops from what refers to them."
  #{:model/Timeline :model/TimelineEvent})

(defn- missing-entity?
  "Whether the missing `[model ref]` is an error: an entity id that is not built in, and that an import doesn't drop."
  [[model ref]]
  (and (mbql/entity-id? ref)
       (not (contains? dropped-models model))
       (= [:entity_id] (protocol.util/ref-columns model))
       (not (contains? (serialization.spec/built-in-refs model) ref))))

(defn- containing-keys
  "The keys of the parent Fields, Table and Database of the Field or Table with the key `k`."
  [k]
  (rest (take-while some? (iterate (fn [[model row-ref]]
                                     (case model
                                       :model/Field (if (< 4 (count row-ref))
                                                      [:model/Field (pop row-ref)]
                                                      [:model/Table (vec (take 3 row-ref))])
                                       :model/Table [:model/Database (first row-ref)]
                                       nil))
                                   k))))

(defn- missing-data?
  "Whether `k`, a key of `missing`, is a warning: a Database, Table or Field with no parent in `missing`."
  [missing [model :as k]]
  (and (contains? serialization.dependencies/data-models model)
       (not-any? #(contains? missing %) (containing-keys k))))

(defn- missing-references
  "The map from each missing `[model ref]` to the set of those of `ks` whose entities refer to it."
  [ks read-batch]
  (serialization.dependencies/import-escapes
   (update-vals (group-by first ks) (fn [ks] (eduction (mapcat #(loaded-entities read-batch %)) ks)))
   {:data-model? true}))

(defn- circular-errors
  "The `[k e]` of each of the keys `ks` whose entity is in a dependency cycle that an import cannot break."
  [ks read-batch]
  (try
    (serialization.load/load-order ks read-batch)
    []
    (catch Exception e
      (if (serialization.error/circular-dependency-error? e)
        (for [k (:keys (ex-data e))] [k e])
        (throw e)))))

(defn lint-all
  "Checks the entities with the `[model ref]` keys `ks`, which `read-batch` reads as for
  [[metabase.serialization.load/load-all]], without loading them. Returns `{:errors [[k e] ...] :warnings [[k e] ...]}`.

  Errors:

  - [[serialization.error/read-error]]: the entity does not read.
  - [[serialization.error/schema-error]]: the entity does not match the schema of its model. The keys that an import drops
    are not checked.
  - [[serialization.error/missing-entity-error]]: the entity refers to an entity id that is neither among the entities
    nor built in.
  - [[serialization.error/circular-dependency-error]]: the entity is in a dependency cycle that an import cannot break.

  Warnings:

  - [[serialization.error/missing-entity-error]]: the entity refers to a Database, Table or Field that is not among the
    entities. Only the outermost missing one is reported."
  [ks read-batch]
  (let [invalid (into [] (keep (fn [k] (some->> (lint-entity k read-batch) (vector k)))) ks)
        exists? (into #{} (map first) invalid)
        valid   (remove exists? ks)
        missing (into {} (remove (comp exists? key)) (missing-references valid read-batch))
        lint    (fn [reported?]
                  (for [[[model ref :as reference] referrers] missing
                        :when                                 (reported? reference)
                        k                                     referrers]
                    [k (serialization.error/missing-entity-error model ref)]))]
    {:errors   (into invalid (concat (lint missing-entity?) (circular-errors valid read-batch)))
     :warnings (vec (lint (partial missing-data? missing)))}))
