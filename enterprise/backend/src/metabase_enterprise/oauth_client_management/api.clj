(ns metabase-enterprise.oauth-client-management.api
  "`/api/ee/oauth-client-management` endpoints. Only the endpoints are premium: the OSS OAuth server module enforces a
  revocation on every instance."
  (:require
   [metabase-enterprise.oauth-client-management.db :as ocm.db]
   [metabase-enterprise.oauth-client-management.schema :as ocm.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.oauth-server.display :as oauth-server.display]
   [metabase.request.core :as request]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::SortParams
  [:map {:closed true}
   [:sort-column    {:default :created_at} ::ocm.schema/client-sort-column]
   [:sort-direction {:default :desc}       [:enum :asc :desc]]])

(mr/def ::ListParams
  [:merge
   ::SortParams
   [:map {:closed true}
    [:status         {:default :active} ::ocm.schema/client-status]
    [:query          {:optional true}   ms/NonBlankString]]])

(mr/def ::Actor
  [:map {:closed true}
   [:id          ms/PositiveInt]
   [:email       :string]
   [:common_name [:maybe :string]]])

(def ^:private client-entries
  [[:client_id        :string]
   [:client_name      [:maybe :string]]
   [:client_uri       [:maybe :string]]
   [:redirect_uris    [:sequential :string]]
   [:scopes           [:sequential :string]]
   [:application_type [:maybe :string]]
   [:created_at       ms/TemporalInstant]
   [:status           [:enum "active" "revoked"]]
   [:revoked_at       [:maybe ms/TemporalInstant]]
   [:revoked_by       [:maybe ::Actor]]
   [:last_used_at     [:maybe ms/TemporalInstant]]
   [:live_access_tokens ms/IntGreaterThanOrEqualToZero]
   [:user_count       ms/IntGreaterThanOrEqualToZero]
   [:current          :boolean]])

(mr/def ::Client
  (into [:map {:closed true}] client-entries))

(mr/def ::ClientsResponse
  [:map {:closed true}
   [:total  ms/IntGreaterThanOrEqualToZero]
   [:limit  [:maybe ms/PositiveInt]]
   [:offset [:maybe ms/IntGreaterThanOrEqualToZero]]
   [:data   [:sequential ::Client]]])

(defn- params->filters
  [{:keys [status query]}]
  {:status            status
   :query             query})

(defn- json-array [encoded]
  (or (some-> encoded json/decode) []))

(defn- ->actor [id email first-name last-name]
  (when id
    (-> {:id id, :email email, :first_name first-name, :last_name last-name}
        user/add-common-name
        (select-keys [:id :email :common_name]))))

(defn- revoked-by [{:keys [revoked_by_user_id revoked_by_email revoked_by_first_name revoked_by_last_name]}]
  (->actor revoked_by_user_id revoked_by_email revoked_by_first_name revoked_by_last_name))

(defn- ->response-item
  [current-client-id
   {:keys [client_id client_name client_uri redirect_uris scopes application_type created_at
           status revoked_at last_used_at live_access_tokens user_count]
    :as   row}]
  {:client_id        client_id
   :client_name      (oauth-server.display/client-display-name client_name)
   :client_uri       client_uri
   :redirect_uris    (json-array redirect_uris)
   :scopes           (json-array scopes)
   :application_type application_type
   :created_at       created_at
   :status           status
   :revoked_at       revoked_at
   :revoked_by       (revoked-by row)
   :last_used_at     last_used_at
   :live_access_tokens (long live_access_tokens)
   :user_count       (long user_count)
   :current          (= client_id current-client-id)})

(api.macros/defendpoint :get "/" :- ::ClientsResponse
  "List dynamically registered OAuth clients: active ones by default, revoked ones with `status=revoked`, both with
  `status=all`. Filters are ANDed. `live_access_tokens` counts unrevoked, unexpired access tokens and `user_count` the
  distinct users holding an unrevoked, unexpired access or refresh token. `current` marks the client that issued this
  request's bearer token. Superuser only."
  {:paging [:limit :offset]}
  [_route-params
   {:keys [sort-column sort-direction] :as params} :- [:maybe ::ListParams]
   _body
   {current-client-id :metabase/authed-oauth-client-id, :as _request}]
  (api/check-superuser)
  (let [filters (params->filters params)
        limit   (request/limit)
        offset  (request/offset)]
    (api/checkp (or (nil? limit) (pos? limit)) "limit" (tru "value must be an integer greater than zero."))
    (api/checkp (or (nil? offset) (not (neg? offset))) "offset" (tru "value must be an integer zero or greater."))
    {:total  (ocm.db/client-count filters)
     :limit  limit
     :offset offset
     :data   (mapv (partial ->response-item current-client-id)
                   (ocm.db/clients filters
                                   (or sort-column :created_at)
                                   (or sort-direction :desc)
                                   (u/now-epoch-ms)
                                   limit offset))}))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/oauth-client-management` routes."
  (api.macros/ns-handler *ns* +auth))
