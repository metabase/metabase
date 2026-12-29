(ns metabase-enterprise.serialization.v2.normalize
  "Normalization of an export directory."
  (:require
   [clojure.java.io :as io]
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase.serialization.core :as serialization]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(mu/defn normalize-dir!
  "Rewrites each entity file under the export directory `root-dir` that an import loads with its entity normalized by
  [[serialization/normalize-all]]. Throws the first [[serialization/read-error]],
  [[serialization/duplicate-entity-error]] or [[serialization/schema-error]]."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [ingestion (v2.ingest/ingest-yaml root-dir)
        path      #(v2.ingest/ingest-path ingestion %)
        ks        (filterv path (v2.ingest/ingest-list ingestion))]
    (when-let [e (first (v2.ingest/ingest-errors ingestion))]
      (throw e))
    (run! (fn [[k entity]]
            (spit (io/file root-dir (path k)) (serialization/entity-yaml entity)))
          (serialization/normalize-all ks #(v2.ingest/ingest-many ingestion %)))))
