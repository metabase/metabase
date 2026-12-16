(ns metabase.serialization.lint
  "Lint: an import of entities into a memory store, which finds those that do not match the schemas of their models or
  refer to entities that are not among them."
  (:require
   [metabase.serialization.dependencies :as serialization.dependencies]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.error :as serialization.error]
   [metabase.serialization.protocol.memory :as protocol.memory]
   [metabase.serialization.protocol.util :as protocol.util]
   [metabase.serialization.schema :as serialization.schema]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(defn- lint-entity!
  "Imports the entity with the `[model ref]` key `k`, which `read-batch` reads, into the memory `store` after checking
  its schema. Returns the error of it failing to read or not matching the schema, or nil. An entity with an error
  exists, but refers to nothing."
  [store [model :as k] read-batch]
  (protocol.memory/confirm! store k)
  (try
    (let [[entity] (read-batch [k])]
      (serialization.dependencies/confirm-entity! store model entity)
      (serialization.entity/check-entity model entity)
      (serialization.dependencies/resolve-references! store model entity)
      nil)
    (catch Exception e
      (if (or (serialization.error/read-error? e) (serialization.error/schema-error? e))
        e
        (throw e)))))

(defn- checked-reference?
  "Whether a lint reports a reference to the row with the key `[model ref]`: when `ref` is an entity id, and not of an
  entity that every instance has."
  [[model ref]]
  (and (= [:entity_id] (protocol.util/ref-columns model))
       (not (contains? (serialization.spec/built-in-refs model) ref))))

(defn lint-all
  "Checks the entities with the `[model ref]` keys `ks`, importing them into a memory store. `read-batch` is a fn of a
  batch of keys returning their entities, as for [[metabase.serialization.load/load-all]], which throws a
  [[serialization.error/read-error]] for an entity that does not read. Returns a `[k e]` for each error `e` of the
  entity with the key `k`:

  - a [[serialization.error/read-error]] when it does not read
  - a [[serialization.error/schema-error]] when it does not match the whole schema of its model, as every export is
    checked: its queries and references included, and with no other keys
  - otherwise a [[serialization.error/target-not-found-error]] for each entity id it refers to that neither the entities
    nor their child entities have, unless every instance has it. References to Databases, Tables, Fields and Users are
    not checked."
  [ks read-batch]
  (let [store  (protocol.memory/store)
        errors (into [] (keep (fn [k] (some->> (lint-entity! store k read-batch) (vector k)))) ks)]
    (into errors
          (for [[[model ref :as reference] referrers] (protocol.memory/unconfirmed store)
                :when                                 (checked-reference? reference)
                k                                     referrers]
            [k (serialization.error/target-not-found-error model ref)]))))

(def ^:private lint-rules
  "The rule of each `::serialization.schema/lint-rule-id`."
  {"read-error-type"   {:severity    :error
                        :description "The file does not read as an entity of a model that serialization supports."}
   "schema-error-type" {:severity    :error
                        :description "The entity does not match the schema of its model."}
   "target-not-found-error-type"
   {:severity    :error
    :description "The entity refers to an entity by an entity id that no other file has."}})

(defn- lint-result
  "The result of the entity file at `file` with the serialization error `e`, with what the schema rejects, or why the
  file does not read, as its `:detail`."
  [[file e]]
  {:rule_id (name (serialization.error/error-type e))
   :file    file
   :message (ex-message e)
   :detail  (if-let [schema-errors (:error (ex-data e))]
              (json/encode schema-errors)
              (some-> (ex-cause e) ex-message))})

(mu/defn lint-report :- ::serialization.schema/lint-report
  "The report of a lint of `file-count` entity files with the `errors`, each the `[file e]` of the `/`-separated path
  of an entity file and its serialization error, as [[lint-all]] returns them. The results are sorted by file, then by
  message."
  [file-count :- nat-int?
   errors     :- [:sequential [:tuple :string (ms/InstanceOfClass Exception)]]]
  (let [results (mapv lint-result (sort-by (juxt first (comp ex-message second)) errors))]
    {:status  (if (seq results) :failed :passed)
     :summary {:errors   (count results)
               :warnings 0
               :files    file-count}
     :rules   (select-keys lint-rules (map :rule_id results))
     :results results}))
