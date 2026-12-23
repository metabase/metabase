(ns metabase-enterprise.table-remapping.models.table-remapping
  "The copy of a warehouse table that SQL run in a remote sync worktree reads instead of the table."
  (:require
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase-enterprise.table-remapping.schema :as table-remapping.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.util.malli :as mu]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/TableRemapping [_model] :table_remapping)

(doto :model/TableRemapping
  (derive :metabase/model)
  (derive :hook/worktree-id))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(mu/defn create-table-remapping! :- :nil
  "Insert the TableRemapping `row` in the current worktree."
  [row :- ::table-remapping.schema/table-remapping.create]
  (table-remapping.db/insert-remapping! row)
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableRemapping [_model]
  {:skip? true})
