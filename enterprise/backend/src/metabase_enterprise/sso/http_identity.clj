(ns metabase-enterprise.sso.http-identity
  "The identity of the user an HTTP action runs for, sent to the 3rd-party service as `X-Metabase-Identity`: a JWT
  signed with the JWT SSO shared secret. That secret also verifies login JWTs, so the token carries a marker claim that
  JWT login refuses (see [[identity-token?]])."
  (:require
   [buddy.sign.jwt :as jwt]
   [buddy.sign.util :as buddy-util]
   [clojure.string :as str]
   [metabase-enterprise.sso.db :as sso.db]
   [metabase-enterprise.sso.settings :as sso-settings]
   [metabase.http-request.core :as http-request]
   [metabase.http-request.schema :as http-request.schema]
   [metabase.premium-features.core :refer [defenterprise-schema]]
   [metabase.settings.core :as setting]
   [metabase.system.core :as system]
   [metabase.tenants.core :as tenants]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]])
  (:import
   (java.net URL)))

(set! *warn-on-reflection* true)

(def ^:private token-use-claim "metabase/token_use")

(def ^:private token-use "http-action-identity")

(def ^:private ttl-seconds 60)

(defn identity-token?
  "Whether `claims`, as `buddy.sign.jwt/unsign` returns them (keywordized), are those of an identity token."
  [claims]
  (= token-use (get claims (keyword token-use-claim))))

(defn- not-configured [message]
  (ex-info message {:status-code 400 :error-code "not-configured"}))

(defn- check-origin
  "Throws a 400 `not-configured` unless `request-origin` is among `http-request-identity-allowed-origins`."
  [request-origin]
  (when-not (http-request/allowed-origin? request-origin (http-request/http-request-identity-allowed-origins))
    (throw (not-configured
            (if request-origin
              (tru "The user''s identity can''t be sent to {0}, which isn''t among the origins allowed to receive it."
                   (http-request/origin-string request-origin))
              (tru "The user''s identity can only be sent to an http or https URL with a host."))))))

(defn- tenant-slug
  "The slug of the Tenant of the User with `user-id`, read from the app DB rather than taken from the caller, or nil."
  [user-id]
  (:slug (tenants/user->tenant {:tenant_id (sso.db/user-tenant-id user-id)})))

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
  (str (http-request/origin-string request-origin) (.getPath (URL. ^String url))))

(defn- request-claims
  "The claims that bind the token to the request to `request-origin`, issued at `now`, in seconds."
  [{:keys [user method url app action request-id]} request-origin now]
  (u/remove-nils
   {"sub"           (str (:id user))
    "iss"           (system/site-url)
    "aud"           (second request-origin)
    "htm"           (u/upper-case-en (name method))
    "htu"           (htu url request-origin)
    "app"           app
    "action"        action
    "jti"           request-id
    "iat"           now
    "exp"           (+ now ttl-seconds)
    token-use-claim token-use}))

(defenterprise-schema sign-identity :- :string
  "A JWT signed with the JWT SSO shared secret, naming the user as JWT SSO login does and binding the request. Throws a
  400 `not-configured` when the shared secret isn't set or the URL's origin isn't allowed to receive identity."
  :feature :sso-jwt
  [{:keys [user url] :as identity-request} :- ::http-request.schema/identity-request]
  (let [secret         (sso-settings/jwt-shared-secret)
        request-origin (http-request/origin url)]
    (when (str/blank? secret)
      (throw (not-configured (tru "Sending the user''s identity requires the JWT shared secret, which isn''t set."))))
    (check-origin request-origin)
    ;; string keys throughout, and the request's claims last, so an attribute setting named like one of them (`aud`)
    ;; is replaced rather than sent twice
    (jwt/sign (merge (user-claims user) (request-claims identity-request request-origin (buddy-util/now)))
              secret
              {:alg :hs256})))
