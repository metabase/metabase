(ns metabase.oauth-server.schema
  "Malli schemas for the oauth-server module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def jwt-bearer-client-id
  "The `client_id` of the built-in OAuthClient every JWT bearer grant token is issued to."
  "metabase-jwt-bearer")

(mr/def ::oauth-access-token
  "A OAuthAccessToken as selected from the app DB: every column of `:oauth_access_token`."
  ::oauth-access-token.update)

(def ^:private oauth-access-token-properties
  "The schema of each property of an OauthAccessToken."
  {:id         ms/PositiveInt
   :token      :string
   :user_id    ::lib.schema.id/user
   :client_id  :string
   :scope      [:sequential :string]
   :expiry     :int
   :resource   [:or :string [:sequential :string]]
   :revoked_at ms/TemporalInstant
   :created_at ms/TemporalInstant})

(mr/def ::oauth-access-token.update
  "What an update of an OAuthAccessToken takes: its `:id` and every other column of `:oauth_access_token`, all optional."
  (mu/map-of
   oauth-access-token-properties
   {:required [:id]
    :optional [:token :user_id :client_id :scope :expiry :resource :revoked_at :created_at]}))

(mr/def ::oauth-access-token.create
  "What saving an OAuthAccessToken takes: its hashed token, its user, client, scope and expiry, and the resources it
  grants."
  (mu/map-of
   (assoc oauth-access-token-properties :resource [:sequential :string])
   {:required         [:token :client_id :scope :expiry]
    :optional         [:user_id]
    :optional-not-nil [:resource]}))

(mr/def ::oauth-authorization-code
  "A OAuthAuthorizationCode as selected from the app DB: every column of `:oauth_authorization_code`."
  ::oauth-authorization-code.update)

(def ^:private oauth-authorization-code-properties
  "The schema of each property of an OauthAuthorizationCode."
  {:id                    ms/PositiveInt
   :code                  :string
   :user_id               ::lib.schema.id/user
   :client_id             :string
   :redirect_uri          :string
   :scope                 [:sequential :string]
   :nonce                 :string
   :expiry                :int
   :code_challenge        :string
   :code_challenge_method [:or :keyword :string]
   :resource              [:or :string [:sequential :string]]
   :created_at            ms/TemporalInstant})

(mr/def ::oauth-authorization-code.update
  "What an update of an OAuthAuthorizationCode takes: its `:id` and every other column of `:oauth_authorization_code`,
  all optional."
  (mu/map-of
   oauth-authorization-code-properties
   {:required [:id]
    :optional [:code :user_id :client_id :redirect_uri :scope :nonce :expiry :code_challenge
               :code_challenge_method :resource :created_at]}))

(mr/def ::oauth-authorization-code.create
  "What saving an OAuthAuthorizationCode takes: its hashed code, its user, client, redirect URI, scope, nonce and
  expiry, and the optional PKCE challenge and resources."
  (mu/map-of
   (assoc oauth-authorization-code-properties :resource [:sequential :string])
   {:required         [:code :user_id :client_id :scope :expiry]
    :optional         [:redirect_uri :nonce]
    :optional-not-nil [:code_challenge :code_challenge_method :resource]}))

(def ^:private oauth-client-properties
  "The schema of each property of an OauthClient."
  {:id                             ms/PositiveInt
   :client_id                      :string
   :client_secret_hash             :string
   :redirect_uris                  [:sequential :string]
   :grant_types                    [:sequential :string]
   :response_types                 [:sequential :string]
   :scopes                         [:sequential :string]
   :token_endpoint_auth_method     [:or :keyword :string]
   :client_name                    :string
   :client_uri                     :string
   :logo_uri                       :string
   :contacts                       [:sequential :string]
   :registration_type              [:or :keyword :string]
   :client_type                    [:or :keyword :string]
   :application_type               [:or :keyword :string]
   :registration_access_token_hash :string
   :last_used_at                   ms/TemporalInstant
   :revoked_at                     ms/TemporalInstant
   :revoked_by_user_id             ::lib.schema.id/user
   :created_at                     ms/TemporalInstant
   :updated_at                     ms/TemporalInstant})

