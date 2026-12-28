(ns metabase-enterprise.remote-sync.models.remote-sync-table-remapping
  "A remapping: in one remote sync worktree other than the default one, a Table, the replacement, stands in for another,
  the original. Runs in that worktree of transforms that target the original write to the replacement, and queries that
  run there read the replacement. The content of the worktree keeps the id of the original."
  (:require
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.models.interface :as mi]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

;;; ---------------------------------------------------- Definition ----------------------------------------------------

(methodical/defmethod t2/table-name :model/RemoteSyncTableRemapping [_model] :remote_sync_table_remapping)

(doto :model/RemoteSyncTableRemapping
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?)
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser))

;;; ------------------------------------------------------- Hooks -------------------------------------------------------

(t2/define-before-insert :model/RemoteSyncTableRemapping
  [{from-table-id :from_table_id, to-table-id :to_table_id, :as remapping}]
  (when-not (mdb/non-default-worktree?)
    (throw (ex-info (tru "Tables can''t be remapped in the main app, only in a worktree.") {:status-code 400})))
  (when (= from-table-id to-table-id)
    (throw (ex-info (tru "A table can''t replace itself.") {:status-code 400})))
  remapping)

;;; ------------------------------------------------------ Writes -------------------------------------------------------

(defn- check-table-remappings
  "Throw unless the remappings `rows` satisfy this rule:

  - no Table of a row is in another row, or in a remapping that the current worktree has already"
  [rows]
  (let [table-ids (into [] (mapcat (comp distinct (juxt :from_table_id :to_table_id))) rows)]
    (when (or (not (apply distinct? table-ids))
              (remote-sync.db/table-remapping-exists? table-ids))
      (throw (ex-info (tru "A table can''t be in two remappings of one worktree.") {:status-code 400})))))

(mu/defn create-remote-sync-table-remappings! :- [:sequential ::remote-sync.schema/table-remapping]
  "Inserts `rows` in the current worktree, in one transaction, and returns them. Doesn't change the ids in the content
  of the worktree. Throws a 400 in the default worktree, when both Tables of a row are the same, and when a Table is
  in two remappings of the worktree. Checks that first without a lock, and again under a cluster lock, so that two
  calls at the same time can't both store a Table."
  [rows :- [:sequential ::remote-sync.schema/table-remapping.create]]
  (check-table-remappings rows)
  (cluster-lock/with-cluster-lock ::create
    (mdb/create-batched! :model/RemoteSyncTableRemapping rows
                         {:before-create (fn [rows]
                                           (check-table-remappings rows)
                                           nil)})))

(mu/defn delete-remote-sync-table-remappings! :- :nil
  "Deletes the remappings with `remapping-ids` in the current worktree, in one transaction. Keeps the rows of both
  Tables, and doesn't change the ids in the content of the worktree."
  [remapping-ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/RemoteSyncTableRemapping remapping-ids {})
  nil)

;;; ------------------------------------------------------- Specs -------------------------------------------------------

(defmethod app-db-copy/spec :model/RemoteSyncTableRemapping [_model]
  {:skip? false})
