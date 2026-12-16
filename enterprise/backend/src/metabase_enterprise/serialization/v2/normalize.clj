(ns metabase-enterprise.serialization.v2.normalize
  "Normalization of an export directory: each entity file as an export writes it, by the schema of its model alone."
  (:require
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase-enterprise.serialization.v2.lint :as v2.lint]
   [metabase-enterprise.serialization.v2.schema :as v2.schema]
   [metabase.api.macros :as api.macros]
   [metabase.serialization.core :as serialization]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(defn normalize-entity
  "The keys of `entity` that an import reads, decoded by the schema of its model as the API decodes a request body, which
  drops the keys the schema does not declare, fills in defaults and normalizes queries, without what an export leaves
  out."
  [entity]
  (let [model (serialization/model-of entity)]
    (->> (serialization/external-entity model entity)
         (api.macros/decode-and-validate-params :body (serialization/schema model))
         serialization/exported-queries
         (serialization/without-defaults model))))

(mu/defn normalize-dir :- ::v2.schema/normalize-report
  "The [[v2.lint/lint-dir]] report of the export directory `root-dir`, with the `:files` of the entities that an
  import loads as an export writes them, none when the report has errors."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [report (v2.lint/lint-dir root-dir)]
    (assoc report :files (if (= :failed (:status report))
                           []
                           (let [ingestion (v2.ingest/ingest-yaml root-dir)
                                 path      #(v2.ingest/ingest-path ingestion %)]
                             (vec (for [[[model :as k] entity] (->> (filter path (v2.ingest/ingest-list ingestion))
                                                                    (sort-by path)
                                                                    (v2.ingest/ingested ingestion))
                                        entity                 (serialization/loaded-entities model [entity])]
                                    {:path    (path k)
                                     :content (serialization/entity-yaml (normalize-entity entity))})))))))
