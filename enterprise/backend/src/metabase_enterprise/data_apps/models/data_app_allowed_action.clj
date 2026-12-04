(ns metabase-enterprise.data-apps.models.data-app-allowed-action
  "`:model/DataAppAllowedAction`, an HTTP action a data app may call, a child of its DataApp. It names the action by
  entity id, with no foreign key: the reference outlives the action, and an import keeps ids the instance lacks."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.data-apps.schema :as data-apps.schema]
   [metabase.serialization.core :as serialization]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(methodical/defmethod t2/table-name :model/DataAppAllowedAction [_model] :data_app_allowed_action)

(doto :model/DataAppAllowedAction
  (derive :metabase/model)
  (derive :hook/worktree-id))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(mu/defn create-data-app-allowed-actions! :- [:sequential ::data-apps.schema/data-app-allowed-action]
  "Insert the DataAppAllowedAction `rows` in one transaction, publishing nothing, and return the inserted rows."
  [rows :- [:sequential ::data-apps.schema/data-app-allowed-action.create]]
  (app-db/create-batched! :model/DataAppAllowedAction rows {}))

(mu/defn delete-data-app-allowed-actions! :- :nil
  "Delete the DataAppAllowedActions with `ids` in one transaction, publishing nothing."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/DataAppAllowedAction ids {}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/DataAppAllowedAction [_model]
  {:skip? true})

(defmethod serialization/spec :model/DataAppAllowedAction [_]
  ;; The identity holds the app, so that apps of one import that allow the same action each match their own row.
  {:schema    ::data-apps.schema/external-data-app-allowed-action
   :copy      [:action_entity_id]
   :identity  [:data_app_id :action_entity_id]
   :transform {:data_app_id serialization/import-only-transform}
   :parent    {:model :model/DataApp :key :data_app_id :order :action_entity_id}
   :insert!   create-data-app-allowed-actions!
   ;; Every column it copies is in its identity, so a row that an import matches has nothing to change.
   :update!   identity
   :delete!   delete-data-app-allowed-actions!})
