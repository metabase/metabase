(ns metabase-enterprise.oauth-client-management.api
  "`/api/ee/oauth-client-management` endpoints. Only the endpoints are premium: the OSS OAuth server module enforces a
  revocation on every instance."
  (:require
   [metabase-enterprise.oauth-client-management.db :as ocm.db]
   [metabase-enterprise.oauth-client-management.schema :as ocm.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.events.core :as events]
   [metabase.oauth-server.core :as oauth-server]
   [metabase.oauth-server.display :as oauth-server.display]
   [metabase.request.core :as request]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private max-ids 1000)

(mr/def ::FilterParams
  [:map {:closed true}
   ;; `:and` decodes through its first child only, so the `QueryVectorOf` coercion has to come first
   [:ids               {:optional true} [:and (ms/QueryVectorOf :string) [:vector {:max max-ids} :string]]]
   [:user-id           {:optional true} ms/PositiveInt]
   [:registered-before {:optional true} ms/TemporalString]
   [:registered-after  {:optional true} ms/TemporalString]
   [:last-used-before  {:optional true} ms/TemporalString]
   [:last-used-after   {:optional true} ms/TemporalString]])

(mr/def ::SortParams
  [:map {:closed true}
   [:sort-column    {:default :created_at} ::ocm.schema/client-sort-column]
   [:sort-direction {:default :desc}       [:enum :asc :desc]]])

(mr/def ::ListParams
  [:merge
   ::FilterParams
   ::SortParams
   [:map {:closed true}
    [:status         {:default :active} ::ocm.schema/client-status]
    [:query          {:optional true}   ms/NonBlankString]
    [:revoked-before {:optional true}   ms/TemporalString]
    [:revoked-after  {:optional true}   ms/TemporalString]]])

(defn- refused-key
  "A schema that refuses every value of a key, answering `message`."
  [message]
  [:fn {:error/message message, :json-schema {:not {}}} (constantly false)])

(mr/def ::revoked-only-criterion
  (refused-key "only active clients can be revoked, so a filter that only matches revoked ones is not allowed"))

;; The refused keys are declared because an undeclared key is dropped before validation, and a revoke that lost a
;; criterion revokes more clients than the caller asked for.
(mr/def ::RevokeByCriteriaParams
  [:merge
   ::FilterParams
   [:map {:closed true}
    [:status          {:optional true} [:enum {:error/message "only active clients can be revoked"} :active]]
    [:revoked-before  {:optional true} ::revoked-only-criterion]
    [:revoked-after   {:optional true} ::revoked-only-criterion]
    [:ids             {:optional true} [:sequential {:max max-ids} :string]]
    [:exclude-current {:default true}  :boolean]
    [:query           {:optional true}
     (refused-key "not supported when revoking; list the clients first, then revoke them by `ids`")]]])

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

(mr/def ::ClientUser
  [:map {:closed true}
   [:id                  ms/PositiveInt]
   [:email               :string]
   [:common_name         [:maybe :string]]
   [:live_access_tokens  ms/IntGreaterThanOrEqualToZero]
   [:live_refresh_tokens ms/IntGreaterThanOrEqualToZero]
   [:last_approved_at    [:maybe ms/TemporalInstant]]])

(mr/def ::ClientDetail
  (into [:map {:closed true}]
        (concat client-entries
                [[:contacts [:sequential :string]]
                 [:users    [:sequential ::ClientUser]]])))

(mr/def ::ClientsResponse
  [:map {:closed true}
   [:total  ms/IntGreaterThanOrEqualToZero]
   [:limit  [:maybe ms/PositiveInt]]
   [:offset [:maybe ms/IntGreaterThanOrEqualToZero]]
   [:data   [:sequential ::Client]]])

(mr/def ::RevokeResult
  [:map {:closed true}
   [:revoked        ms/IntGreaterThanOrEqualToZero]
   [:tokens_revoked ms/IntGreaterThanOrEqualToZero]
   [:user_ids       [:sequential ms/PositiveInt]]
   [:remaining      ms/IntGreaterThanOrEqualToZero]])

(defn- params->filters
  [{:keys [status ids user-id query registered-before registered-after revoked-before revoked-after
           last-used-before last-used-after]}]
  {:status            status
   :ids               ids
   :user-id           user-id
   :query             query
   :revoked-before    (some-> revoked-before u.date/parse)
   :revoked-after     (some-> revoked-after u.date/parse)
   :last-used-before  (some-> last-used-before u.date/parse)
   :last-used-after   (some-> last-used-after u.date/parse)
   :registered-before (some-> registered-before u.date/parse)
   :registered-after  (some-> registered-after u.date/parse)})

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

(defn- ->response-user
  [{:keys [id email first_name last_name live_access_tokens live_refresh_tokens last_approved_at]}]
  (assoc (->actor id email first_name last_name)
         :live_access_tokens  (long live_access_tokens)
         :live_refresh_tokens (long live_refresh_tokens)
         :last_approved_at    last_approved_at))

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
        offset  (request/offset)
        now-ms  (u/now-epoch-ms)]
    (api/checkp (or (nil? limit) (pos? limit)) "limit" (tru "value must be an integer greater than zero."))
    (api/checkp (or (nil? offset) (not (neg? offset))) "offset" (tru "value must be an integer zero or greater."))
    {:total  (ocm.db/client-count filters now-ms)
     :limit  limit
     :offset offset
     :data   (mapv (partial ->response-item current-client-id)
                   (ocm.db/clients filters
                                   (or sort-column :created_at)
                                   (or sort-direction :desc)
                                   now-ms
                                   limit offset))}))

