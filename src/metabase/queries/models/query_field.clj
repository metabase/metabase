(ns metabase.queries.models.query-field
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.serialization.spec :as serialization.spec]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/QueryField [_model] :query_field)

(derive :model/QueryField :metabase/model)
(derive :model/QueryField :hook/worktree-id)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/QueryField [_model]
  {:skip? true})

(defmethod serialization.spec/spec :model/QueryField [_model]
  nil)