(mr/def ::oauth-client
  "A OAuthClient as selected from the app DB: every column of `:oauth_client`."
  (mu/map-of
   oauth-client-properties
   {:required [:id]
    :optional [:client_id :client_secret_hash :redirect_uris :grant_types :response_types :scopes
               :token_endpoint_auth_method :client_name :client_uri :logo_uri :contacts :registration_type
               :client_type :application_type :registration_access_token_hash :last_used_at :revoked_at
               :revoked_by_user_id :created_at :updated_at]}))

(mr/def ::oauth-client.update
  "What an update of an OAuthClient takes: its `:id` and every other column of `:oauth_client`, all optional."
  ::oauth-client)

(mr/def ::oauth-client.create
  "What registering an OAuthClient takes: the columns of an update without the `:id` and the timestamps, and its client
  id and registration type."
  (mu/map-of
   oauth-client-properties
   {:required [:client_id :registration_type]
    :optional [:client_secret_hash :redirect_uris :grant_types :response_types :scopes :token_endpoint_auth_method
               :client_name :client_uri :logo_uri :contacts :client_type :application_type
               :registration_access_token_hash]}))
(mr/def ::client-revocation
  [:map {:closed true}
   [:revoked        ms/IntGreaterThanOrEqualToZero]
   [:tokens-revoked ms/IntGreaterThanOrEqualToZero]
   [:user-ids       [:sequential ::lib.schema.id/user]]
   [:clients        [:sequential [:map {:closed true}
                                  [:id             ms/PositiveInt]
                                  [:client-id      :string]
                                  [:client-name    [:maybe :string]]
                                  [:tokens-revoked ms/IntGreaterThanOrEqualToZero]
                                  [:user-ids       [:sequential ::lib.schema.id/user]]]]]])

(mr/def ::oauth-client-event
  "A OAuthClientEvent as selected from the app DB: every column of `:oauth_client_event`."
  ::oauth-client-event.update)

(def ^:private oauth-client-event-properties
  "The schema of each property of an OauthClientEvent."
  {:id              ms/PositiveInt
   :oauth_client_id ms/PositiveInt
   :user_id         ::lib.schema.id/user
   :event_type      [:or :keyword :string]
   :created_at      ms/TemporalInstant})

(mr/def ::oauth-client-event.update
  "What an update of an OAuthClientEvent takes: its `:id` and every other column of `:oauth_client_event`, all optional."
  (mu/map-of
   oauth-client-event-properties
   {:required [:id]
    :optional [:oauth_client_id :user_id :event_type :created_at]}))

(mr/def ::oauth-refresh-token
  "A OAuthRefreshToken as selected from the app DB: every column of `:oauth_refresh_token`."
  ::oauth-refresh-token.update)

(def ^:private oauth-refresh-token-properties
  "The schema of each property of an OauthRefreshToken."
  {:id         ms/PositiveInt
   :token      :string
   :user_id    ::lib.schema.id/user
   :client_id  :string
   :scope      [:sequential :string]
   :resource   [:or :string [:sequential :string]]
   :expiry     :int
   :revoked_at ms/TemporalInstant
   :created_at ms/TemporalInstant})

(mr/def ::oauth-refresh-token.update
  "What an update of an OAuthRefreshToken takes: its `:id` and every other column of `:oauth_refresh_token`, all
  optional."
  (mu/map-of
   oauth-refresh-token-properties
   {:required [:id]
    :optional [:token :user_id :client_id :scope :resource :expiry :revoked_at :created_at]}))

(mr/def ::oauth-refresh-token.create
  "What saving an OAuthRefreshToken takes: its hashed token, its user, client and scope, and the optional expiry and
  resources."
  (mu/map-of
   (assoc oauth-refresh-token-properties :resource [:sequential :string])
   {:required         [:token :client_id :scope]
    :optional         [:user_id]
    :optional-not-nil [:resource :expiry]}))

(mr/def :event/mcp-jwt-token-issued
  "The JWT bearer grant issued an MCP access token to the user with `:user-id`, granting `:scope`."
  [:map {:closed true}
   [:user-id ::lib.schema.id/user]
   [:details [:map {:closed true}
              [:scope ms/NonBlankString]]]])

(mr/def :event/oauth-grant-revoked
  "The user with `:user-id` revoked their grant to the OAuth client `:client-id`."
  [:map {:closed true}
   [:user-id ::lib.schema.id/user]
   [:details [:map {:closed true}
              [:client-id :string]]]])
