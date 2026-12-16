(ns metabase-enterprise.serialization.v2.lint
  "Lint of an export directory: the errors of its entity files, found without loading anything."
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
  {:read-error     {:severity    :error
                    :description "The file does not read as an entity of a model that serialization supports."}
   :schema-error   {:severity    :error
                    :description "The entity does not match the schema of its model."}
   :missing-entity {:severity    :error
                    :description "The entity refers to an entity by an entity id that no other file has."}})

(mu/defn- result :- ::v2.schema/lint-result
  "The result of the entity file at `file` with the serialization error `e`, with what the schema rejects, or why the
  file does not read, as its `:detail`."
  [file :- :string
   e    :- (ms/InstanceOfClass Exception)]
  {:rule_id (keyword (name (serialization/error-type e)))
   :file    file
   :message (ex-message e)
   :detail  (if-let [schema-errors (:error (ex-data e))]
              (json/encode schema-errors)
              (some-> (ex-cause e) ex-message))})

(mu/defn lint-dir :- ::v2.schema/lint-report
  "The report of the entity files under the export directory `root-dir`: the errors of the files its ingestion fails to
  read, and those [[serialization/lint-all]] finds in the others, sorted by file, then by message."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [ingestion     (v2.ingest/ingest-yaml root-dir)
        path          #(v2.ingest/ingest-path ingestion %)
        ks            (filterv path (v2.ingest/ingest-list ingestion))
        ingest-errors (v2.ingest/ingest-errors ingestion)
        lint-errors   (serialization/lint-all ks #(v2.ingest/ingest-many ingestion %))
        results       (->> (concat (for [e ingest-errors] (result (:file (ex-data e)) e))
                                   (for [[k e] lint-errors] (result (path k) e)))
                           (sort-by (juxt :file :message))
                           vec)]
    {:status  (if (seq results) :failed :passed)
     :summary {:errors   (count results)
               :warnings 0
               :files    (+ (count ks) (count ingest-errors))}
     :rules   (select-keys rules (map :rule_id results))
     :results results}))
