(ns metabase.serialization.lint
  "Lint: the entities an import would load, checked against the schemas of their models without loading them."
  (:require
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.error :as serialization.error]
   [metabase.serialization.schema :as serialization.schema]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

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

(defn lint-all
  "Checks the entities with the `[model ref]` keys `ks` without loading them. `read-batch` is a fn of a batch of keys
  returning their entities, as for [[metabase.serialization.load/load-all]], which throws a
  [[serialization.error/read-error]] for an entity that does not read. Returns that error, or the
  [[serialization.error/schema-error]] of each entity that does not match the whole schema of its model, as every
  export is checked: its queries and references included, and with no other keys."
  [ks read-batch]
  (into [] (keep #(lint-entity % read-batch)) ks))

(def ^:private lint-rules
  "The rule of each `::serialization.schema/lint-rule-id`."
  {"read-error-type"   {:severity    :error
                        :description "The file does not read as an entity of a model that serialization supports."}
   "schema-error-type" {:severity    :error
                        :description "The entity does not match the schema of its model."}
   "load-error-type"   {:severity    :error
                        :description "The entity fails to load into this instance."}})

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
  of an entity file and its serialization error, as [[lint-all]] returns them. The results are sorted by file."
  [file-count :- nat-int?
   errors     :- [:sequential [:tuple :string (ms/InstanceOfClass Exception)]]]
  (let [results (mapv lint-result (sort-by first errors))]
    {:status  (if (seq results) :failed :passed)
     :summary {:errors   (count results)
               :warnings 0
               :files    file-count}
     :rules   (select-keys lint-rules (map :rule_id results))
     :results results}))
