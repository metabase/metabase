(ns metabase-enterprise.table-remapping.models.table-remapping-field
  "A column of the copy of a warehouse table that SQL run in a remote sync worktree reads instead of the table."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/TableRemappingField [_model] :table_remapping_field)

(derive :model/TableRemappingField :metabase/model)

(defmethod app-db-copy/spec :model/TableRemappingField [_model]
  {:skip? true})
