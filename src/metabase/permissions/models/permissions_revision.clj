(ns metabase.permissions.models.permissions-revision
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.models.interface :as mi]
   [metabase.permissions.db :as permissions.db]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/PermissionsRevision [_model] :permissions_revision)

(doto :model/PermissionsRevision
  (derive :metabase/model)
  (derive :hook/created-at-timestamped?))

(t2/deftransforms :model/PermissionsRevision
  {:before mi/transform-json
   :after  mi/transform-json})

(t2/define-before-update :model/PermissionsRevision
  [_]
  (throw (ex-info (tru "You cannot update a PermissionsRevision!") {:status-code 400})))

(defn latest-id
  "Return the ID of the newest `PermissionsRevision`, or zero if none have been made yet. (This is used by the
  permissions graph update logic that checks for changes since the original graph was fetched)."
  []
  (or (permissions.db/latest-permissions-revision-id)
      0))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn create-permissions-revisions!
  "Insert the PermissionsRevision `rows` in one transaction and return them in order."
  [rows :- [:sequential ::permissions.schema/permissions-revision.create]]
  (app-db/create-batched! :model/PermissionsRevision rows {}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/PermissionsRevision [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/PermissionsRevision [_model]
  nil)
