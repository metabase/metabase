(ns metabase-enterprise.http-request.identity
  "The identity of the user an HTTP action runs for, sent to the 3rd-party service as `X-Metabase-Identity`: a JWT
  signed with the JWT SSO shared secret. That secret also verifies login JWTs, so the token carries a marker claim that
  JWT login refuses (see [[metabase-enterprise.sso.identity-token/identity-token?]])."
  (:require
   [buddy.sign.jwt :as jwt]
   [buddy.sign.util :as buddy-util]
   [clojure.string :as str]
   [metabase-enterprise.http-request.db :as http-request.db]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.send :as send]
   [metabase-enterprise.http-request.settings :as http-request.settings]
   [metabase-enterprise.sso.identity-token :as identity-token]
   [metabase-enterprise.sso.settings :as sso-settings]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.system.core :as system]
   [metabase.tenants.core :as tenants]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu])
  (:import
   (java.net URL)))

(set! *warn-on-reflection* true)

(def ^:private ttl-seconds 60)

(defn- not-configured [message]
  (ex-info message {:status-code 400 :error-code "not-configured"}))

(defn- no-jwt-message []
  (tru "Sending the user''s identity requires JWT SSO, which isn''t available on your plan."))

(defn- shared-secret-error []
  (when (str/blank? (sso-settings/jwt-shared-secret))
    (tru "Sending the user''s identity requires the JWT SSO secret, which isn''t set.")))

(defn- check-origin
  "Throws a 400 `not-configured` unless `request-origin` is among `http-request-identity-allowed-origins`."
  [request-origin]
  (when-not (send/allowed-origin? request-origin (http-request.settings/http-request-identity-allowed-origins))
    (throw (not-configured
            (if request-origin
              (tru "The user''s identity can''t be sent to {0}, which isn''t among the origins allowed to receive it."
                   (send/origin-string request-origin))
              (tru "The user''s identity can only be sent to an http or https URL with a host."))))))

(defn- tenant-slug
  "The slug of the Tenant of the User with `user-id`, read from the app DB rather than taken from the caller, or nil."
  [user-id]
  (:slug (tenants/user->tenant {:tenant_id (http-request.db/user-tenant-id user-id)})))

(defn- user-claims
  "The claims about `user`, under the names JWT SSO login reads them from."
  [{:keys [id email first_name last_name groups]}]
  (u/remove-nils
   (cond-> {(sso-settings/jwt-attribute-email)     email
            (sso-settings/jwt-attribute-firstname) first_name
            (sso-settings/jwt-attribute-lastname)  last_name
            (sso-settings/jwt-attribute-groups)    groups}
     (setting/get :use-tenants)
     (assoc (sso-settings/jwt-attribute-tenant) (tenant-slug id)))))

(defn- htu
  "`url`, whose origin is `request-origin`, without its query, fragment and userinfo, as RFC 9449 defines `htu`, so a
  secret in the query never goes in the token."
  [url request-origin]
  (str (send/origin-string request-origin) (.getPath (URL. ^String url))))

(defn- request-claims
  "The claims that bind the token to the request to `request-origin`, issued at `now`, in seconds, and the marker."
  [{:keys [user method url app action request-id]} request-origin now]
  (merge
   (u/remove-nils
    {"sub"    (str (:id user))
     "iss"    (system/site-url)
     "aud"    (second request-origin)
     "htm"    (u/upper-case-en (name method))
     "htu"    (htu url request-origin)
     "app"    app
     "action" action
     "jti"    request-id
     "iat"    now
     "exp"    (+ now ttl-seconds)})
   identity-token/marker-claim))

(mu/defn sign-identity :- [:map {:closed true}
                           [:token  :string]
                           [:claims [:map-of :string :any]]]
  "The JWT for the `X-Metabase-Identity` header of a request, as `:token`: who `user` is, bound to the request's method,
  URL and origin, app, action and id, valid for 60 seconds, signed with the JWT SSO shared secret and marked so JWT
  login refuses it. `:claims` are its claims but `jti`, `iat` and `exp`, which are new on each call.

  Throws a 400 `not-configured` without JWT SSO, without its shared secret, or for an origin not among
  `http-request-identity-allowed-origins`."
  [{:keys [user url] :as identity-request} :- ::http-request.schema/identity-request]
  (when-not (premium-features/has-feature? :sso-jwt)
    (throw (not-configured (no-jwt-message))))
  (let [request-origin (send/origin url)]
    (when-let [error (shared-secret-error)]
      (throw (not-configured error)))
    (check-origin request-origin)
    ;; string keys throughout, and the request's claims last, so an attribute setting named like one of them (`aud`)
    ;; is replaced rather than sent twice
    (let [claims (merge (user-claims user) (request-claims identity-request request-origin (buddy-util/now)))]
      {:token  (jwt/sign claims (sso-settings/jwt-shared-secret) {:alg :hs256})
       :claims (dissoc claims "jti" "iat" "exp")})))

(mu/defn identity-setup-errors :- [:sequential :string]
  "What keeps this instance from signing any user's identity, in [[sign-identity]]'s words: no JWT SSO, no shared
  secret, or no origin allowed to receive it. A request's own origin is for [[sign-identity]] to check."
  []
  (if-not (premium-features/has-feature? :sso-jwt)
    [(no-jwt-message)]
    (into []
          (remove nil?)
          [(shared-secret-error)
           (when (empty? (http-request.settings/http-request-identity-allowed-origins))
             (tru "No origin is allowed to receive the user''s identity: add one to Origins that receive the identity, on the Secrets tab."))])))
