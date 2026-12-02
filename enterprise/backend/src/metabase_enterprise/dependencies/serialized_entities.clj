(ns metabase-enterprise.dependencies.serialized-entities
  "The YAML of the rows remote sync syncs, as the serialized entity job last exported it, and the drain that makes it
  current."
  (:require
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.models.serialized-entity :as models.serialized-entity]
   [metabase-enterprise.dependencies.task.result-metadata :as task.result-metadata]
   [metabase-enterprise.dependencies.task.serialization :as task.serialization]
   [metabase-enterprise.dependencies.task.util :as task.util]
   [metabase.cloud-migration.core :as cloud-migration]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mu/defn drain! :- :nil
  "Run the result metadata job, whose writes of cards change their YAML, and the serialized entity job until neither
  has work left, unless Metabase is in read-only mode, where their writes can't run."
  []
  (when-not (cloud-migration/read-only-mode)
    (task.util/drain! [task.result-metadata/run-batch-in-place!
                       task.serialization/run-batch-in-place!]))
  nil)

(mu/defn serialized-entities :- [:map-of ms/PositiveInt [:map {:closed true}
                                                         [:yaml      :string]
                                                         [:resources [:map-of :string :string]]
                                                         [:blob-id   :string]]]
  "The YAML, the resources by path and the git blob id of the YAML of each row of `model` that remote sync syncs, by
  primary key, for the rows whose SerializedEntity is current; call [[drain!]] first to have all of them."
  [model :- :keyword]
  (into {}
        (map (fn [{:keys [entity_id yaml resources blob_id]}]
               [entity_id {:yaml      yaml
                           :resources (or (some-> resources json/decode) {})
                           :blob-id   blob_id}]))
        (dependencies.db/fresh-serialized-entities model models.serialized-entity/current-version)))