(api.macros/defendpoint :get "/:client-id" :- ::ClientDetail
  "One dynamically registered client, revoked or not: the list item plus the `contacts` it registered and the `users`
  that `user_count` counts, each with their `live_access_tokens` and `live_refresh_tokens`. Superuser only."
  [{:keys [client-id]} :- [:map {:closed true}
                           [:client-id :string]]
   _query-params
   _body
   {current-client-id :metabase/authed-oauth-client-id, :as _request}]
  (api/check-superuser)
  (let [now-ms (u/now-epoch-ms)
        client (api/check-404 (ocm.db/client client-id now-ms))]
    (assoc (->response-item current-client-id client)
           :contacts (json-array (:contacts client))
           :users    (mapv ->response-user (ocm.db/client-token-holders client-id now-ms)))))

(defn- record-revocation! [criteria {:keys [revoked tokens-revoked]} remaining]
  (events/publish-event! :event/oauth-clients-revoked
                         {:user-id api/*current-user-id*
                          :details {:criteria       criteria
                                    :count          revoked
                                    :tokens_revoked tokens-revoked
                                    :remaining      remaining}}))

(api.macros/defendpoint :post "/revoke" :- ::RevokeResult
  "Revoke every active, dynamically registered OAuth client matching the criteria, which are the list endpoint's
  filters; an empty body matches every such client. `exclude-current` (default true) spares the client that issued the
  caller's bearer token. Cannot be undone. Rejected with a 400: a `status` other than `active`, and any
  `revoked-before`, `revoked-after` or `query`. `tokens_revoked` counts access and refresh tokens, and `user_ids` are
  the users who held them. Both include expired tokens, so they can exceed the list's `live_access_tokens` and
  `user_count`. `remaining` counts the active clients that match the criteria after the revoke: clients that
  registered, or came to match, while it ran. Superuser only."
  [_route-params
   _query-params
   body :- [:maybe ::RevokeByCriteriaParams]
   {current-client-id :metabase/authed-oauth-client-id, :as _request}]
  (api/check-superuser)
  (let [exclude-current? (get body :exclude-current true)
        criteria         (assoc body :exclude-current exclude-current?)
        filters          (params->filters criteria)
        [revocation remaining]
        (t2/with-transaction [_conn]
          (let [now-ms     (u/now-epoch-ms)
                ids        (ocm.db/revocable-client-ids filters current-client-id exclude-current? now-ms)
                revocation (oauth-server/revoke-clients! ids api/*current-user-id*)
                remaining  (ocm.db/revocable-client-count filters current-client-id exclude-current? now-ms)]
            (record-revocation! criteria revocation remaining)
            [revocation remaining]))]
    (log/infof "User %s revoked %d OAuth client(s) and %d token(s) matching %s"
               api/*current-user-id* (:revoked revocation) (:tokens-revoked revocation) (pr-str criteria))
    {:revoked        (:revoked revocation)
     :tokens_revoked (:tokens-revoked revocation)
     :user_ids       (vec (distinct (:user-ids revocation)))
     :remaining      remaining}))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/oauth-client-management` routes."
  (api.macros/ns-handler *ns* +auth))
