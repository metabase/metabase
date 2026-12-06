(ns metabase-enterprise.dependencies.models.dependency-status
  (:require
   [metabase-enterprise.dependencies.calculation :as deps.calculation]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.dependency-types :as deps.dependency-types]
   [metabase-enterprise.dependencies.models.dependency :as models.dependency]
   [metabase-enterprise.dependencies.schema :as dependencies.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/DependencyStatus [_model] :dependency_status)

(derive :model/DependencyStatus :metabase/model)
(derive :model/DependencyStatus :hook/worktree-id)

(t2/deftransforms :model/DependencyStatus
  {:entity_type mi/transform-keyword})

(mu/defn has-pending-entities? :- :boolean
  "Returns true if there are any entities whose dependencies are stale or computed by an older analysis, and that the
  job has not given up on."
  []
  (boolean (seq (dependencies.db/pending-dependency-statuses (deps.calculation/computed-types)
                                                             1
                                                             models.dependency/current-dependency-analysis-version
                                                             {}))))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn add-statuses! :- :nil
  "Insert a DependencyStatus counting one write for each of the entities `type->ids` of a type the job computes, or
  count one more write in the one it has."
  [type->ids :- ::dependencies.schema/type->ids]
  (dependencies.db/insert-statuses! :model/DependencyStatus {:analysis_version 0}
                                    (for [entity-type (deps.calculation/computed-types)
                                          id          (sort (get type->ids entity-type))]
                                      {:entity_type (name entity-type) :entity_id id})))

(mu/defn delete-statuses! :- :nil
  "Delete the DependencyStatuses of `entities`, with the Dependencies from those of a type the job computes, in one
  transaction."
  [entities :- [:sequential ::dependencies.schema/status-entity]]
  (when (seq entities)
    (let [computed (into #{} (map name) (deps.calculation/computed-types))]
      (t2/with-transaction [_]
        (models.dependency/delete-dependencies-for-entities! (filterv (comp computed :entity_type) entities))
        (dependencies.db/delete-statuses! :model/DependencyStatus entities))))
  nil)

(mu/defn sync-statuses! :- :nil
  "Delete the DependencyStatuses of the deleted entities of the types the job computes, with the Dependencies from
  them, and insert one counting a write for each entity of those types without one, a range of ids at a time."
  []
  (doseq [entity-type (deps.calculation/computed-types)
          page        (dependencies.db/dependency-status-pages entity-type)]
    (delete-statuses! (dependencies.db/removed-dependency-statuses entity-type page))
    (dependencies.db/insert-statuses! :model/DependencyStatus {:analysis_version 0}
                                      (dependencies.db/missing-dependency-statuses entity-type page)))
  nil)

(mu/defn clear-statuses!
  "Record that the dependency job computed the dependencies of the entities `entity-type` whose ids are the keys of
  `id->stale`, clearing each `stale` count unless a write raised it."
  [entity-type :- ::deps.dependency-types/dependency-types
   id->stale   :- [:map-of ms/PositiveInt ms/IntGreaterThanOrEqualToZero]]
  (dependencies.db/clear-dependency-statuses! entity-type id->stale models.dependency/current-dependency-analysis-version))

(mu/defn mark-dependency-statuses-stale!
  "Mark the DependencyStatuses of the entities `type->ids` stale, so the dependency job computes their dependencies
  again."
  [type->ids :- ::dependencies.schema/type->ids]
  (dependencies.db/mark-dependency-statuses-stale! type->ids))

(mu/defn mark-data-app-dependency-statuses-stale!
  "Mark the DependencyStatuses of the DataApps whose resource collection is one of the Collections with
  `collection-ids` stale, in one UPDATE for each partition of them."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (dependencies.db/mark-data-app-dependency-statuses-stale! collection-ids))

(mu/defn record-dependency-failure! :- :boolean
  "Record that the dependency job failed to compute the dependencies of the entity `entity-type` `entity-id`, giving up on it until a write changes it once it failed
  `max-failures` times in a row, returning whether it gave up."
  [entity-type  :- ::dependencies.schema/entity-type
   entity-id    :- ms/PositiveInt
   max-failures :- ms/PositiveInt]
  (dependencies.db/record-dependency-failure! entity-type entity-id max-failures))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/DependencyStatus [_model]
  {:skip? true})
