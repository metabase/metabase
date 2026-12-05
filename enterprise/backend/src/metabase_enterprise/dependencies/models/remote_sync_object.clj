(ns metabase-enterprise.dependencies.models.remote-sync-object
  "The RemoteSyncObject model: the YAML each row remote sync syncs serializes to, which the remote sync object job
  exports again once a write marks it stale."
  (:require
   [clojure.set :as set]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase.app-db.copy-spec :as app-db-copy]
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

(mu/defn pending-remote-sync-objects :- [:sequential [:map {:closed true}
                                                      [:entity_type :keyword]
                                                      [:entity_id   ms/PositiveInt]
                                                      [:stale       ms/IntGreaterThanOrEqualToZero]]]
  "Up to `batch-size` RemoteSyncObjects that count a write or were exported by another version, outdated ones last,
  with the `stale` count the job clears afterwards."
  [batch-size :- ms/PositiveInt]
  (dependencies.db/pending-remote-sync-objects batch-size current-version))

(mu/defn insert-remote-sync-objects!
  "Insert a RemoteSyncObject counting one write for each of the rows of `model` with `ids`, or count one more write in
  the one it has."
  [model :- :keyword
   ids   :- [:set ms/PositiveInt]]
  (dependencies.db/upsert-remote-sync-objects-stale! model ids))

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

(mu/defn delete-remote-sync-objects!
  "Delete the RemoteSyncObjects of the rows of `model` with `ids`."
  [model :- :keyword
   ids   :- [:sequential ms/PositiveInt]]
  (dependencies.db/delete-remote-sync-objects! model ids)
  nil)

(mu/defn delete-unexported-remote-sync-objects!
  "Delete the RemoteSyncObjects of the rows of the models that are not among `models`."
  [models :- [:sequential :keyword]]
  (dependencies.db/delete-unexported-remote-sync-objects! models))

(mu/defn mark-remote-sync-objects-stale!
  "Count one more write, with fresh attempts, in the RemoteSyncObjects of the rows `model->ids`, and insert the missing
  ones of the rows that remote sync syncs, so that the job exports the synced rows again and deletes the
  RemoteSyncObjects of the others."
  [model->ids :- [:map-of :keyword [:set ms/PositiveInt]]]
  (doseq [[model ids] model->ids
          :let        [synced   (dependencies.db/synced-remote-sync-object-ids model ids)
                       unsynced (set/difference ids synced)]]
    (when (seq synced)
      (dependencies.db/upsert-remote-sync-objects-stale! model synced))
    (when (seq unsynced)
      (dependencies.db/mark-remote-sync-objects-stale! model unsynced))))

(mu/defn mark-all-remote-sync-objects-stale!
  "Mark every RemoteSyncObject stale, so the job exports every row again."
  []
  (dependencies.db/mark-all-remote-sync-objects-stale!))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/RemoteSyncObject [_model]
  {:skip? true})
