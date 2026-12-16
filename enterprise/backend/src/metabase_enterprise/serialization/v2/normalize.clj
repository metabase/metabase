(ns metabase-enterprise.serialization.v2.normalize
  "Normalization of an export directory."
  (:require
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase-enterprise.serialization.v2.lint :as v2.lint]
   [metabase-enterprise.serialization.v2.schema :as v2.schema]
   [metabase.serialization.core :as serialization]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(mu/defn normalize-dir :- ::v2.schema/normalize-report
  "The [[v2.lint/lint-dir]] report of the export directory `root-dir`, with the `:files` of the entities that an
  import loads as an export writes them, none when the report has errors."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [report (v2.lint/lint-dir root-dir)]
    (assoc report :files (if (= :failed (:status report))
                           []
                           (let [ingestion (v2.ingest/ingest-yaml root-dir)
                                 path      #(v2.ingest/ingest-path ingestion %)
                                 ks        (sort-by path (filter path (v2.ingest/ingest-list ingestion)))]
                             (into []
                                   (map (fn [[k entity]] {:path (path k) :content (serialization/entity-yaml entity)}))
                                   (serialization/normalize-all ks #(v2.ingest/ingest-many ingestion %))))))))
