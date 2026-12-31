(ns metabase-enterprise.data-apps.models.data-app-action
  "An action of the data actions namespace that a data app opts in to, which its requests may run besides the actions in
  its own collection. Who can run it is still up to the permissions of the action's collection."
  (:require
   [metabase-enterprise.data-apps.db :as data-apps.db]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.collections.core :as collections]
   [metabase.data-apps.schema :as data-apps.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/DataAppAction [_model] :data_app_action)

(doto :model/DataAppAction
  (derive :metabase/model)
  (derive :hook/worktree-id))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(defn- data-action?
  "Whether `action`, an Action with the namespace of its Collection, is in the data actions namespace: in one of its
  Collections, or, with neither a model nor a Collection, in its root."
  [{:keys [model_id collection_id collection_namespace]}]
  (and (nil? model_id)
       (or (nil? collection_id)
           (= collections/data-actions-ns (keyword collection_namespace)))))

(mu/defn- check-data-actions
  "Throw a 400 unless each Action of `action-ids` is in the data actions namespace. An Action that does not exist is left
  to the foreign key of `action_id`."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (when-let [{:keys [id]} (some #(when-not (data-action? %) %) (data-apps.db/actions-with-collections action-ids))]
    (throw (ex-info (tru "A data app can opt in only to data actions, not the action {0}." (str id))
                    {:status-code 400, :action-id id}))))

(mu/defn create-data-app-actions! :- [:sequential ::data-apps.schema/data-app-action]
  "Insert the DataAppAction `rows` in one transaction, in a plain write that publishes nothing, and return the inserted
  instances."
  [rows :- [:sequential ::data-apps.schema/data-app-action.create]]
  (app-db/create-batched! :model/DataAppAction rows
                          {:before-create (fn [rows]
                                            (check-data-actions (into [] (comp (map :action_id) (distinct)) rows))
                                            rows)}))

(mu/defn delete-data-app-actions! :- :nil
  "Delete the DataAppActions with `ids`, in a plain write that publishes nothing."
  [ids :- [:sequential ms/PositiveInt]]
  (data-apps.db/delete-opted-in-actions! ids)
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/DataAppAction [_model]
  {:skip? true})

(defn- import-dependencies
  "The Action each of the DataAppAction `entities` names."
  [entities]
  (mapv (fn [{:keys [action_id]}] [[:model/Action action_id]]) entities))

(defn- rows-by-data-app-ids
  "The `:rows-by-parent-pks` of DataAppActions: whole rows, each with the `:action_entity_id` they are sorted by."
  [data-app-ids _columns]
  (data-apps.db/opted-in-actions-by-data-app-ids data-app-ids))

(defn- update-nothing
  "The `:update!` of DataAppActions, which an import never calls: they have no columns besides their identity."
  [rows]
  rows)

(defmethod serialization.spec/spec :model/DataAppAction [_]
  {:schema              ::data-apps.schema/external-data-app-action
   :identity            [:data_app_id :action_id]
   :parent              {:model :model/DataApp :key :data_app_id :order :action_entity_id}
   :transform           {:data_app_id serialization/import-only-transform
                         :action_id   (serialization/fk-transform :model/Action)}
   :insert!             create-data-app-actions!
   :update!             update-nothing
   :delete!             delete-data-app-actions!
   :rows-by-parent-pks  rows-by-data-app-ids
   :import-dependencies import-dependencies})
