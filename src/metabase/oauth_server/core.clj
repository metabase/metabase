(ns metabase.oauth-server.core
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.api-scope.core :as api-scope]
   [metabase.mcp.core :as mcp]
   [metabase.oauth-server.db :as oauth-server.db]
   [metabase.oauth-server.last-use]
   [metabase.oauth-server.models.oauth-client]
   [metabase.oauth-server.query]
   [metabase.oauth-server.scopes :as scopes]
   [metabase.oauth-server.settings :as oauth-settings]
   [metabase.oauth-server.store :as store]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [oidc-provider.core :as oidc]
   [oidc-provider.protocol :as oidc.proto]
   [oidc-provider.store :as oidc.store]
   [potemkin :as p]))

(set! *warn-on-reflection* true)

(comment metabase.oauth-server.last-use/keep-me
         metabase.oauth-server.models.oauth-client/keep-me
         metabase.oauth-server.query/keep-me)

(p/import-vars
 [metabase.oauth-server.last-use
  clear-client-use-cache!
  set-client-last-used-at-if-due!])

(p/import-vars
 [metabase.oauth-server.models.oauth-client
  revoke-clients!])

(p/import-vars
 [metabase.oauth-server.query
  client-from-and-joins
  client-last-used-expr
  client-status-expr
  client-token-holders-query
  live-token-count-expr
  live-token-user-count-expr
  user-holds-token-expr])

(def full-access-scope
  "The OAuth scope string that grants a bearer token full, user-equivalent access to the
   general REST API. The session-middleware bearer bridge maps a token carrying this scope
   onto the unrestricted scope sentinel (see [[metabase.server.middleware.session]])."
  scopes/full-access)

