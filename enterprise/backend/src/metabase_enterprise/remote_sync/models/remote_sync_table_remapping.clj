(ns metabase-enterprise.remote-sync.models.remote-sync-table-remapping
  "A remapping: in one remote sync worktree other than the default one, a Table, the replacement, stands in for another,
  the original. Runs in that worktree of transforms that target the original write to the replacement, and the content
  of that worktree refers to the replacement."
  (:require
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.models.interface :as mi]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Model setup ----------------------------------------------------

(methodical/defmethod t2/table-name :model/RemoteSyncTableRemapping [_model] :remote_sync_table_remapping)

(doto :model/RemoteSyncTableRemapping
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?)
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser))

;; `metabase.cmd.copy` copies the table by its name, in every edition
(defmethod app-db-copy/spec :model/RemoteSyncTableRemapping [_model]
  {:skip? true})

;;; ----------------------------------------------------- Hooks ------------------------------------------------------

(t2/define-before-insert :model/RemoteSyncTableRemapping
  [{from-table-id :from_table_id, to-table-id :to_table_id, :as remapping}]
  (when-not (mdb/non-default-worktree?)
    (throw (ex-info (tru "Tables can''t be remapped in the main app, only in a worktree.") {:status-code 400})))
  (when (= from-table-id to-table-id)
    (throw (ex-info (tru "A table can''t replace itself.") {:status-code 400})))
  remapping)

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(mu/defn create-remote-sync-table-remapping! :- ::remote-sync.schema/table-remapping
  "Inserts `new-remapping` in the current worktree and returns it. Doesn't change the ids in the content of the
  worktree. Throws a 400 in the default worktree, when both Tables are the same, and when one of them is already in a
  remapping of the worktree."
  [new-remapping :- ::remote-sync.schema/table-remapping.create]
  (when (remote-sync.db/table-remapping-exists? ((juxt :from_table_id :to_table_id) new-remapping))
    (throw (ex-info (tru "A table can''t be in two remappings of one worktree.") {:status-code 400})))
  (remote-sync.db/insert-table-remapping! new-remapping))

(mu/defn delete-remote-sync-table-remapping! :- :nil
  "Deletes the remapping with `remapping-id` in the current worktree. Keeps the rows of both Tables, and doesn't change
  the ids in the content of the worktree."
  [remapping-id :- ms/PositiveInt]
  (remote-sync.db/delete-table-remapping! remapping-id))
