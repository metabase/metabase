(ns metabase-enterprise.permission-debug.api
  "`/api/ee/permission_debug/` routes"
  (:require
   [metabase-enterprise.permission-debug.db :as permission-debug.db]
   [metabase-enterprise.permission-debug.impl :as permission-debug.impl]
   [metabase-enterprise.permission-debug.stand-in :as stand-in]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.request.core :as request]
   [metabase.session.core :as session]
   [metabase.users.schema :as users.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case]}
(api.macros/defendpoint :get "/" :- permission-debug.impl/DebuggerSchema
  "This endpoint expects a `user_id`, a `model_id` to debug permissions against, and `action_type`.
  The type of model we are debugging against is inferred by the `action_type`.

  To explain a group preview, also send its id as `preview_id`: the stand-in user then has the attribute values picked
  for that preview, and has none without it. A preview that the current admin didn't start, or that runs as another
  user, is a 404.

  It will return:
  - `decision`: The overall permission decision (\"allow\", \"denied\", \"limited\", or \"undecided\" when it can't be
    told whether the query runs)
  - `model-type`: The type of model being checked (\"card\", \"dashboard\" or \"collection\")
  - `model-id`: The ID of the model being checked
  - `segment`: A set of segmentation types applied (e.g., \"sandboxed\", \"impersonated\", \"routed\")
  - `message`: A sequence of strings explaining the decision
  - `data`: A map containing details about permissions (table or collection names to group names)
  - `reasons`: What each group the person is in gives, per Collection or Table, with the row and column security,
    connection impersonation and database routing that apply (empty for an admin and for an item that doesn't exist)
  - `suggestions`: A map of group IDs to group names that could provide access

  Example requests:
  - Check if user can read a card: `GET /api/ee/permission_debug?user_id=123&model_id=456&action_type=card/read`
  - Check if user can query a card: `GET /api/ee/permission_debug?user_id=123&model_id=456&action_type=card/query`
  - Check if user can download data: `GET /api/ee/permission_debug?user_id=123&model_id=456&action_type=card/download-data`
  - Dashboards and collections: `action_type=dashboard/read`, `dashboard/query` (its `data` counts the cards and the
    blocked ones) or `collection/read`, which also takes `model_id=root` for the root collection

  Example responses:
  - Allowed access:
    ```json
    {
      \"decision\": \"allow\",
      \"model-type\": \"card\",
      \"model-id\": \"456\",
      \"segment\": [],
      \"message\": [\"User has permission to read this card\"],
      \"data\": {},
      \"reasons\": {\"collection\": {...}},
      \"suggestions\": {}
    }
    ```
  - Denied access with blocked table:
    ```json
    {
      \"decision\": \"denied\",
      \"model-type\": \"card\",
      \"model-id\": \"456\",
      \"segment\": [],
      \"message\": [\"User does not have permission to query this card\"],
      \"data\": {\"sample-db.PUBLIC.ORDERS\": [\"All Users\"]},
      \"reasons\": {\"collection\": {...}, \"tables\": [...]},
      \"suggestions\": {}
    }
    ```
  - Limited access:
    ```json
    {
      \"decision\": \"limited\",
      \"model-type\": \"card\",
      \"model-id\": \"456\",
      \"segment\": [],
      \"message\": [\"User has permission to download some data from this card\"],
      \"data\": {},
      \"reasons\": {\"download\": {...}},
      \"suggestions\": {}
    }
    ```"
  [_route-params
   {:keys [user_id model_id action_type preview_id]
    :or {}} :- [:map {:closed true}
                [:user_id pos-int?]
                [:preview_id {:optional true} ms/PositiveInt]
                [:model_id [:or ms/PositiveInt [:= "root"]]]
                [:action_type permission-debug.impl/ActionType]]
   _body]
  (api/check-400 (or (not= model_id "root") (= action_type :collection/read)))
  (binding [api/*preview-attributes* (when preview_id
                                       (session/preview-attributes preview_id user_id api/*current-user-id*))]
    (permission-debug.impl/debug-permissions
     {:user-id user_id
      :model-id model_id
      :action-type action_type})))

;; `GET /api/user` can't leave out admins or users of a deactivated tenant, and dropping them in the browser would make
;; pages short and the total wrong
(api.macros/defendpoint :get "/preview/users" :- [:map {:closed true}
                                                  [:data   [:sequential :map]]
                                                  [:total  :int]
                                                  [:limit  [:maybe :int]]
                                                  [:offset [:maybe :int]]]
  "The active users that can be previewed, sorted by first name, admins left out: with `tenancy` `internal` the users
  with no tenant, with `external` the users of an active tenant. Takes `query` to match a name or email, and `limit`
  and `offset` to page."
  {:paging [:limit :offset]}
  [_route-params
   {:keys [tenancy query]} :- [:map {:closed true}
                               [:tenancy [:enum :internal :external]]
                               [:query   {:optional true} [:maybe :string]]]]
  (let [filters {:tenancy tenancy
                 :query   query
                 :limit   (request/limit)
                 :offset  (request/offset)}]
    {:data   (permission-debug.db/previewable-users filters)
     :total  (permission-debug.db/previewable-user-count filters)
     :limit  (request/limit)
     :offset (request/offset)}))

(defn- check-session-can-start-preview
  "Throw a 403 unless `request` is authenticated by a login session, not an API key, and not a full-app embedding
  session."
  [request]
  (api/check (and (:metabase/authed-session-key-hash request)
                  (not= :full-app-embed (:metabase-session-type request)))
             403 (tru "A preview can only be started from a browser session.")))

(defn- check-preview-target
  "Throw a 400 unless `body` names exactly one target, a user or a group, and picks attribute values only for a group."
  [{:keys [user_id group_id attributes]}]
  (api/check (= 1 (count (filter some? [user_id group_id])))
             400 (tru "Give either a user or a group to preview."))
  (api/check (or group_id (nil? attributes))
             400 (tru "Attribute values can only be picked for a group.")))

(api.macros/defendpoint :post "/preview/session" :- [:map {:closed true}
                                                     [:id         ms/PositiveInt]
                                                     [:token      :string]
                                                     [:expires_at ms/TemporalInstant]
                                                     [:user_id    ms/PositiveInt]]
  "Start a read-only preview as the user `user_id`, or as the group `group_id` with the attribute values `attributes`
  that its rules read, through the group's stand-in user. Each preview keeps its own values. Returns the preview's
  `id`, its `token`, when it expires and the `user_id` it runs as (the user, or the group's stand-in). The token is
  shown only here: send it as the `X-Metabase-Preview-Token` header, and every request that carries it, except on a path
  that only a bearer token authenticates, runs as that person. A preview lasts 10 minutes, is never renewed, and ends
  with the admin's session. When the Activity log is enabled, it records one row: the admin, and the person or group
  previewed."
  [_route-params
   _query-params
   {:keys [user_id group_id attributes] :as body} :- [:map {:closed true}
                                                      [:user_id    {:optional true} ms/PositiveInt]
                                                      [:group_id   {:optional true} ms/PositiveInt]
                                                      [:attributes {:optional true} users.schema/LoginAttributes]]
   request]
  (check-session-can-start-preview request)
  (check-preview-target body)
  (let [admin {:admin-user-id          api/*current-user-id*
               :admin-session-key-hash (:metabase/authed-session-key-hash request)}]
    (if group_id
      (stand-in/start-group-preview! (assoc admin :group-id group_id :attributes attributes))
      (assoc (session/start-preview! (assoc admin :user-id user_id))
             :user_id user_id))))

(api.macros/defendpoint :delete "/preview/session/:id" :- ::api/generic-204-no-content
  "End the preview `id` that the current admin started."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-404 (pos? (session/end-preview! id api/*current-user-id*)))
  api/generic-204-no-content)

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/permission_debug` routes."
  (api.macros/ns-handler *ns* api/+check-superuser +auth))
