(ns metabase-enterprise.dependencies.serialized-entities
  "The YAML of the rows remote sync syncs, as the serialized entity job last exported it, and the drain that makes it
  current."
  (:require
   [metabase-enterprise.dependencies.serialization :as deps.serialization]
   [metabase-enterprise.dependencies.task.result-metadata :as task.result-metadata]
   [metabase-enterprise.dependencies.task.serialization :as task.serialization]
   [metabase-enterprise.dependencies.task.util :as task.util]
   [metabase.cloud-migration.core :as cloud-migration]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn drain! :- :nil
  "Run the result metadata job, whose writes of cards change their YAML, and the serialized entity job until neither
  has work left, unless Metabase is in read-only mode, where their writes can't run."
  []
  (when-not (cloud-migration/read-only-mode)
    (task.util/drain! [task.result-metadata/run-batch-in-place!
                       task.serialization/run-batch-in-place!]))
  nil)

(mu/defn serialized-entities :- [:sequential :map]
  "Each row of `model` that remote sync syncs, in primary key order, with its primary key and `columns`, and the git
  blob ids of the YAML and the resources by path of its entity, with the YAML and resources of those whose
  SerializedEntity is not current, which it exports, and which [[drain!]] beforehand makes few."
  [model   :- :keyword
   columns :- [:sequential :keyword]]
  (deps.serialization/synced-serialized-entities model columns))

(mu/defn serialized-contents :- [:map-of :int :map]
  "The YAML and resources of the entities of the rows of `model` that `id->blob-ids` maps from their id to the
  `{:blob-id :resource-blob-ids}` [[serialized-entities]] gave them, throwing when one was exported again since."
  [model        :- :keyword
   id->blob-ids :- [:map-of :int :map]]
  (deps.serialization/serialized-contents model id->blob-ids))
