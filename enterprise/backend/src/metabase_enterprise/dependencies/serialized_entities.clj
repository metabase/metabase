(ns metabase-enterprise.dependencies.serialized-entities
  "The YAML of the rows remote sync syncs, as the serialized entity job last exported it, and the drain that makes it
  current."
  (:require
   [metabase-enterprise.dependencies.serialization :as deps.serialization]
   [metabase-enterprise.dependencies.task.result-metadata :as task.result-metadata]
   [metabase-enterprise.dependencies.task.serialization :as task.serialization]
   [metabase-enterprise.dependencies.task.util :as task.util]
   [metabase.cloud-migration.core :as cloud-migration]
   [metabase.util.malli :as mu]
   [metabase.util.namespaces :as shared.ns]))

(set! *warn-on-reflection* true)

(shared.ns/import-fns
 [deps.serialization
  changed-exception?
  serialized-entities
  serialized-contents])

(mu/defn drain! :- :nil
  "Run the result metadata job, whose writes of cards change their YAML, and the serialized entity job until neither
  has work left, one is disabled or the drain's time limit passed, leaving the rows still stale to
  [[serialized-entities]], which exports them in place, unless Metabase is in read-only mode, where their writes can't
  run."
  []
  (when-not (cloud-migration/read-only-mode)
    (task.util/drain! [task.result-metadata/run-batch-in-place!
                       task.serialization/run-batch-in-place!]))
  nil)
