(ns metabase-enterprise.transform-table-remapping.api
  "`/api/ee/transform-table-remapping` endpoints."
  (:require
   [metabase-enterprise.transform-table-remapping.db :as transform-table-remapping.db]
   [metabase-enterprise.transform-table-remapping.models.transform-table-remapping :as transform-table-remapping]
   [metabase-enterprise.transform-table-remapping.schema :as transform-table-remapping.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [toucan2.core :as t2]))

(api.macros/defendpoint :get "/" :- [:sequential ::transform-table-remapping.schema/transform-table-remapping]
  "The table remappings of the worktree that the request works in, each with the user who created it. Queries that name
  the original table of a remapping read its replacement. Requires superuser permissions."
  []
  (for [{:keys [creator] :as remapping} (t2/hydrate (transform-table-remapping.db/transform-table-remappings) :creator)]
    (assoc remapping :creator (some-> creator (select-keys [:id :email :first_name :last_name :common_name])))))

(api.macros/defendpoint :delete "/:id" :- ::api/generic-204-no-content
  "Delete the table remapping with `id` of the worktree that the request works in. The replacement table stays in the
  warehouse. Requires superuser permissions."
  [{:keys [id]} :- [:map {:closed true} [:id ::transform-table-remapping.schema/id]]]
  (let [remapping (api/write-check (transform-table-remapping.db/transform-table-remapping id))]
    (transform-table-remapping/delete-transform-table-remappings! [(:id remapping)]))
  api/generic-204-no-content)

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/transform-table-remapping` routes."
  (api.macros/ns-handler *ns* api/+check-superuser +auth))
