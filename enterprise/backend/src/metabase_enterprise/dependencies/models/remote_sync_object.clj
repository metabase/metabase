(ns metabase-enterprise.dependencies.models.remote-sync-object
  "The RemoteSyncObject model: the YAML each row remote sync syncs serializes to, which the remote sync object job
  exports again once a write marks it stale."
  (:require
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.schema :as dependencies.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/RemoteSyncObject [_model] :remote_sync_object)

(derive :model/RemoteSyncObject :metabase/model)
(derive :model/RemoteSyncObject :hook/worktree-id)

(def ^:private transform-model-name
  "Transform for the name of a model, `Card` for `:model/Card`."
  {:in  name
   :out #(keyword "model" %)})

(t2/deftransforms :model/RemoteSyncObject
  {:entity_type transform-model-name})

(def current-version
  "The version of the export that a RemoteSyncObject must have been exported by to be current: the running Metabase
  version, and outside production also the time this namespace loaded, since there the export code changes without it."
  (cond-> config/mb-version-string
    (not config/is-prod?) (str " " (u/now-epoch-ms))))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn store-remote-sync-objects!
  "Store what the job exported of the rows of `model`, `id->columns`, clearing the `stale` count `id->stale` gives each
  row unless a write raised it."
  [model       :- :keyword
   id->columns :- [:map-of ms/PositiveInt :map]
   id->stale   :- [:map-of ms/PositiveInt ms/IntGreaterThanOrEqualToZero]]
  (dependencies.db/store-remote-sync-objects! model id->columns id->stale current-version))

(mu/defn record-remote-sync-object-failure! :- :boolean
  "Record that the job failed to export the row of `model` with `id`, giving up on it until a write changes it once it
  failed `max-failures` times in a row, returning whether it gave up."
  [model        :- :keyword
   id           :- ms/PositiveInt
   max-failures :- ms/PositiveInt]
  (dependencies.db/record-remote-sync-object-failure! model id max-failures))

(mu/defn delete-remote-sync-objects! :- :nil
  "Delete the RemoteSyncObjects of `entities`."
  [entities :- [:sequential ::dependencies.schema/status-entity]]
  (dependencies.db/delete-statuses! :model/RemoteSyncObject entities)
  nil)

(mu/defn sync-remote-sync-objects! :- :nil
  "Delete the RemoteSyncObjects of the rows of `models` that are deleted or no longer synced, and insert one counting a
  write for each row of those models that remote sync syncs without one, a model at a time."
  [models :- [:sequential :keyword]]
  (doseq [model models]
    (delete-remote-sync-objects! (dependencies.db/removed-remote-sync-objects model))
    (dependencies.db/insert-statuses! :model/RemoteSyncObject {} (dependencies.db/missing-remote-sync-objects model)))
  nil)

(mu/defn mark-remote-sync-objects-stale! :- :nil
  "Count one more write, with fresh attempts, in the RemoteSyncObjects of those of the rows `model->ids` that remote
  sync syncs, inserting those missing, so the job exports them again, and delete those of the other rows, which are
  deleted or no longer synced."
  [model->ids :- [:map-of :keyword [:set ms/PositiveInt]]]
  (doseq [[model ids] model->ids
          :let        [synced   (dependencies.db/synced-row-ids model ids)
                       entities (fn [ids] (mapv (fn [id] {:entity_type (name model) :entity_id id}) (sort ids)))]]
    (dependencies.db/insert-statuses! :model/RemoteSyncObject {} (entities synced))
    (delete-remote-sync-objects! (entities (remove synced ids))))
  nil)

(mu/defn mark-all-remote-sync-objects-stale! :- :nil
  "Count one more write, with fresh attempts, in every RemoteSyncObject of every worktree, so the job exports every row
  again, a page of them at a time, since the rows whose names exports refer to are shared by all worktrees."
  []
  (mdb/with-all-worktrees-scope
    (run! dependencies.db/mark-remote-sync-object-page-stale! (dependencies.db/remote-sync-object-id-pages)))
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/RemoteSyncObject [_model]
  {:skip? true})
