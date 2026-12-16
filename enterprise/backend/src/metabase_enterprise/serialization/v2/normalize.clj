(ns metabase-enterprise.serialization.v2.normalize
  "Normalization of an export directory."
  (:require
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase-enterprise.serialization.v2.schema :as v2.schema]
   [metabase.serialization.core :as serialization]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(mu/defn normalize-dir :- ::v2.schema/normalized-files
  "The `:files` of the entities under the export directory `root-dir` that an import loads, as an export writes them.
  Throws the first [[serialization/read-error]] or [[serialization/schema-error]]."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [ingestion (v2.ingest/ingest-yaml root-dir)
        path      #(v2.ingest/ingest-path ingestion %)
        ks        (sort-by path (filter path (v2.ingest/ingest-list ingestion)))]
    (when-let [e (first (v2.ingest/ingest-errors ingestion))]
      (throw e))
    {:files (into []
                  (map (fn [[k entity]] {:path (path k) :content (serialization/entity-yaml entity)}))
                  (serialization/normalize-all ks #(v2.ingest/ingest-many ingestion %)))}))
