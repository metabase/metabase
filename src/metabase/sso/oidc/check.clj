(ns metabase.sso.oidc.check
  "OIDC configuration validation.

   Validates OIDC provider configuration by probing the discovery document
   and testing client credentials against the token endpoint."
  (:require
   [clojure.string :as str]
   [metabase.sso.oidc.discovery :as discovery]
   [metabase.sso.oidc.http :as oidc.http]
   [metabase.util :as u]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(defn check-discovery
  "Validate that the issuer's discovery document is fetchable and contains required endpoints.

   Invalidates the cache first to ensure a fresh fetch, then checks for authorization,
   token, and JWKS endpoints.

   Returns `{:step :discovery, :success bool, :error str?, :token-endpoint str?}`."
  [issuer-uri]
  (discovery/invalidate-cache! issuer-uri)
  (let [doc (discovery/discover-oidc-configuration issuer-uri)]
    (if (nil? doc)
      {:step    :discovery
       :success false
       :error   (str "Could not fetch OIDC discovery document from " issuer-uri)}
      (let [config {:discovery-document doc}]
        (if (discovery/validate-configuration config)
          {:step           :discovery
           :success        true
           :token-endpoint (discovery/get-token-endpoint config)}
          {:step    :discovery
           :success false
           :error   "Discovery document is missing required endpoints (authorization, token, or JWKS)"})))))

(def ^:private entra-token-hosts
  "Well-known Entra ID token endpoints."
  #{"login.microsoftonline.com"
    "login.windows.net"
    "login.microsoft.com"
    "login-us.microsoftonline.com"
    "login.microsoftonline.us"
    "login.partner.microsoftonline.cn"
    "login.chinacloudapi.cn"})

(defn- entra-token-endpoint?
  [token-endpoint]
  (contains? entra-token-hosts (some-> token-endpoint java.net.URI. .getHost u/lower-case-en)))

(defn- client-credentials-scopes
  "Return the list of scopes to use for a client_credentials request for the given `token-endpoint`.

  For most endpoints, this just returns `scopes`, but some endpoints might need to modify the scopes. Entra ID, for
  example, requires a .default scope."
  [token-endpoint client-id scopes]
  (if (and (entra-token-endpoint? token-endpoint)
           (not-any? #(str/ends-with? % "/.default") scopes))
    ;; Entra ID only issues client_credentials tokens for a `{resource}/.default` scope (AADSTS1002012). When none is
    ;; configured, ask for a token for the app itself, which needs no API permissions and should work for most setups.
    (conj (vec scopes) (str client-id "/.default"))
    scopes))

(def ^:private probe-refused-error-codes
  "RFC 6749 token error codes with which an IdP refuses the client_credentials request itself. They do not say
  whether the client ID and secret are right; `invalid_client` does."
  #{"unsupported_grant_type" "unauthorized_client" "invalid_grant" "invalid_request"})

(defn check-credentials
  "Validate client credentials by POSTing a client_credentials grant to the token endpoint.

   Interprets the response:
   - HTTP 200 → credentials confirmed valid
   - `unsupported_grant_type` / `unauthorized_client` / `invalid_grant` / `invalid_request` → inconclusive (the IdP
     refused the client_credentials request itself, and may not have checked the secret)
   - `invalid_client` → invalid credentials
   - Other errors → reported as-is

   Returns `{:step :credentials, :success bool, :verified bool, :error str?}`.
   When `:verified` is false, the IdP did not confirm the credentials but didn't reject them either."
  [token-endpoint client-id client-secret scopes]
  (try
    (let [response   (oidc.http/oidc-post token-endpoint
                                          {:form-params {:grant_type    "client_credentials"
                                                         :client_id     client-id
                                                         :client_secret client-secret
                                                         :scope         (str/join " " (client-credentials-scopes token-endpoint client-id scopes))}
                                           :coerce      :always})
          status     (:status response)
          body       (:body response)
          error-code (or (:error body)
                         (when (string? body) body))]
      (cond
        (= 200 status)
        {:step :credentials :success true :verified true}

        (contains? probe-refused-error-codes error-code)
        {:step :credentials :success true :verified false}

        (= "invalid_client" error-code)
        {:step :credentials :success false :verified true :error "Invalid client ID or client secret"}

        :else
        {:step     :credentials
         :success  false
         :verified true
         :error    (str "Unexpected response from token endpoint (HTTP " status "): "
                        (or (:error_description body) error-code body))}))
    (catch Exception e
      (log/warnf "OIDC credential check failed for %s: %s" token-endpoint (ex-message e))
      {:step     :credentials
       :success  false
       :verified false
       :error    (str "Could not connect to token endpoint: " (.getMessage e))})))

(defn check-oidc-configuration
  "Run full OIDC configuration validation: discovery then credentials.

   Parameters:
   - issuer-uri: The OIDC issuer URL
   - client-id: OAuth2 client ID
   - client-secret: OAuth2 client secret
   - scopes: OAuth2 scopes to request (e.g. `[\"openid\" \"email\" \"profile\"]`)

   Returns `{:ok bool, :discovery {...}, :credentials {...}}`."
  [issuer-uri client-id client-secret scopes]
  (let [disc (check-discovery issuer-uri)]
    (if-not (:success disc)
      {:ok false :discovery disc}
      (let [cred (check-credentials (:token-endpoint disc) client-id client-secret scopes)]
        {:ok          (:success cred)
         :discovery   disc
         :credentials cred}))))
