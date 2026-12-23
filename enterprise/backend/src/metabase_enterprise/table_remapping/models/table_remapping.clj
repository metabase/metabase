(ns metabase-enterprise.table-remapping.models.table-remapping
  "The copy of a warehouse table that SQL run in a remote sync worktree reads instead of the table."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/TableRemapping [_model] :table_remapping)

(doto :model/TableRemapping
  (derive :metabase/model)
  (derive :hook/worktree-id))

(defmethod app-db-copy/spec :model/TableRemapping [_model]
  {:skip? true})
