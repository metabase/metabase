(ns metabase.change-log.models.change-log
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.serialization.spec :as serialization.spec]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/ChangeLog [_model] :change_log)

(doto :model/ChangeLog
  (derive :metabase/model)
  (derive :hook/worktree-id))

(defmethod app-db-copy/spec :model/ChangeLog [_model]
  {:skip? true})

(defmethod serialization.spec/spec :model/ChangeLog [_model]
  nil)
