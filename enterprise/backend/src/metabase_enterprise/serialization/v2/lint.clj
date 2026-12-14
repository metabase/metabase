(ns metabase-enterprise.serialization.v2.lint
  "Lint of an export directory: the errors of its entity files, found without loading anything."
  (:require
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.schema :as serialization.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(mu/defn lint-dir :- ::serialization.schema/lint-report
  "The [[serialization/lint-report]] of the entity files under the export directory `root-dir`: the errors of the files
  its ingestion fails to read, and those [[serialization/lint-all]] finds in the others."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [ingestion     (v2.ingest/ingest-yaml root-dir)
        path          #(v2.ingest/ingest-path ingestion %)
        ks            (filterv path (v2.ingest/ingest-list ingestion))
        ingest-errors (v2.ingest/ingest-errors ingestion)
        lint-errors   (serialization/lint-all ks #(v2.ingest/ingest-many ingestion %))]
    (serialization/lint-report (+ (count ks) (count ingest-errors))
                               (concat (map (juxt (comp :file ex-data) identity) ingest-errors)
                                       (map (juxt (comp path (juxt :model :id) ex-data) identity) lint-errors)))))
