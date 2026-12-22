(ns metabase-enterprise.workspaces.models.workspace
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.workspace-database :as workspace-database]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [metabase.util :as u]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/Workspace [_model] :workspace)

(doto :model/Workspace
  (derive :metabase/model)
  (derive :hook/timestamped?))

;;; --------------------------------------- Permission predicates ---------------------------------------
;;;
;;; Workspaces are superuser-only: read, write, and create all require admin.

(methodical/defmethod t2/simple-hydrate [:model/Workspace :can_read]
  [_model k instance]
  (vary-meta instance assoc k (boolean api/*is-superuser?*)))

(defmethod mi/can-create? :model/Workspace
  [_model _instance]
  api/*is-superuser?*)

(methodical/defmethod t2/simple-hydrate [:model/Workspace :can_write]
  [_model k instance]
  (assoc instance k (boolean api/*is-superuser?*)))

(methodical/defmethod t2/batched-hydrate [:model/Workspace :databases]
  [_model k workspaces]
  (mi/instances-with-hydrated-data
   workspaces k
   (fn []
     (when-let [ids (seq (map :id workspaces))]
       (group-by :workspace_id
                 (ws.db/workspace-databases-of-workspaces ids))))
   :id
   {:default []}))

(methodical/defmethod t2/batched-hydrate [:model/Workspace :creator]
  [_model k workspaces]
  (mi/instances-with-hydrated-data
   workspaces k
   (fn []
     (when-let [ids (seq (distinct (keep :creator_id workspaces)))]
       (u/index-by :id (ws.db/creators ids))))
   :creator_id))

(defn list-workspaces
  "Return every Workspace that this instance made, with its `:databases` (each with its `:database`) and
  `:creator` hydrated."
  []
  (t2/hydrate (ws.db/workspaces) :creator [:databases :database]))

(defn get-workspace
  "Return the Workspace with the given id that this instance made, and its `:databases` (each with its
  `:database`) + `:creator` hydrated, or nil if none exists."
  [id]
  (when-let [workspace (ws.db/workspace id)]
    (t2/hydrate workspace :creator [:databases :database])))

(defn get-workspace-by-name
  "Return the Workspace with the given name and its `:databases` + `:creator` hydrated,
  or nil if none exists. Workspace names are not unique at the schema level, so this
  returns the lowest-id match."
  [workspace-name]
  (when-let [workspace (ws.db/workspace-by-name workspace-name)]
    (t2/hydrate workspace :creator :databases)))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- with-workspace-database-defaults
  "Fill server-managed columns that are NOT NULL in the DB with their defaults when callers omit them. `updated_at` is
  this instance's current time, not the app DB's, which the `:hook/timestamped?` insert hook would set: the busy
  checks of [[metabase-enterprise.workspaces.manager.core/in-flight-stale-after]] compare it with a cutoff from this
  instance's clock."
  [wsd workspace-id]
  (merge {:database_details {}
          :output_namespace ""
          :updated_at       (mi/current-timestamp)}
         wsd
         {:workspace_id workspace-id}))

(defn create-workspace!
  "Create a Workspace and its nested WorkspaceDatabase rows in a single transaction.
  The param map must supply `:creator_id`; `:idempotency_key` and `:base_workspace_id` are optional. Throws a
  duplicate-key error, inserting nothing, when the creator already has a Workspace
  with that `:idempotency_key`. Returns the created Workspace with `:databases` and
  `:creator` hydrated."
  [{:keys [name creator_id idempotency_key base_workspace_id databases]}]
  (t2/with-transaction [_conn]
    (let [workspace-id (ws.db/insert-workspace! {:name              name
                                                 :creator_id        creator_id
                                                 :idempotency_key   idempotency_key
                                                 :base_workspace_id base_workspace_id})]
      (when (seq databases)
        (workspace-database/create-workspace-databases!
         (mapv #(with-workspace-database-defaults % workspace-id) databases)))
      (get-workspace workspace-id))))

(defn create-worktree-workspace!
  "Create the Workspace of the remote sync worktree with `worktree-id`, with the WorkspaceDatabases `databases`."
  [worktree-id creator-id databases]
  (t2/with-transaction [_conn]
    (let [workspace-id (ws.db/insert-worktree-workspace! worktree-id (str "Worktree " worktree-id) creator-id)]
      (when (seq databases)
        (workspace-database/create-workspace-databases!
         (mapv #(with-workspace-database-defaults % workspace-id) databases)))
      nil)))

(defn create-workspace-database!
  "Insert the WorkspaceDatabase `wsd` into the Workspace `workspace-id`, filling the columns it omits as
  [[create-workspace!]] does, see [[with-workspace-database-defaults]]."
  [workspace-id wsd]
  (workspace-database/create-workspace-databases! [(with-workspace-database-defaults wsd workspace-id)]))

(defn- reject-active-modification!
  "Throw a 409 if any row in `existing-active` (everything other than `:unprovisioned`)
  is missing from the incoming `:databases` list or would have its `:input_schemas` changed.
  Through [[update-workspace!]], only `:unprovisioned` rows are freely mutable; `:provisioning`,
  `:provisioned`, `:deprovisioning`, `:teardown_failed` and `:never_started` rows must be preserved
  verbatim. A `:provisioned` row's `:input_schemas` change only through
  [[metabase-enterprise.workspaces.manager.core/change-workspace-schemas!]], which changes the grants with them."
  [existing-active incoming-by-db-id]
  (doseq [{:keys [database_id input_schemas]} existing-active]
    (let [incoming (get incoming-by-db-id database_id)]
      (when (or (nil? incoming)
                (not= (vec input_schemas) (vec (:input_schemas incoming))))
        (throw (ex-info "Cannot modify a workspace_database that is not :unprovisioned"
                        {:status-code 409
                         :database_id database_id}))))))

(defn delete-workspace!
  "Delete a Workspace. Refuses with a 409 if any of its WorkspaceDatabase rows is in
  a non-`:unprovisioned` state (`:provisioning`, `:provisioned`, `:deprovisioning`,
  `:teardown_failed`, or `:never_started`).
  Those rows point at live warehouse resources and must be torn down first, except a
  `:never_started` row, which has none and must be deleted first.
  Cascade-deletes `:unprovisioned` children via the FK."
  [id]
  (when (ws.db/workspace-has-active-databases? id)
    (throw (ex-info "Cannot delete a workspace with databases that are not :unprovisioned; they must be torn down first"
                    {:status-code 409
                     :workspace_id id})))
  (ws.db/delete-workspace! id))

(defn update-workspace!
  "Update a Workspace and reconcile its `WorkspaceDatabase` rows with the provided
  list. Only `:unprovisioned` rows are freely mutable. Rows in any other state
  (`:provisioning`, `:provisioned`, `:deprovisioning`, `:teardown_failed`, `:never_started`) must be preserved by
  `database_id` with matching `:input`, or a 409 is raised. Fields not
  present in `params` are left untouched."
  [id params]
  (t2/with-transaction [_conn]
    (when (contains? params :name)
      (ws.db/update-workspace-name! id (:name params)))
    (when (contains? params :databases)
      (let [databases         (:databases params)
            existing          (ws.db/workspace-databases id)
            active            (remove #(= :unprovisioned (:status %)) existing)
            unprovisioned     (filter #(= :unprovisioned (:status %)) existing)
            incoming-by-db-id (into {} (map (juxt :database_id identity)) databases)
            preserved-db-ids  (set (map :database_id active))]
        (reject-active-modification! active incoming-by-db-id)
        (when-let [to-delete-ids (seq (map :id unprovisioned))]
          (workspace-database/delete-workspace-databases! to-delete-ids))
        (when-let [to-insert (seq (remove #(contains? preserved-db-ids (:database_id %)) databases))]
          (workspace-database/create-workspace-databases!
           (mapv #(with-workspace-database-defaults % id) to-insert)))))
    (get-workspace id)))

;;; ----------------------------------------------- Specs -----------------------------------------------

(defmethod app-db-copy/spec :model/Workspace [_model]
  {:skip? false})