;; Cache holds `{:site-url <string>, :provider <Provider>}`. Every endpoint baked into the provider config is
;; derived from the Site URL (see [[build-provider-config]]), so a changed Site URL must rebuild the provider --
;; otherwise discovery keeps advertising the stale issuer/endpoints (e.g. http:// behind a TLS-terminating proxy
;; after the operator corrects Site URL to https://).
(defonce ^:private provider (atom nil))

(defn supported-scopes
  "All OAuth scopes intended to be advertised in the server's discovery metadata (`scopes-supported`)."
  []
  (-> (sorted-set)
      (into (mcp/v2-scopes))
      (disj "mb:full") ;; mb:full should not appear so clients don't find it; they can still register with it (e.g., CLI)
      vec))

(defn registered-scopes-only
  "The space-delimited `scope` string with every scope that is not registered via
  [[metabase.api-scope.core/defscope]] removed, keeping the requested order, or nil when none remain."
  [scope]
  (some->> (str/split (str scope) #"\s+")
           (filter api-scope/registered-scope?)
           seq
           (str/join " ")))

(defn- widen-to-grant-ceiling
  "`client` with the scopes it lacks from `mcp-scopes` appended to its `:scopes` when it is dynamically registered,
   and those it lacks from `ceiling` too while `registration-enabled?`. Any other `client`, nil included, is returned
   unchanged."
  [client registration-enabled? mcp-scopes ceiling]
  (cond-> client
    (= "dynamic" (:registration-type client))
    (update :scopes (fn [scopes]
                      (into (vec scopes)
                            (comp (remove (set scopes)) (distinct))
                            (cond-> mcp-scopes registration-enabled? (concat ceiling)))))))

(defn- wrap-client-reads
  [client-store f]
  (reify oidc.proto/ClientStore
    (get-client [_ client-id]
      (f (oidc.proto/get-client client-store client-id)))
    (register-client [_ client-config]
      (oidc.proto/register-client client-store client-config))
    (update-client [_ client-id updated-config]
      (oidc.proto/update-client client-store client-id updated-config))))

(defn- with-default-grant-ceiling
  "`client-store` with [[widen-to-grant-ceiling]] applied to every client it reads, using the MCP surface's scopes,
   [[supported-scopes]], and the dynamic-registration setting."
  [client-store]
  ;; A registration `scope` can only widen what a client may later request, never narrow it: MCP clients register with
  ;; the narrow scope they start from and then step up on the same `client_id`, which a per-client snapshot would
  ;; refuse. Applied on read, so a client registered before a scope existed can still request it. Every read sees the
  ;; widened `:scopes`, including the RFC 7592 client read (`GET /oauth/register/:client-id`).
  ;;
  ;; The MCP scopes are added whatever the *registration* setting says: turning registration off blocks new clients, but
  ;; a client that registered with the baseline must still be able to step up, or its `/authorize` is a bare 400. Each
  ;; scope still needs the user's consent. The ceiling, [[supported-scopes]], is added only while registration is
  ;; enabled. Since the Agent API was removed, [[supported-scopes]] holds only MCP scopes, so the ceiling adds a scope
  ;; only when another surface advertises one.
  ;;
  ;; The MCP kill switch stops the MCP part of the widening: with MCP off, no surface serves those scopes.
  (wrap-client-reads client-store
                     (fn [client]
                       (widen-to-grant-ceiling client
                                               (oauth-settings/oauth-server-dynamic-registration-enabled)
                                               (when (mcp/mcp-enabled?) (mcp/v2-scopes))
                                               (supported-scopes)))))

(defn- without-revoked-clients
  [client-store]
  ;; The library has no notion of a revoked client but refuses one it cannot read, so hiding the row is what fails
  ;; `/oauth/authorize`, the token exchange, a refresh, and the RFC 7592 read.
  (wrap-client-reads client-store #(when-not (:revoked-at %) %)))

(def ^:private scheme-default-port
  {"http" 80, "https" 443})

(defn- canonical-resource-uri
  "Canonical form of a resource identifier, for comparing indicators that clients spell differently.

  Lowercases scheme and host, elides the scheme's default port, and trims a trailing slash. Query and fragment are
  dropped: the canonical form has neither, and ignoring them can only cause narrowing, never widening. Returns nil for
  anything that is not an absolute URI, which then matches nothing.

  Per RFC 3986 the scheme and host are case-insensitive and the default port is elidable; the path is neither, so
  `/API/v2` deliberately does not canonicalize to `/api/v2`."
  [s]
  (when s
    (try
      (let [^java.net.URI uri (java.net.URI. (str s))
            scheme            (some-> (.getScheme uri) u/lower-case-en)
            ;; `.getHost` is nil for a host java.net.URI considers non-conformant -- notably one with an
            ;; underscore, which is routine for Docker Compose / k8s service names and which Metabase's own
            ;; `u/url?` accepts. Reading the authority instead keeps those canonicalizing; a nil host here
            ;; would return nil, match nothing, and disable narrowing instance-wide and silently.
            authority         (some-> (.getAuthority uri) u/lower-case-en)
            [host port]       (when authority
                                (if-let [[_ h p] (re-matches #"(?:[^@]*@)?(.*?)(?::(\d+))?" authority)]
                                  [h (some-> p parse-long)]
                                  [authority nil]))
            path              (or (.getPath uri) "")]
        (when (and scheme (not-empty host))
          (str scheme "://" host
               (when-not (or (nil? port) (= port (scheme-default-port scheme)))
                 (str ":" port))
               (cond-> path
                 (and (> (count path) 1) (str/ends-with? path "/"))
                 (subs 0 (dec (count path)))))))
      (catch java.net.URISyntaxException _ nil))))

(defn- mcp-endpoint-paths-by-url
  "Return the MCP endpoint paths keyed by their [[canonical-resource-uri]] under the Site URL."
  []
  (into {} (keep (fn [path] (some-> (canonical-resource-uri (str (system/site-url) path)) (vector path))))
        (mcp/mcp-endpoint-paths)))

(defn mcp-resource-url
  "Return the canonical MCP endpoint's RFC 8707 resource indicator under the Site URL.

  Return nil when no Site URL is set."
  []
  (some-> (system/site-url) (str (mcp/mcp-canonical-path))))

(defn mcp-endpoint-resource?
  "Return whether every RFC 8707 indicator in `resources` names the MCP endpoint.

  Return true when `resources` names none. `resources` is a string or a sequence of strings.
  Compare each string's [[canonical-resource-uri]] with the Site URL joined to each of
  [[metabase.mcp.core/mcp-endpoint-paths]]."
  [resources]
  (every? (comp (mcp-endpoint-paths-by-url) canonical-resource-uri) (cond-> resources (string? resources) vector)))

(defn- build-provider-config
  "Build the configuration map for the OAuth provider from Metabase settings."
  []
  (let [base-url (system/site-url)]
    {:issuer                         base-url
     :authorization-endpoint         (str base-url "/oauth/authorize")
     :token-endpoint                 (str base-url "/oauth/token")
     :registration-endpoint          (str base-url "/oauth/register")
     :revocation-endpoint            (str base-url "/oauth/revoke")
     :access-token-ttl-seconds       (oauth-settings/oauth-server-access-token-ttl)
     :authorization-code-ttl-seconds (oauth-settings/oauth-server-authorization-code-ttl)
     :refresh-token-ttl-seconds      (oauth-settings/oauth-server-refresh-token-ttl)
     :client-store                   (with-default-grant-ceiling (without-revoked-clients (store/create-client-store)))
     :code-store                     (store/create-authorization-code-store)
     :token-store                    (store/create-token-store)
     ;; OIDC provider requires a vector.
     :scopes-supported               (supported-scopes)
     :rotate-refresh-tokens          true}))

(defn- create-provider
  "Create a new OAuth provider instance."
  []
  (oidc/create-provider (build-provider-config)))

(defn get-provider
  "Returns the current provider instance, (re)creating it when absent or when the Site URL has changed."
  []
  (let [site-url (system/site-url)]
    (:provider
     (swap! provider
            (fn [cached]
              (if (and cached (= (:site-url cached) site-url))
                cached
                {:site-url site-url, :provider (create-provider)}))))))

(defn reset-provider!
  "Reset the provider cache to nil. Useful for testing."
  []
  (reset! provider nil))

(defn extract-bearer-token
  "Extract the bearer token from the Authorization header of a Ring request."
  [request]
  (when-let [auth (get-in request [:headers "authorization"])]
    (when (str/starts-with? (u/lower-case-en auth) "bearer ")
      (str/trim (subs auth 7)))))

(defn access-token-unrevoked?
  "Whether the OAuthAccessToken with `access-token-id` still exists, neither it nor its user's grant to its client is
  revoked, and its client exists and is not revoked. For a credential minted from the token. Its expiry is not checked: such a
  credential has its own, and a client replaces an expired token without the user doing anything."
  [access-token-id]
  (boolean (some-> (oauth-server.db/unrevoked-access-token-client-id access-token-id)
                   oauth-server.db/active-oauth-client-exists?)))

(defn resolve-access-token
  "Validate an OAuth bearer access token string against the token store. Returns
   `{:user-id <int> :scopes <set-of-strings> :access-token-id <int> :client-id <string>}` on success, or nil on
   failure (unknown, expired, or revoked token, a token whose issuing client is gone or revoked, a token with no
   associated user, or a token whose user has since been deactivated).

   The `is_active` gate here is defense in depth, not the primary control: deactivating a user through
   the model publishes `:event/user-update`, and `metabase.oauth-server.events.revoke-on-deactivation` then
   stamps `revoked_at` on every token, which the store lookup above already filters on. This gate covers
   the paths that don't go through the model — a direct SQL or migration update of `core_user`, a
   restored backup — and keeps the invariant local to the one resolver every bearer caller shares (the
   v1 MCP transport dispatches straight on the returned `:user-id` with no re-check of its own). It costs
   one indexed primary-key lookup per bearer request.

   This is the single token-resolution lookup shared by the MCP transport and the core
   session middleware's bearer-token bridge — keep it the only place an access token is
   turned into a user identity + scope set."
  [token-string]
  (when (seq token-string)
    (when-let [provider (get-provider)]
      (when-let [token-data (oidc.store/get-access-token (:token-store provider) token-string)]
        (let [expiry (:expiry token-data)]
          (when (and (or (nil? expiry)
                         (t/after? (t/instant expiry) (t/instant)))
                     ;; Fail closed if the issuing client is gone or revoked.
                     (oauth-server.db/active-oauth-client-exists? (:client-id token-data)))
            (when-let [user-id (some-> (:user-id token-data) parse-long)]
              (when (oauth-server.db/active-user-exists? user-id)
                {:user-id         user-id
                 :scopes          (or (some->> (:scope token-data) (into #{})) #{})
                 :access-token-id (:id token-data)
                 :client-id       (:client-id token-data)}))))))))

(defenterprise jwt-bearer-grant-enabled?
  "Return whether JWT authentication is enabled and configured.

  The JWT bearer grant (RFC 7523) requires this. Always false on OSS."
  metabase-enterprise.sso.integrations.jwt
  []
  false)
