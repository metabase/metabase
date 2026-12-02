(ns metabase-enterprise.dependencies.models.serialized-entity
  "The SerializedEntity model: the YAML each row remote sync syncs serializes to, which the serialized entity job
  exports again once a write marks it stale."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.config.core :as config]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/SerializedEntity [_model] :serialized_entity)

(derive :model/SerializedEntity :metabase/model)
(derive :model/SerializedEntity :hook/worktree-id)

(def current-version
  "The version of the export that a SerializedEntity must have been exported by to be current: the running Metabase
  version, and outside production also the time the JVM started, since there the export code changes without it."
  (cond-> config/mb-version-string
    (not config/is-prod?) (str " " (System/currentTimeMillis))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/SerializedEntity [_model]
  {:skip? true})
