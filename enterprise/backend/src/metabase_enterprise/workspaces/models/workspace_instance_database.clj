(ns metabase-enterprise.workspaces.models.workspace-instance-database
  "Toucan 2 model for the `workspace_instance_database` table: the connection details and output schema that a remote
  sync worktree other than the default one uses for a Database, in place of the Database's own details, which gives
  the worktree a workspace of its own for that Database. The default worktree has no rows: its workspace is the
  instance's (`workspaces-enabled` and each Database's `database-workspace-schema`).

  Every connection that a worktree opens asks for its row, so inside `metabase.workspaces.core/with-workspace-cache`,
  which each API request binds, the rows of a worktree are read once outside app-DB transactions. A write in that scope
  drops what it read; a write elsewhere is seen at the next scope."
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
   [metabase.warehouses.core :as warehouses]
   [metabase.workspaces.core :as workspaces]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/WorkspaceInstanceDatabase [_model] :workspace_instance_database)

(doto :model/WorkspaceInstanceDatabase
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?))

(t2/deftransforms :model/WorkspaceInstanceDatabase
  {:details (mi/transform-encrypted-json "workspace_instance_database.details")})

;;; ----------------------------------------------------- Reads ------------------------------------------------------

(defn drop-cache!
  "Drop every worktree's rows from the enclosing `metabase.workspaces.core/with-workspace-cache`, if any."
  []
  (some-> (workspaces/workspace-cache)
          (swap! (fn [{:keys [generation]}] {:generation (inc generation), :by-worktree {}})))
  nil)

(defn- read-rows
  "The rows of the worktree this thread works in, by Database id."
  []
  (into {} (map (juxt :database_id #(select-keys % [:database_id :details :output_schema])))
        (ws.db/worktree-workspace-databases)))

(mu/defn worktree-workspace-databases :- [:map-of ::lib.schema.id/database :map]
  "The workspace of the remote sync worktree this thread works in, as `{database-id {:database_id :details
  :output_schema}}`: empty in the default worktree and in every worktree at once. Inside an app-DB transaction it
  reads the rows and leaves the cache alone, since that transaction may roll back what it wrote."
  []
  (let [cache (workspaces/workspace-cache)]
    (cond
      (not (app-db/non-default-worktree?))   {}
      (or (nil? cache) (app-db/in-transaction?)) (read-rows)
      :else
      (let [worktree-id                      (app-db/worktree-id)
            {:keys [generation by-worktree]} @cache]
        (if-let [[_ rows] (find by-worktree worktree-id)]
          rows
          (let [rows (read-rows)]
            (swap! cache #(cond-> %
                            (= generation (:generation %))
                            (assoc-in [:by-worktree worktree-id] rows)))
            rows))))))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(defn- check-non-default-worktree
  "Throw a 400 in the default worktree, which has no rows: its workspace is the instance's."
  []
  (when-not (app-db/non-default-worktree?)
    (throw (ex-info "Only a worktree other than the default one has WorkspaceInstanceDatabases" {:status-code 400}))))

;; A worktree's workspace is written whole, so the writes replace or delete all rows of the worktree this thread works
;; in, instead of taking ids.

(mu/defn replace-worktree-workspace-databases! :- :nil
  "Make `rows` the whole workspace of the remote sync worktree this thread works in, which must not be the default
  one: delete its other rows, in one transaction. A Database that keeps its output schema keeps the id of its row, and
  any other gets a new one, so that a run can tell whether the workspace it wrote to is still there."
  [rows :- [:sequential ::ws.db/workspace-instance-database.create]]
  (check-non-default-worktree)
  (t2/with-transaction [_conn]
    (let [place         (juxt :database_id :output_schema)
          place->id     (into {} (map (juxt place :id)) (ws.db/worktree-workspace-databases))
          [kept others] ((juxt filter remove) (comp place->id place) rows)]
      (ws.db/delete-worktree-workspace-databases!)
      (when (seq kept)
        (ws.db/insert-worktree-workspace-databases! (mapv #(assoc % :id (place->id (place %))) kept)))
      (when (seq others)
        (ws.db/insert-worktree-workspace-databases! (vec others))))
    (app-db/do-after-commit drop-cache!))
  nil)

(mu/defn delete-worktree-workspace-databases! :- :nil
  "Delete the workspace of the remote sync worktree this thread works in, which must not be the default one."
  []
  (check-non-default-worktree)
  (t2/with-transaction [_conn]
    (ws.db/delete-worktree-workspace-databases!)
    (app-db/do-after-commit drop-cache!))
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defn- transform-row
  "The row to write when the app DB is copied, whose details are emptied where the copy empties those of its Database.
  `row` also has the Database's columns that decide that."
  [row opts]
  (dissoc (warehouses/transform-database row opts) :engine :is_attached_dwh))

(defmethod app-db-copy/spec :model/WorkspaceInstanceDatabase [_model]
  {:skip?     false
   :select    ws.db/copy-worktree-workspace-databases-select
   :transform transform-row})
