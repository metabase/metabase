(ns metabase-enterprise.workspaces.api.workspace-instance
  "EE API endpoints for the workspace loaded on this (child) instance, served under
   `/api/ee/workspace-instance`. See [[metabase-enterprise.workspaces.api.workspace-manager]]
   for the manager-side admin operations."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.schema :as warehouses.schema]))

;;; ----------------------------------------------- Schemas ----------------------------------------------------

(def ^:private WorkspaceInstance
  "`{:databases [{:database_id :schema}]}`: one entry per database that has, or is to get, a
  `database-workspace-schema`."
  [:map {:closed true}
   [:databases [:sequential [:map {:closed true}
                             [:database_id ::lib.schema.id/database]
                             [:schema      ms/NonBlankString]]]]])

(def ^:private WorkspaceInstanceUpdate
  "What `POST /current` takes: [[WorkspaceInstance]], where each database may also carry `details`, the whole
  connection details that a remote sync worktree other than the default one uses in place of the Database's own."
  [:map {:closed true}
   [:databases [:sequential [:map {:closed true}
                             [:database_id ::lib.schema.id/database]
                             [:schema      ms/NonBlankString]
                             [:details     {:optional true} ::warehouses.schema/database.connection-details]]]]])

(defn- present-workspace-instance [{:keys [databases]}]
  {:databases (vec (for [[database-id schema] (sort databases)]
                     {:database_id database-id :schema schema}))})

(def ^:private TableRemapping
  [:map
   [:id              ms/PositiveInt]
   [:database_id     ::lib.schema.id/database]
   [:from_db         [:maybe :string]]
   [:from_schema     [:maybe :string]]
   [:from_table_name ms/NonBlankString]
   [:to_db           [:maybe :string]]
   [:to_schema       [:maybe :string]]
   [:to_table_name   ms/NonBlankString]
   [:created_at      :any]])

;;; -------------------------------------------- Presentation --------------------------------------------------

(defn- present-remapping [row]
  (select-keys row [:id :database_id
                    :from_db :from_schema :from_table_name
                    :to_db :to_schema :to_table_name
                    :created_at]))

;;; ---------------------------------------------- Endpoints ---------------------------------------------------

(api.macros/defendpoint :get "/current" :- [:map [:data [:maybe WorkspaceInstance]]]
  "The workspace this instance is, wrapped in a `{:data ...}` envelope: `{:databases
  [{:database_id :schema}]}`, each database that has a `database-workspace-schema`. `:data`
  is `null` when the `workspaces-enabled` setting is off. The envelope avoids an empty
  JSON body for the `nil` case. In a remote sync worktree other than the default one, the
  workspace of that worktree, `null` when it has none."
  []
  (api/check-superuser)
  {:data (some-> (ws/current-workspace) present-workspace-instance)})

(defn- check-worktree-output-schemas
  "Throws a 400 unless each schema of `databases` has the name of a workspace's schema. Sync leaves out every such
  schema but the instance's own, also once no worktree writes to it. A copy in any other schema would become a Table for
  everyone as soon as the worktree gave up its workspace, and a run could replace a production table there."
  [databases]
  (doseq [{:keys [schema]} databases]
    (api/check-400 (driver.u/workspace-isolated-schema? (str/trim schema))
                   (tru
                    "A worktree''s workspace can only write to a workspace schema, whose name starts with {0}, and {1} is not one."
                    driver.u/workspace-isolated-prefix (pr-str schema)))))

(api.macros/defendpoint :post "/current" :- WorkspaceInstance
  "Make this instance a workspace: turn `workspaces-enabled` on and set each listed
  database's `database-workspace-schema`, clearing it on every other database. A database
  whose schema changes or is cleared loses its `TableRemapping` rows. Returns 400 for an
  unknown database id, for a schema that a worktree's workspace writes to, in upper or lower
  case, for a schema name longer than the warehouse keeps, when this instance manages
  workspaces, while `MB_WORKSPACES_ENABLED=false`, or when the request would change or clear a database's
  schema while `MB_WORKSPACES_ENABLED` is set. A request that names the schema each
  database already has is not a change. Returns 400 when a database carries `details`.

  In a remote sync worktree other than the default one, gives that worktree a workspace of
  its own instead, for the listed databases only: each database needs `details`, the whole
  connection details that the worktree uses in place of the Database's own, which no response
  returns, and a `schema` whose name starts with `mb__isolation_`: a sync leaves out every
  such schema but the one that the instance itself writes to.
  Returns 400, and changes nothing, for another schema name or one longer than the warehouse
  keeps, a schema that another worktree's workspace or the instance's writes to, in upper or
  lower case, details that are missing or do not connect, a database
  id that is unknown or named twice, and a router or destination database of database routing,
  and when this instance manages workspaces. The instance's workspace stays as it is."
  [_route-params
   _query-params
   body :- WorkspaceInstanceUpdate]
  (api/check-superuser)
  (if (mdb/non-default-worktree?)
    (do
      (api/check-400 (every? :details (:databases body))
                     (tru "Each database of a worktree''s workspace needs `details`, the connection details it uses."))
      (check-worktree-output-schemas (:databases body))
      (ws/set-worktree-workspace! (:databases body)))
    (let [schemas (into {} (map (juxt :database_id :schema)) (:databases body))]
      (api/check-400 (not-any? :details (:databases body))
                     (tru
                      "The default worktree''s workspace takes no `details`: its connections use the Database''s own."))
      (ws/check-instance-workspace-schemas-unlocked! schemas)
      (ws/set-instance-workspace! schemas)))
  (present-workspace-instance (or (ws/current-workspace) {:databases {}})))

(api.macros/defendpoint :delete "/current" :- :nil
  "Turn `workspaces-enabled` off and delete every `TableRemapping` row of the default worktree: reads of
  a remapped table follow its row whether or not the instance is a workspace. After this returns,
  `GET /current` returns `{:data nil}`. Returns 400 while `MB_WORKSPACES_ENABLED=true`.
  In a remote sync worktree other than the default one, deletes that worktree's workspace
  instead, and leaves the instance's alone."
  []
  (api/check-superuser)
  (ws/clear-current-workspace!)
  nil)

(api.macros/defendpoint :get "/table-remappings" :- [:sequential TableRemapping]
  "Return the table remappings of the remote sync worktree that the request runs in, ordered by id."
  []
  (api/check-superuser)
  (mapv present-remapping (ws/list-remappings)))
