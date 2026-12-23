(ns metabase.oauth-server.api.grants
  "`/api/oauth/grants` endpoints, through which the current user lists and revokes their own grants to OAuth clients
  from a login session."
  (:require
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.oauth-server.display :as display]
   [metabase.oauth-server.grants :as grants]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(defn- check-login-session
  "Throw a 403 unless a login session authenticated `request`."
  [request]
  (api/check (request/login-session? request)
             403 (tru "Connected apps can only be managed from a login session.")))

(defn- present-grant
  [{:keys [client_id client_name redirect_uris scopes connected_at]}]
  {:client_id      client_id
   :client_name    (display/client-display-name client_name)
   :redirects_to   (let [{:keys [local-app? web-hosts]} (display/redirect-destinations (sort redirect_uris))]
                     {:local_app local-app?, :web_hosts web-hosts})
   :scopes         (mapv (fn [{:keys [scope description full-access?]}]
                           {:scope scope, :description description, :full_access full-access?})
                         (display/scope-descriptions scopes))
   :connected_at   connected_at})

(api.macros/defendpoint :get "/grants"
  :- [:sequential [:map {:closed true}
                   [:client_id      :string]
                   [:client_name    [:maybe :string]]
                   [:redirects_to   [:map {:closed true}
                                     [:local_app :boolean]
                                     [:web_hosts [:sequential :string]]]]
                   [:scopes         [:sequential [:map {:closed true}
                                                  [:scope       :string]
                                                  [:description :string]
                                                  [:full_access :boolean]]]]
                   [:connected_at   ms/TemporalInstant]]]
  "List the OAuth clients the current user has granted access to, most recently connected first. Login session only."
  [_route-params _query-params _body request]
  (check-login-session request)
  (mapv present-grant (grants/grants-for-user api/*current-user-id*)))

(api.macros/defendpoint :delete "/grants/:client-id" :- ::grants/revocation
  "Revoke the current user's grant to the OAuth client `client-id`. The client's tokens for the user stop working
  until the user approves the client again. Revokes nothing when the user has no grant to the client. Login session
  only."
  [{:keys [client-id]} :- [:map [:client-id ms/NonBlankString]]
   _query-params
   _body
   request]
  (check-login-session request)
  (grants/revoke-grant-for-user! api/*current-user-id* client-id))
