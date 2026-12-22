(ns metabase-enterprise.serialization.v2.lint
  "Lint of an export directory."
  (:require
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase-enterprise.serialization.v2.schema :as v2.schema]
   [metabase.serialization.core :as serialization]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(def ^:private rules
  "The rule of each `::v2.schema/lint-rule-id`."
  {:read-error          {:severity    :error
                         :description "The file does not read as an entity of a model that serialization supports."}
   :duplicate-entity    {:severity    :error
                         :description "Another file holds the same entity."}
   :schema-error        {:severity    :error
                         :description "The entity does not match the schema of its model."}
   :missing-entity      {:severity    :error
                         :description "The entity refers to an entity by an entity id that no other file has."}
   :circular-dependency {:severity    :error
                         :description "The entity is in a dependency cycle that an import cannot break."}
   :missing-database    {:severity    :warning
                         :description "The entity refers to a database that no other file has."}
   :missing-table       {:severity    :warning
                         :description "The entity refers to a table that no other file has."}
   :missing-field       {:severity    :warning
                         :description "The entity refers to a field that no other file has."}})

(defn- rule-id
  "The `::v2.schema/lint-rule-id` that the serialization error `e` breaks."
  [e]
  (or (when (serialization/missing-entity-error? e)
        ({:model/Database :missing-database
          :model/Table    :missing-table
          :model/Field    :missing-field}
         (:model (ex-data e))))
      (keyword (name (serialization/error-type e)))))

(mu/defn- result :- ::v2.schema/lint-result
  "The lint result of the serialization error `e` of the entity file at `file`."
  [file :- :string
   e    :- (ms/InstanceOfClass Exception)]
  {:rule_id (rule-id e)
   :file    file
   :message (ex-message e)
   :detail  (if-let [schema-errors (:error (ex-data e))]
              (json/encode schema-errors)
              (some-> (ex-cause e) ex-message))})

(mu/defn lint-dir :- ::v2.schema/lint-report
  "The lint report of the entity files under the export directory `root-dir`."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [ingestion     (v2.ingest/ingest-yaml root-dir)
        path          #(v2.ingest/ingest-path ingestion %)
        ks            (filterv path (v2.ingest/ingest-list ingestion))
        ingest-errors (v2.ingest/ingest-errors ingestion)
        duplicate-ks  (into #{} (comp (filter serialization/duplicate-entity-error?) (map (comp :key ex-data))) ingest-errors)
        {lint-errors   :errors
         lint-warnings :warnings} (serialization/lint-all ks #(v2.ingest/ingest-many ingestion %) duplicate-ks)
        error-count   (+ (count ingest-errors) (count lint-errors))
        results       (->> (concat (for [e ingest-errors] (result (:file (ex-data e)) e))
                                   (for [[k e] (concat lint-errors lint-warnings)] (result (path k) e)))
                           (sort-by (juxt :file :message))
                           vec)]
    {:status  (if (pos? error-count) :failed :passed)
     :summary {:errors   error-count
               :warnings (count lint-warnings)
               :files    (+ (count ks) (count ingest-errors))}
     :rules   (select-keys rules (map :rule_id results))
     :results results}))
