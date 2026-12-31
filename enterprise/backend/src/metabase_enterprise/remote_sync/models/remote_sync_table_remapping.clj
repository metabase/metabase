(ns metabase-enterprise.remote-sync.models.remote-sync-table-remapping
  "A remapping: in one remote sync worktree other than the default one, a warehouse table, the replacement, stands in
  for another one of the same Database, the original. A row holds the schemas and names of both tables, not Table ids,
  so neither table needs a Table. The content of the worktree keeps referring to the original."
  (:require
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

;;; ---------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/RemoteSyncTableRemapping [_model] :remote_sync_table_remapping)

(doto :model/RemoteSyncTableRemapping
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?)
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser))

;;; ------------------------------------------------------- Hooks ------------------------------------------------------

(t2/define-before-insert :model/RemoteSyncTableRemapping
  [remapping]
  (when-not (mdb/non-default-worktree?)
    (throw (ex-info (tru "Tables can''t be remapped in the main app, only in a worktree.") {:status-code 400})))
  (when-not (driver.u/isolation-schema? (:to_schema remapping))
    (throw (ex-info (tru "The schema of a replacement table must start with {0}." driver.u/isolation-schema-prefix)
                    {:status-code 400})))
  ;; so no table is both an original and a replacement, in one worktree or in two, unless the warehouse ignores the
  ;; letter case of schema names
  (when (driver.u/isolation-schema? (:from_schema remapping))
    (throw (ex-info (tru "The schema of an original table can''t start with {0}." driver.u/isolation-schema-prefix)
                    {:status-code 400})))
  remapping)

(t2/define-before-update :model/RemoteSyncTableRemapping
  [remapping]
  (when (some #{:worktree_id :database_id :from_schema :from_table_name :to_schema :to_table_name}
              (keys (t2/changes remapping)))
    (throw (ex-info (tru "The worktree and the tables of a table remapping can''t be changed.") {:status-code 400})))
  remapping)

;;; ----------------------------------------------------- Hydration ----------------------------------------------------

(methodical/defmethod t2/model-for-automagic-hydration [:model/RemoteSyncTableRemapping :database]
  "The method below hydrates the key, without the connection details that a whole Database has."
  [_original-model _k]
  nil)

(methodical/defmethod t2/batched-hydrate [:model/RemoteSyncTableRemapping :database]
  "The id and name of the Database of each remapping."
  [_model k remappings]
  (mi/instances-with-hydrated-data
   remappings k
   #(remote-sync.db/table-remapping-databases (into [] (comp (keep :database_id) (distinct)) remappings))
   :database_id))

;;; ------------------------------------------------------ Writes ------------------------------------------------------

(mu/defn create-remote-sync-table-remappings! :- [:sequential ::remote-sync.schema/table-remapping]
  "Inserts `rows` in the current worktree, in one transaction, publishing their create event, and returns them. Creates
  no table and no Table. Throws a 400 for a row in the default worktree or in the scope of every worktree, for a
  replacement whose schema does not start with [[driver.u/isolation-schema-prefix]], and for an original whose schema
  does. A second remapping of a replacement in any worktree fails on a unique key, and so does a second
  remapping of an original in the same worktree."
  [rows :- [:sequential ::remote-sync.schema/table-remapping.create]]
  (mdb/create-batched! :model/RemoteSyncTableRemapping rows
                       {:after-create #(events/publish-event! :event/remote-sync-table-remapping-create
                                                              (events/create-event %))}))

(mu/defn delete-remote-sync-table-remappings! :- :nil
  "Deletes the remappings with `remapping-ids` in the current worktree, in one transaction, publishing their delete
  event. Keeps both tables in the warehouse."
  [remapping-ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/RemoteSyncTableRemapping remapping-ids
                       {:before-delete #(events/publish-event! :event/remote-sync-table-remapping-delete
                                                               (events/delete-event %))})
  nil)

;;; ------------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/RemoteSyncTableRemapping [_model]
  {:skip? false})
