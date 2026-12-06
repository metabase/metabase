(ns metabase-enterprise.dependencies.models.analysis-finding-status
  "The AnalysisFindingStatus model: one status per analyzable entity, marked stale by the writes the analysis reads."
  (:require
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.dependency-types :as deps.dependency-types]
   [metabase-enterprise.dependencies.schema :as dependencies.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/AnalysisFindingStatus [_model] :analysis_finding_status)

(derive :model/AnalysisFindingStatus :metabase/model)
(derive :model/AnalysisFindingStatus :hook/worktree-id)

(t2/deftransforms :model/AnalysisFindingStatus
  {:entity_type mi/transform-keyword})

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn add-analysis-finding-statuses! :- :nil
  "Insert an AnalysisFindingStatus counting one write for each of the entities `type->ids` of one of `entity-types`, or
  count one more write in the one it has."
  [entity-types :- [:sequential ::deps.dependency-types/dependency-types]
   type->ids    :- ::dependencies.schema/type->ids]
  (dependencies.db/insert-statuses! :model/AnalysisFindingStatus {:analysis_version 0}
                                    (for [entity-type entity-types
                                          id          (sort (get type->ids entity-type))]
                                      {:entity_type (name entity-type) :entity_id id})))

(mu/defn delete-analysis-finding-statuses! :- :nil
  "Delete the AnalysisFindingStatuses of `entities`."
  [entities :- [:sequential ::dependencies.schema/status-entity]]
  (dependencies.db/delete-statuses! :model/AnalysisFindingStatus entities)
  nil)

(mu/defn sync-analysis-finding-statuses! :- :nil
  "Delete the AnalysisFindingStatuses of the deleted entities of `entity-types`, and insert one counting a write for
  each entity of those types without one, a range of ids at a time."
  [entity-types :- [:sequential ::deps.dependency-types/dependency-types]]
  (doseq [entity-type entity-types
          page        (dependencies.db/analysis-finding-status-pages entity-type)]
    (delete-analysis-finding-statuses! (dependencies.db/removed-analysis-finding-statuses entity-type page))
    (dependencies.db/insert-statuses! :model/AnalysisFindingStatus {:analysis_version 0}
                                      (dependencies.db/missing-analysis-finding-statuses entity-type page)))
  nil)

(mu/defn mark-analysis-finding-statuses-stale!
  "Mark the AnalysisFindingStatuses of the entities `type->ids` stale, so the analysis job analyzes them again."
  [type->ids :- ::dependencies.schema/type->ids]
  (dependencies.db/mark-analysis-finding-statuses-stale! type->ids))

(mu/defn mark-dependents-analysis-finding-statuses-stale!
  "Mark the AnalysisFindingStatuses of the entities directly depending on the entities `entity-type` `entity-ids`
  stale."
  [entity-type :- ::dependencies.schema/entity-type
   entity-ids  :- [:set ms/PositiveInt]]
  (dependencies.db/mark-dependents-analysis-finding-statuses-stale! entity-type entity-ids))

(mu/defn record-analysis-finding-failure! :- :boolean
  "Record that the analysis job failed to analyze the entity `entity-type` `entity-id`, giving up on it until a write changes it once it failed
  `max-failures` times in a row, returning whether it gave up."
  [entity-type  :- ::dependencies.schema/entity-type
   entity-id    :- ms/PositiveInt
   max-failures :- ms/PositiveInt]
  (dependencies.db/record-analysis-finding-failure! entity-type entity-id max-failures))

(mu/defn clear-analysis-finding-statuses!
  "Record that the analysis job analyzed the entities `entity-type` whose ids are the keys of `id->stale` with the
  analysis of `current-version`, clearing each `stale` count unless a write raised it."
  [entity-type     :- ::dependencies.schema/entity-type
   id->stale       :- [:map-of ms/PositiveInt ms/IntGreaterThanOrEqualToZero]
   current-version :- ms/PositiveInt]
  (dependencies.db/clear-analysis-finding-statuses! entity-type id->stale current-version))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/AnalysisFindingStatus [_model]
  {:skip? true})
