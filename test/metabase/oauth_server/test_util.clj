(ns metabase.oauth-server.test-util
  "Helpers for tests that exercise the OAuth server."
  (:require
   [clojure.string :as str]
   [metabase.oauth-server.api.oauth :as api.oauth]
   [metabase.oauth-server.schema :as oauth-server.schema]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [oidc-provider.util :as oidc-util]
   [toucan2.core :as t2])
  (:import
   (java.util Base64)))

(set! *warn-on-reflection* true)

(defn reset-token-throttlers!
  "Clear failed attempts counted by the OAuth token endpoint."
  []
  (doseq [throttler [@#'api.oauth/token-client-throttler @#'api.oauth/token-ip-throttler]]
    (reset! (:attempts throttler) '())))

(def ^:private redirect-uri
  "https://example.com/callback")

(defn create-client!
  "Insert a confidential OAuth client that may ask for `mb:full`, with `overrides` for any of its columns, and return it
  with its plaintext `:client_secret`."
  [& {:as overrides}]
  (let [secret   (oidc-util/generate-client-secret)
        [client] (t2/insert-returning-instances!
                  :model/OAuthClient
                  (merge {:client_id          (str (random-uuid))
                          :client_type        "confidential"
                          :client_secret_hash (oidc-util/hash-client-secret secret)
                          :redirect_uris      [redirect-uri]
                          :client_name        "Heron CLI"
                          :grant_types        ["authorization_code" "refresh_token"]
                          :response_types     ["code"]
                          :scopes             ["mb:full"]
                          :application_type   "web"
                          :registration_type  "dynamic"}
                         overrides))]
    (assoc client :client_secret secret)))

(defn insert-token!
  "Insert a row of `model`, OAuthAccessToken or OAuthRefreshToken, for the User with `user-id` and the client
  `client-id`, with `columns` over its defaults, storing a new token hashed as an issued one is. Returns the row's `:id`
  and the plaintext `:token`."
  [model user-id client-id columns]
  (let [token (str (random-uuid))]
    {:id    (first (t2/insert-returning-pks! model (merge {:token     (oidc-util/hash-token token)
                                                           :user_id   user-id
                                                           :client_id client-id
                                                           :scope     ["mb:full"]}
                                                          columns)))
     :token token}))

(defmacro with-oauth-client
  "Execute `body` with a freshly registered `oauth_client` row, binding `client-id-binding` to its
   `client_id`, and delete the row when `body` exits. Save test tokens against this client id —
   see [[metabase.oauth-server.core/resolve-access-token]] for why a token needs a live client."
  [[client-id-binding] & body]
  `(mt/with-temp [:model/OAuthClient {~client-id-binding :client_id}
                  {:client_id         (str (random-uuid))
                   :redirect_uris     ["https://example.com/callback"]
                   :grant_types       ["authorization_code"]
                   :response_types    ["code"]
                   :scopes            ["openid"]
                   :registration_type "static"}]
     ~@body))

(defmacro with-access-token-id
  "Execute `body` with `token-id-binding` bound to the id of an access token of the User with `user-id` for the built-in
  JWT bearer client, and delete the token when `body` exits."
  [[token-id-binding user-id] & body]
  `(mt/with-temp [:model/OAuthAccessToken {~token-id-binding :id} {:token     (str (random-uuid))
                                                                   :user_id   ~user-id
                                                                   :client_id oauth-server.schema/jwt-bearer-client-id
                                                                   :scope     ["agent:query:run"]
                                                                   :expiry    (u/wallclock-ms-in 3600000)}]
     ~@body))

(defn register-client!
  "Register a confidential client through `POST /oauth/register`, asking for `scopes`;
  `oauth-server-dynamic-registration-enabled` has to be on. Registering repeatedly is fine: the per-IP throttle counts
  only failed attempts."
  [scopes & {:as overrides}]
  (binding [client/*url-prefix* ""]
    (client/client :post 201 "oauth/register"
                   (merge {:redirect_uris              [redirect-uri]
                           :client_name                "Test Client"
                           :grant_types                ["authorization_code" "refresh_token"]
                           :response_types             ["code"]
                           :scope                      (str/join " " scopes)
                           :token_endpoint_auth_method "client_secret_basic"}
                          overrides))))

(defn hidden-field
  [body field]
  (second (re-find (re-pattern (str "name=\"" field "\"[^>]*value=\"([^\"]*)\"")) body)))

(defn csrf-cookie
  [response]
  (or (get-in response [:cookies "metabase.OAUTH_CSRF" :value])
      (let [set-cookie (get-in response [:headers "Set-Cookie"])]
        (some #(when (string? %) (second (re-find #"metabase\.OAUTH_CSRF=([a-f0-9]+)" %)))
              (cond
                (string? set-cookie)     [set-cookie]
                (sequential? set-cookie) set-cookie
                :else                    [])))))

(defn query-param
  [url param]
  (when-let [query (second (str/split (str url) #"\?" 2))]
    (some (fn [pair]
            (let [[k v] (str/split pair #"=" 2)]
              (when (= k param) v)))
          (str/split query #"&"))))

(defn consent-page
  "`GET /oauth/authorize` as `user`. Returns the full response whatever its status."
  [user client-id scopes]
  (binding [client/*url-prefix* ""]
    ;; `/oauth/authorize` answers a stale session with a login 302, not the 401 the test client retries, so revalidate
    ;; the session first
    (mt/user-http-request user :get 200 "api/user/current")
    (mt/user-http-request-full-response
     user :get "oauth/authorize"
     :client_id     client-id
     :redirect_uri  redirect-uri
     :response_type "code"
     :scope         (str/join " " scopes)
     :state         "test-state")))

(defn- approve!
  [user client-id consent]
  (let [body    (:body consent)
        offered (hidden-field body "scope")]
    (binding [client/*url-prefix* ""]
      (mt/user-http-request-full-response
       user :post 302 "oauth/authorize/decision"
       {:request-options {:headers {"content-type" "application/x-www-form-urlencoded"
                                    "cookie"       (str "metabase.OAUTH_CSRF=" (csrf-cookie consent))}}}
       {:approved      "true"
        :csrf_token    (hidden-field body "csrf_token")
        :params_sig    (hidden-field body "params_sig")
        :client_id     client-id
        :redirect_uri  redirect-uri
        :response_type "code"
        :scope         offered
        :granted_scope (vec (str/split offered #" "))
        :state         "test-state"}))))

(defn basic-auth
  [client-id client-secret]
  (str "Basic " (.encodeToString (Base64/getEncoder)
                                 (.getBytes (str client-id ":" client-secret) "UTF-8"))))

(defn- token-request!
  [client params & {:keys [expected-status] :or {expected-status 200}}]
  (binding [client/*url-prefix* ""]
    (client/client :post expected-status "oauth/token"
                   {:request-options {:headers {"content-type"  "application/x-www-form-urlencoded"
                                                "authorization" (basic-auth (:client_id client)
                                                                            (:client_secret client))}}}
                   params)))

(defn authorization-code!
  "Approve `client` as `user` for `scopes` on the consent page and return the authorization code it redirects with."
  [user client scopes]
  (let [decision (approve! user (:client_id client) (consent-page user (:client_id client) scopes))]
    (query-param (get-in decision [:headers "Location"]) "code")))

(defn grant!
  "Drive the public authorization-code flow as `user` for `client` and return the token response."
  [user client scopes]
  (token-request! client {:grant_type   "authorization_code"
                          :code         (authorization-code! user client scopes)
                          :redirect_uri redirect-uri}))

(defn refresh!
  [client refresh-token & {:as opts}]
  (token-request! client {:grant_type "refresh_token" :refresh_token refresh-token} opts))

(defn read-registration
  [client & {:keys [expected-status] :or {expected-status 200}}]
  (binding [client/*url-prefix* ""]
    (client/client :get expected-status (str "oauth/register/" (:client_id client))
                   {:request-options
                    {:headers {"authorization" (str "Bearer " (:registration_access_token client))}}})))

(defn current-user-with-bearer
  [access-token & {:keys [expected-status] :or {expected-status 200}}]
  (binding [client/*url-prefix* ""]
    (client/client :get expected-status "api/user/current"
                   {:request-options {:headers {"authorization" (str "Bearer " access-token)}}})))
