(ns metabase-enterprise.workspaces.models.workspace-instance-database
  "Toucan 2 model for the `workspace_instance_database` table: the connection details and output schema that a remote
  sync worktree other than the default one uses for a Database, in place of the Database's own details, which makes
  the worktree a workspace of its own for that Database. The default worktree has no rows: its workspace is the
  instance's (`workspaces-enabled` and each Database's `database-workspace-schema`).

  Every connection that a worktree opens asks for its row, so this process keeps the rows of each worktree that it
  read, for at most [[max-age-ns]]. A write on this node drops them; a write on another node is seen once they
  expire."
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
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

(def ^:private max-age-ns
  "How long this process uses the rows of a worktree that it read. Bounds how long it misses a write on another node."
  (* 60 1000 1000 1000))

(def ^:private cache-component
  "The rows of each worktree as this process last read them: `{:generation n, :by-worktree {worktree-id {:value
  {database-id row}, :read-at nanos}}}`. `:generation` counts drops, so a read that raced a write never stores what
  it read."
  (system/mutable-component-handle ::cache (constantly {:generation 0, :by-worktree {}})))

(defn drop-cache!
  "Drop every worktree's rows from this process's cache."
  []
  (mc/swap! cache-component (fn [{:keys [generation]}] {:generation (inc generation), :by-worktree {}})))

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
  (if-not (app-db/non-default-worktree?)
    {}
    (let [worktree-id                      (app-db/worktree-id)
          {:keys [generation by-worktree]} @cache-component
          {:keys [value read-at]}          (get by-worktree worktree-id)]
      (cond
        (app-db/in-transaction?)
        (read-rows)

        (and read-at (< (- (System/nanoTime) (long read-at)) (long max-age-ns)))
        value

        :else
        (let [now  (System/nanoTime)
              rows (read-rows)]
          (mc/swap! cache-component #(cond-> %
                                       (= generation (:generation %))
                                       (assoc-in [:by-worktree worktree-id] {:value rows, :read-at now})))
          rows)))))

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
  one: delete its other rows, in one transaction."
  [rows :- [:sequential ::ws.db/workspace-instance-database.create]]
  (check-non-default-worktree)
  (t2/with-transaction [_conn]
    (ws.db/delete-worktree-workspace-databases!)
    (when (seq rows)
      (ws.db/insert-worktree-workspace-databases! rows))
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

(defmethod app-db-copy/spec :model/WorkspaceInstanceDatabase [_model]
  {:skip? false})
