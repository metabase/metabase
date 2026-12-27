(ns metabase-enterprise.table-remapping.api
  "`/api/ee/table-remapping` endpoints."
  (:require
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase-enterprise.table-remapping.models.table-remapping :as table-remapping]
   [metabase-enterprise.table-remapping.schema :as table-remapping.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn- hydrate-remappings :- [:sequential ::table-remapping.schema/table-remapping]
  "`remappings`, each with the user who created it."
  [remappings :- [:sequential (ms/InstanceOf :model/TableRemapping)]]
  (for [{:keys [creator] :as remapping} (t2/hydrate remappings :creator)]
    (assoc remapping :creator (some-> creator (select-keys [:id :email :first_name :last_name :common_name])))))

(api.macros/defendpoint :get "/" :- [:sequential ::table-remapping.schema/table-remapping]
  "The table remappings, each with the user who created it."
  []
  (api/check-superuser)
  (hydrate-remappings (table-remapping.db/table-remappings)))

(api.macros/defendpoint :post "/" :- ::table-remapping.schema/table-remapping
  "Create a table remapping in the worktree of the request, which can't be the default one. Its schemas are null for a
  database without schemas."
  [_route
   _query
   body :- [:map {:closed true}
            [:database_id     ::lib.schema.id/database]
            [:from_schema     ::table-remapping.schema/schema-name]
            [:from_table_name ::table-remapping.schema/table-name]
            [:to_schema       ::table-remapping.schema/schema-name]
            [:to_table_name   ::table-remapping.schema/table-name]]]
  (let [remapping (assoc body :creator_id api/*current-user-id*)]
    (api/create-check :model/TableRemapping remapping)
    (first (hydrate-remappings (table-remapping/create-table-remappings! [remapping])))))

(api.macros/defendpoint :delete "/:id" :- ::api/generic-204-no-content
  "Delete the table remapping with `id`. Deletes no warehouse table."
  [{:keys [id]} :- [:map {:closed true} [:id ::table-remapping.schema/id]]]
  (table-remapping/delete-table-remappings! [(:id (api/write-check (table-remapping.db/table-remapping id)))])
  api/generic-204-no-content)

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/table-remapping` routes."
  (api.macros/ns-handler *ns* +auth))
