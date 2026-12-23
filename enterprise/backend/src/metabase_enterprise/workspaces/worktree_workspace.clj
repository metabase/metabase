(ns metabase-enterprise.workspaces.worktree-workspace
  "The workspace that a remote sync worktree works through: for each of its Databases, the warehouse schema that the
  worktree's transform runs write to, and the login they use.

  Its warehouse objects belong to whoever made them, which can be another instance. Nothing here calls a warehouse."
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.models.workspace :as workspace]
   [metabase.app-db.core :as app-db]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.transforms.core :as transforms]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.schema :as warehouses.schema]
   [toucan2.core :as t2]))

(mr/def ::given-database
  "One Database of a workspace as the instance that made it describes it to a worktree."
  [:map {:closed true}
   [:name             ms/NonBlankString]
   [:engine           ms/NonBlankString]
   [:output_namespace ms/NonBlankString]
   [:input_schemas    [:sequential ms/NonBlankString]]
   [:details          ::warehouses.schema/database.connection-details]])

(defn- check-worktree-takes-workspace
  "Throw a 404 when there is no worktree with `worktree-id`, and a 400 when it is the default one of an instance where
  its transforms write their own targets, so that it would not use a workspace."
  [worktree-id]
  (when-not (ws.db/worktree-exists? worktree-id)
    (throw (ex-info (tru "Not found.") {:status-code 404})))
  (when (and (= app-db/default-worktree-id worktree-id)
             (not (app-db/transforms-require-workspace?)))
    (throw (ex-info (tru "The default worktree of this instance cannot have a workspace, since its transforms write to the databases themselves.")
                    {:status-code 400}))))

(defn- resolve-databases
  "`databases` as WorkspaceDatabase rows of the Databases of this instance with the same name and engine. Throws a 400
  for one that names no Database, or several."
  [databases]
  (let [ids (ws.db/database-ids-by-name-and-engine (mapv :name databases))]
    (mapv (fn [{:keys [output_namespace input_schemas details] database-name :name, engine :engine}]
            (let [[id & others] (get ids [database-name (keyword engine)])]
              (when (or (nil? id) others)
                (throw (ex-info (if id
                                  (tru "Several databases have the name {0} and the engine {1}." (pr-str database-name) engine)
                                  (tru "No database has the name {0} and the engine {1}." (pr-str database-name) engine))
                                {:status-code 400})))
              {:database_id      id
               :output_namespace output_namespace
               :input_schemas    input_schemas
               :database_details details
               :status           :provisioned}))
          databases)))

(defn- forget-copies!
  "Make the worktree with `worktree-id` read the real tables of the Databases with `database-ids` again, and its next
  incremental transform runs there start from the beginning."
  [worktree-id database-ids]
  (when (seq database-ids)
    (app-db/with-worktree-scope worktree-id
      (table-remapping/delete-table-remappings-of-databases! database-ids)
      (transforms/forget-checkpoints! database-ids))))

(defn- output-namespaces
  "The output namespace of each Database of `workspace`, by the Database's id."
  [workspace]
  (into {} (map (juxt :database_id :output_namespace)) (:databases workspace)))

(mu/defn worktree-workspace
  "The Workspace of the worktree with `worktree-id`, with `:databases` hydrated, or nil."
  [worktree-id :- ms/PositiveInt]
  (some-> (ws.db/worktree-workspace worktree-id)
          (t2/hydrate [:databases :database])))

(mu/defn set-worktree-workspace!
  "Make `databases` the workspace of the worktree with `worktree-id`, in place of the one it has, and return it. The
  worktree keeps its table remappings into each schema that stays its output namespace. Throws a 404 for no such
  worktree, and a 400 for a Database that this instance does not have, and for the default worktree of an instance
  whose transforms do not require a workspace."
  [worktree-id :- ms/PositiveInt
   creator-id  :- [:maybe ::lib.schema.id/user]
   databases   :- [:sequential ::given-database]]
  (check-worktree-takes-workspace worktree-id)
  (let [rows (resolve-databases databases)]
    (t2/with-transaction [_conn]
      ;; one change of a worktree's workspace at a time: two would each delete the workspace they saw, and both insert
      (ws.db/lock-worktree! worktree-id)
      (let [before (worktree-workspace worktree-id)
            after  (output-namespaces {:databases rows})]
        (ws.db/delete-worktree-workspace! worktree-id)
        (workspace/create-worktree-workspace! worktree-id creator-id rows)
        (forget-copies! worktree-id (into []
                                          (keep (fn [[database-id output-namespace]]
                                                  (when (not= output-namespace (get after database-id))
                                                    database-id)))
                                          (output-namespaces before)))))
    (sql-jdbc/close-worktree-pools! worktree-id)
    (worktree-workspace worktree-id)))

(mu/defn delete-worktree-workspace! :- :nil
  "Take the workspace of the worktree with `worktree-id` away, with the worktree's table remappings into it."
  [worktree-id :- ms/PositiveInt]
  (t2/with-transaction [_conn]
    (ws.db/lock-worktree! worktree-id)
    (when-let [before (worktree-workspace worktree-id)]
      (ws.db/delete-worktree-workspace! worktree-id)
      (forget-copies! worktree-id (vec (keys (output-namespaces before))))))
  (sql-jdbc/close-worktree-pools! worktree-id)
  nil)
