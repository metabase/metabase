(ns metabase-enterprise.remote-sync.models.remote-sync-table-remapping
  "A remapping: in one remote sync worktree other than the default one, a warehouse table, the replacement, stands in
  for another one of the same Database, the original. A row holds the schemas and names of both tables, not Table ids,
  so neither table needs a Table. The content of the worktree keeps referring to the original."
  (:require
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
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
  (when (= ((juxt :from_schema :from_table_name) remapping) ((juxt :to_schema :to_table_name) remapping))
    (throw (ex-info (tru "A table can''t replace itself.") {:status-code 400})))
  (when-not (driver.u/workspace-isolated-schema? (:to_schema remapping))
    (throw (ex-info (tru "A replacement table must be in a schema that sync leaves out.") {:status-code 400})))
  ;; so no table is an original in one worktree and a replacement in another
  (when (driver.u/workspace-isolated-schema? (:from_schema remapping))
    (throw (ex-info (tru "An original table can''t be in a schema that sync leaves out.") {:status-code 400})))
  remapping)

(t2/define-before-update :model/RemoteSyncTableRemapping
  [_remapping]
  (throw (ex-info (tru "A table remapping can''t be changed.") {:status-code 400})))

;;; ------------------------------------------------------ Writes ------------------------------------------------------

(mu/defn- table-names :- [:sequential ::remote-sync.schema/table-name]
  "The original and the replacement of `row`, once when they are the same table."
  [row :- ::remote-sync.schema/table-remapping.create]
  (distinct [{:database_id (:database_id row) :schema (:from_schema row) :name (:from_table_name row)}
             {:database_id (:database_id row) :schema (:to_schema row) :name (:to_table_name row)}]))

(mu/defn- check-table-remappings :- :nil
  "Throw unless the remappings `rows` satisfy these rules:

  - no table of a row is in another row
  - no table of a row is the original of a remapping that the current worktree has already
  - no table of a row is the replacement of a remapping of any worktree"
  [rows :- [:sequential ::remote-sync.schema/table-remapping.create]]
  (when-let [names (some-> (seq (mapcat table-names rows)) vec)]
    (when (or (not (apply distinct? names))
              (remote-sync.db/table-remapping-of-original-exists? names)
              (remote-sync.db/table-remapping-of-replacement-exists? names))
      (throw (ex-info (tru "A table can''t be in two remappings.") {:status-code 400})))))

(mu/defn create-remote-sync-table-remappings! :- [:sequential ::remote-sync.schema/table-remapping]
  "Inserts `rows` in the current worktree, in one transaction, and returns them. Creates no table and no Table. Throws a
  400 in the default worktree, when both tables of a row are the same, when the schema of a replacement is not one that
  sync leaves out or the schema of an original is one, when a table is in two rows or is already an
  original in the worktree, and when a table is a replacement in any worktree. Checks the last two first without a
  lock, and again under a cluster lock, so that two calls at the same time can't both store a remapping of one table."
  [rows :- [:sequential ::remote-sync.schema/table-remapping.create]]
  (check-table-remappings rows)
  (cluster-lock/with-cluster-lock ::create
    (mdb/create-batched! :model/RemoteSyncTableRemapping rows
                         {:before-create (fn [rows]
                                           (check-table-remappings rows)
                                           nil)})))

(mu/defn delete-remote-sync-table-remappings! :- :nil
  "Deletes the remappings with `remapping-ids` in the current worktree, in one transaction. Keeps both
  tables in the warehouse."
  [remapping-ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/RemoteSyncTableRemapping remapping-ids {})
  nil)

;;; ------------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/RemoteSyncTableRemapping [_model]
  {:skip? false})
