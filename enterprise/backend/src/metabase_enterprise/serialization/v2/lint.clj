(ns metabase-enterprise.serialization.v2.lint
  "Lint of an export directory: the errors of its entity files, found without loading anything."
  (:require
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.schema :as serialization.schema]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(mr/def ::rule-id
  "The rule an entity file breaks."
  [:enum :unreadable-entity :invalid-entity :unloadable-entity])

(def ^:private error-type->rule-id
  "The rule that an entity file with an error of each type breaks."
  {::serialization.schema/unreadable-entity-error-type :unreadable-entity
   ::serialization.schema/invalid-entity-error-type    :invalid-entity
   ::serialization.schema/load-error-type              :unloadable-entity})

(mr/def ::error
  "The error of one entity file, at its `/`-separated `file` path relative to the export directory."
  [:map {:closed true}
   [:rule_id ::rule-id]
   [:file    :string]
   [:message :string]
   [:detail  [:maybe :string]]])

(mr/def ::lint
  "The number of entity `files` of an export directory, and their `errors`."
  [:map {:closed true}
   [:files  nat-int?]
   [:errors [:sequential ::error]]])

(mu/defn- file-error :- ::error
  "The error of the entity file at `file` from its serialization error `e`, with what the schema rejects, or why the
  file does not read, as its `:detail`."
  [file :- :string
   e    :- (ms/InstanceOfClass Exception)]
  {:rule_id (error-type->rule-id (serialization/error-type e))
   :file    file
   :message (ex-message e)
   :detail  (if-let [schema-errors (:error (ex-data e))]
              (json/encode schema-errors)
              (some-> (ex-cause e) ex-message))})

(mr/def ::ingestion
  "A [[v2.ingest/Ingestable]]."
  [:fn {:error/message "an ingestion"} #(satisfies? v2.ingest/Ingestable %)])

(defn entity-keys
  "The `[model ref]` keys of the entities that `ingestion` reads from entity files."
  [ingestion]
  (filterv #(v2.ingest/ingest-path ingestion %) (v2.ingest/ingest-list ingestion)))

(mu/defn file-errors :- [:sequential ::error]
  "The error of an entity file of `ingestion` for each of the serialization errors `errors`, sorted by file."
  [ingestion :- ::ingestion
   errors    :- [:sequential (ms/InstanceOfClass Exception)]]
  (let [file (fn [e]
               (let [{:keys [file model id]} (ex-data e)]
                 (or file (v2.ingest/ingest-path ingestion [model id]))))]
    (into [] (map #(file-error (file %) %)) (sort-by file errors))))

(mu/defn lint-dir :- ::lint
  "The number of entity `:files` under the export directory `root-dir`, and their `:errors`, sorted by file: those of
  the files its ingestion fails to read, and those [[serialization/lint-all]] finds in the others."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [ingestion     (v2.ingest/ingest-yaml root-dir)
        ks            (entity-keys ingestion)
        ingest-errors (v2.ingest/ingest-errors ingestion)]
    {:files  (+ (count ks) (count ingest-errors))
     :errors (file-errors ingestion (concat ingest-errors
                                            (serialization/lint-all ks #(v2.ingest/ingest-many ingestion %))))}))
