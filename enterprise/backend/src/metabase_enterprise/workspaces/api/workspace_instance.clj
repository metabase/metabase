(ns metabase-enterprise.workspaces.api.workspace-instance
  "EE API endpoints for the workspace loaded on this (child) instance, served under
   `/api/ee/workspace-instance`. See [[metabase-enterprise.workspaces.api.workspace-manager]]
   for the manager-side admin operations."
  (:require
   [metabase-enterprise.workspaces.core :as ws]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli.schema :as ms]))

;;; ----------------------------------------------- Schemas ----------------------------------------------------

(def ^:private WorkspaceInstance
  "`{:databases [{:database_id :schema}]}`: one entry per database that has, or is to get, a
  `database-workspace-schema`."
  [:map {:closed true}
   [:databases [:sequential [:map {:closed true}
                             [:database_id ::lib.schema.id/database]
                             [:schema      ms/NonBlankString]]]]])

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
  is `null` outside workspace mode (`MB_WORKSPACES_ENABLED=true` turns it on). The envelope
  avoids an empty JSON body for the `nil` case."
  []
  (api/check-superuser)
  {:data (some-> (ws/instance-workspace) present-workspace-instance)})

(api.macros/defendpoint :post "/current" :- WorkspaceInstance
  "Set each listed database's `database-workspace-schema`, clearing it on every other
  database. A database whose schema changes or is cleared loses its `TableRemapping` rows.
  Returns 400 outside workspace mode (only `MB_WORKSPACES_ENABLED=true` turns it on), when
  this instance manages workspaces, or for an unknown database id. A request that names
  the schema each database already has is not a change."
  [_route-params
   _query-params
   body :- WorkspaceInstance]
  (api/check-superuser)
  (let [schemas (into {} (map (juxt :database_id :schema)) (:databases body))]
    (ws/set-instance-workspace! schemas))
  (present-workspace-instance (ws/instance-workspace)))

(api.macros/defendpoint :get "/table-remappings" :- [:sequential TableRemapping]
  "Return all table remappings, ordered by id."
  []
  (api/check-superuser)
  (mapv present-remapping (ws/list-remappings)))
