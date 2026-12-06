(ns metabase-enterprise.dependencies.models.result-metadata-status
  "The ResultMetadataStatus model: one status per MBQL card, marked stale by the writes its result metadata reads."
  (:require
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.schema :as dependencies.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/ResultMetadataStatus [_model] :result_metadata_status)

(derive :model/ResultMetadataStatus :metabase/model)
(derive :model/ResultMetadataStatus :hook/worktree-id)

(t2/deftransforms :model/ResultMetadataStatus
  {:entity_type mi/transform-keyword})

(def current-result-metadata-version
  "Current version of the result metadata logic. Increment it when the logic changes, so the job processes every
  entity again.

  Version history:
  - 1: Initial version"
  1)

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(def scope-columns
  "The columns of a Card that decide whether the job re-derives its result metadata."
  #{:query_type :creator_id})

(mu/defn- card-entities :- [:sequential ::dependencies.schema/status-entity]
  "The Cards with `card-ids` as the entities of their statuses, in order of their ids."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mapv (fn [id] {:entity_type "card" :entity_id id}) (sort card-ids)))

(mu/defn delete-result-metadata-statuses! :- :nil
  "Delete the ResultMetadataStatuses of `entities`."
  [entities :- [:sequential ::dependencies.schema/status-entity]]
  (dependencies.db/delete-statuses! :model/ResultMetadataStatus entities)
  nil)

(mu/defn refresh-result-metadata-statuses! :- :nil
  "Insert a ResultMetadataStatus counting one write for each of the Cards with `card-ids` whose result metadata the job
  re-derives, or count one more write in the one it has, and delete those of the other Cards."
  [card-ids :- [:set ::lib.schema.id/card]]
  (when (seq card-ids)
    (let [derived (dependencies.db/result-metadata-card-ids (vec card-ids))]
      (dependencies.db/insert-statuses! :model/ResultMetadataStatus {:analysis_version 0} (card-entities (vec derived)))
      (delete-result-metadata-statuses! (card-entities (vec (remove derived card-ids))))))
  nil)

(mu/defn sync-result-metadata-statuses! :- :nil
  "Delete the ResultMetadataStatuses of the Cards that are deleted, native or created by Metabase itself, and insert
  one counting a write for each MBQL card that Metabase did not create itself and that has none, a range of ids at a
  time."
  []
  (doseq [page (dependencies.db/result-metadata-status-pages)]
    (delete-result-metadata-statuses! (dependencies.db/removed-result-metadata-statuses page))
    (dependencies.db/insert-statuses! :model/ResultMetadataStatus {:analysis_version 0}
                                      (dependencies.db/missing-result-metadata-statuses page)))
  nil)

(mu/defn mark-result-metadata-statuses-stale!
  "Mark the ResultMetadataStatuses of the entities `type->ids` stale, so the result metadata job re-derives them."
  [type->ids :- ::dependencies.schema/type->ids]
  (dependencies.db/mark-result-metadata-statuses-stale! type->ids))

(mu/defn mark-dependents-result-metadata-statuses-stale!
  "Mark the ResultMetadataStatuses of the entities directly depending on the entities `entity-type` `entity-ids` stale."
  [entity-type :- ::dependencies.schema/entity-type
   entity-ids  :- [:set ms/PositiveInt]]
  (dependencies.db/mark-dependents-result-metadata-statuses-stale! entity-type entity-ids))

(mu/defn record-result-metadata-failure! :- :boolean
  "Record that the result metadata job failed to re-derive the Card with `card-id`, giving up on it until a write
  changes it once it failed `max-failures` times in a row, returning whether it gave up."
  [card-id      :- ::lib.schema.id/card
   max-failures :- ms/PositiveInt]
  (dependencies.db/record-result-metadata-failure! card-id max-failures))

(mu/defn clear-result-metadata-statuses!
  "Record that the result metadata job re-derived the Cards whose ids are the keys of `id->stale` with the logic of
  `current-version`, clearing each `stale` count unless a write raised it."
  [id->stale       :- [:map-of ::lib.schema.id/card ms/IntGreaterThanOrEqualToZero]
   current-version :- ms/PositiveInt]
  (dependencies.db/clear-result-metadata-statuses! id->stale current-version))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/ResultMetadataStatus [_model]
  {:skip? true})
