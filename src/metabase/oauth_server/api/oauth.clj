(ns metabase.oauth-server.api.oauth
  "OAuth protocol endpoints. Mounted under `/oauth/`."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.mac :as mac]
   [buddy.core.nonce :as nonce]
   [clojure.string :as str]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.macros :as api.macros]
   [metabase.mcp.core :as mcp]
   [metabase.oauth-server.consent-page :as consent-page]
   [metabase.oauth-server.core :as oauth-server]
   [metabase.oauth-server.db :as oauth-server.db]
   [metabase.oauth-server.jwt-bearer :as jwt-bearer]
   [metabase.oauth-server.models.oauth-client-event :as client-event]
   [metabase.oauth-server.settings :as oauth-settings]
   [metabase.request.core :as request]
   [metabase.server.middleware.security :as mw.security]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli.schema :as ms]
   [metabase.util.throttle :as u.throttle]
   [oidc-provider.core :as oidc]
   [oidc-provider.protocol :as proto]
   [oidc-provider.registration :as reg]
   [oidc-provider.store :as oidc.store]
   [oidc-provider.token-endpoint :as oidc.token-endpoint]
   [oidc-provider.util :as oidc-util]
   [ring.util.response :as response]
   [throttle.core :as throttle])
  (:import
   (clojure.lang ExceptionInfo)
   (java.net URI URISyntaxException URLEncoder)
   (java.time Clock)))

(set! *warn-on-reflection* true)

(def ^:private csrf-cookie-name "metabase.OAUTH_CSRF")

(defn- generate-csrf-token
  "Generate a random 32-hex-char CSRF token."
  []
  (codecs/bytes->hex (nonce/random-bytes 16)))

(defn- site-path-prefix
  "Path component of site-url with no trailing slash (e.g. `/metabase` when Metabase is hosted
   under a subpath), or an empty string when site-url has no path or is unset."
  []
  (or (some-> (system/site-url) (URI.) (.getPath) (str/replace #"/$" "") not-empty)
      ""))

(defn- csrf-cookie-opts
  "Cookie options for the CSRF cookie. Sets `:secure` when site-url is HTTPS.
   The cookie `:path` is the path the *browser* sees, so it must include the subpath prefix
   when Metabase is hosted under one — otherwise the cookie is never sent back with the
   consent form POST and CSRF validation fails."
  [max-age]
  (cond-> {:http-only true
           :same-site :strict
           :path      (str (site-path-prefix) "/oauth/authorize")
           :max-age   max-age}
    (some-> (system/site-url) (str/starts-with? "https"))
    (assoc :secure true)))

(defn- canonical-params-string
  "Deterministic serialization of oauth-params for HMAC signing.
   Sorts by key name, uses pr-str for values to avoid ambiguity with special characters."
  [oauth-params]
  (->> oauth-params
       (remove (comp nil? val))
       (sort-by (comp name key))
       (map (fn [[k v]] (str (name k) "=" (pr-str v))))
       (str/join "\n")))

(defn- sign-oauth-params
  "HMAC-SHA256 the canonical oauth-params string using the CSRF token as key."
  [csrf-token oauth-params]
  (codecs/bytes->hex
   (mac/hash (canonical-params-string oauth-params)
             {:key csrf-token :alg :hmac+sha256})))

(defn- verify-oauth-params-signature
  "Verify that the HMAC signature matches the oauth-params."
  [csrf-token oauth-params signature]
  (mac/verify (canonical-params-string oauth-params)
              (codecs/hex->bytes signature)
              {:key csrf-token :alg :hmac+sha256}))

(def ^:private oauth-param-keys
  "The set of OAuth authorization parameters that are signed and verified."
  [:client_id
   :code_challenge
   :code_challenge_method
   :nonce
   :redirect_uri
   :resource
   :response_type
   :scope
   :state])

(defn- truncate
  "Truncate a string to `max-len` characters, appending \"...\" if truncated."
  [s max-len]
  {:pre [(> max-len 3)]}
  (if (> (count s) max-len)
    (str (subs s 0 (- max-len 3)) "...")
    s))

(defn- scope-tokens
  "Split a space-separated OAuth `scope` value into its distinct scope strings, in first-seen order. Returns nil when
  blank."
  [scope-param]
  ;; deduplicate to keep repeated scope out of granted token
  (some-> scope-param str str/trim not-empty (str/split #"\s+") distinct vec))

(defn- requested-scope-descriptions
  "Turn the space-separated OAuth `scope` value into a vector of `{:scope :description :full-access? :locked?}` maps for
   the consent page, so the user sees exactly what the client is asking for. Scopes in [[metabase.mcp.core/v2-scopes]] come
   first in that order, then the rest in request order. `:locked?` marks an MCP baseline scope, which is always granted;
   `:full-access?` marks the full account access scope. Falls back to the raw scope string when a scope has no
   registered human-readable description. Returns nil when no scope was requested."
  [scope-param]
  (when-let [scopes (scope-tokens scope-param)]
    (let [rank (zipmap (mcp/v2-scopes) (range))]
      (->> scopes
           ;; `sort-by` is stable, so unranked scopes keep their request order
           (sort-by #(rank % (count rank)))
           (mapv (fn [s]
                   {:scope        s
                    :description  (or (some-> (api-scope/scope-description s) str) s)
                    ;; Flag the broad first-party grant so the consent page can warn about it without
                    ;; hardcoding the scope string in the view.
                    :full-access? (= s oauth-server/full-access-scope)
                    :locked?      (mcp/v2-baseline-scope? s)}))))))

(defn- form-values
  "A form field that may repeat, as a vector: Ring decodes one value to a string and several to a vector."
  [v]
  (cond
    (nil? v)        []
    (sequential? v) (vec v)
    :else           [v]))

(defn- granted-scopes
  "The scopes an approved decision grants, in offered order: every `offered` scope the user `chosen`, plus every
   offered MCP baseline scope, which the consent page shows as always granted. Returns nil when `chosen` names a scope
   that was not offered."
  [offered chosen]
  (when (every? (set offered) chosen)
    (filterv (some-fn (set chosen) mcp/v2-baseline-scope?) offered)))

;;; ------------------------------------------- Error descriptions ------------------------------------------------

;;; Fixed strings, never echoing what the request sent, and within the RFC 6749 section 5.2 character set.

(def ^:private invalid-authorization-request-description "The authorization request is invalid.")

(def ^:private invalid-token-request-description "The token request is invalid.")

(def ^:private invalid-target-description
  "The resource parameter must be an absolute URI without a fragment.")

(def ^:private not-held-scope-description
  "None of the requested scopes were granted to this refresh token. Omit scope to refresh with the original grant.")

(defn- narrowed-away-scope-description
  "The `error_description` for an authorization or refresh request in which no requested scope is accepted by the
  resource."
  []
  ;; Names only the server's own MCP resource URL: the client's `resource` may hold characters RFC 6749 forbids here.
  ;; A request with no `resource` of its own gets here in two ways: a refresh narrowed to its token's resource, and a
  ;; re-signed consent form, since the decision endpoint doesn't apply [[with-default-mcp-resource]]. Only the refresh
  ;; shows this text to the client: the decision endpoint answers every failure with
  ;; `invalid-authorization-request-description`. The provider cannot be built without a Site URL, so the URL is
  ;; always there.
  (str "The requested scopes are not accepted by the requested resource. "
       "The MCP server's resource URL is " (oauth-server/mcp-resource-url) "."))

(defn- authorization-server-metadata-url
  "Absolute URL of the RFC 8414 authorization server metadata document, which lists `scopes_supported`."
  []
  (str (system/site-url) "/.well-known/oauth-authorization-server"))

(defn- no-supported-scopes-description
  "The `error_description` for a registration or an authorization request in which no requested scope is grantable,
  see [[metabase.oauth-server.core/grantable-scopes-only]]."
  []
  (str "None of the requested scopes are supported. Request only scopes listed in scopes_supported at "
       (authorization-server-metadata-url)))

(defn- missing-scope-description
  "The `error_description` for an authorization request with no scope."
  []
  (str "The request must include a scope. Request only scopes listed in scopes_supported at "
       (authorization-server-metadata-url)))

(defn- empty-scope-description
  "The `error_description` for a client registration whose `scope` is present but empty."
  []
  (str "The scope must not be empty. Omit scope, or include only scopes listed in scopes_supported at "
       (authorization-server-metadata-url)))

(defn- invalid-client-metadata-response
  "The RFC 7591 `invalid_client_metadata` 400 for a registration this endpoint refuses before the library sees it."
  [description]
  {:status  400
   :headers {"Content-Type" "application/json"}
   :body    {"error"             "invalid_client_metadata"
             "error_description" description}})

;;; -------------------------------------------- Resource indicators ----------------------------------------------

(defn- malformed-resource?
  "True when any `resource` indicator (a string, or a sequence of strings) is not an absolute URI without a fragment,
   as RFC 8707 section 2 requires."
  [resource]
  ;; oidc-provider validates resource indicators by constructing a `java.net.URI`, so an unparseable one reaches the
  ;; endpoints as a URISyntaxException rather than the ex-info they catch. Checked here before the library sees it,
  ;; which also lets every malformed indicator be answered with the description saying what a valid one looks like.
  (boolean
   (some (fn [r]
           (try
             (let [uri (URI. (str r))]
               (or (not (.isAbsolute uri))
                   (some? (.getFragment uri))))
             (catch URISyntaxException _
               true)))
         (if (string? resource) [resource] resource))))

(defn- check-resource-indicators!
  "Throw the RFC 8707 `invalid_target` error when any `resource` indicator is malformed."
  [resource]
  (when (malformed-resource? resource)
    (throw (ex-info "resource is not a valid indicator" {:error             "invalid_target"
                                                         :error-description invalid-target-description}))))

(defn- may-consent?
  "Whether `request` may consent to an authorization request. Only a personal user that a login session authenticated
  may."
  [request]
  (boolean
   (when-let [user-id (and (:metabase/authed-session-key-hash request)
                           (:metabase-user-id request))]
     (oauth-server.db/personal-user? user-id))))

(defn- redirect-authorization-decision
  "Issue a 302 redirect for an approved or denied authorization decision, clearing the CSRF cookie."
  [provider parsed approved request]
  (let [url (if approved
              (oidc/authorize provider parsed (str (:metabase-user-id request)))
              (oidc/deny-authorization provider parsed "access_denied" "User denied the request"))]
    ;; Record an audit event for the user's decision on this client's registration.
    (client-event/record-decision! (:client_id parsed) (:metabase-user-id request) approved)
    (-> {:status  302
         :headers {"Location" url}
         :body    ""}
        (response/set-cookie csrf-cookie-name "" (csrf-cookie-opts 0)))))

(defn- login-redirect-url
  "Build a redirect URL to the login page that will redirect back to the given path after login.
   Only allows redirecting back to OAuth paths to prevent open-redirect attacks."
  [request]
  (let [site-url    (system/site-url)
        uri         (:uri request)
        query       (:query-string request)
        return-path (when (str/starts-with? uri "/oauth/")
                      (if query (str uri "?" query) uri))
        redirect    (if return-path
                      (str site-url "/auth/login?redirect=" (URLEncoder/encode ^String return-path "UTF-8"))
                      (str site-url "/auth/login"))]
    redirect))

;;; ------------------------------------------------ Throttling ---------------------------------------------------

(def ^:private one-minute-ms (* 60 1000))
(def ^:private one-hour-ms (* 60 one-minute-ms))
(def ^:private max-client-id-length 255)

;; /oauth/token is the highest-risk endpoint: unauthenticated, accepts client credentials,
;; and is the primary target for brute-forcing client secrets or replaying authorization codes.
;; Per-client_id is tight (one agent per client)
(def ^:private token-client-throttler
  (throttle/make-throttler :client-id :attempts-threshold 10 :attempt-ttl-ms one-hour-ms))

;; Per-IP is wider to accommodate many agents behind NAT each doing their own token refresh cycle.
(def ^:private token-ip-throttler
  (throttle/make-throttler :ip-address :attempts-threshold 50 :attempt-ttl-ms one-hour-ms))

;; /oauth/register is unauthenticated and creates server-side state (client records). Without
;; throttling, an attacker can exhaust storage or generate unlimited client_id/secret pairs. Per-IP
;; only since there's no identity at registration time. Threshold allows burst setup of several
;; agents without enabling sustained spam.
(def ^:private registration-throttler
  (throttle/make-throttler :ip-address :attempts-threshold 10 :attempt-ttl-ms one-minute-ms))

;; /oauth/authorize/decision is lower risk (requires authentication + CSRF token), but a
;; compromised session could automate consent-granting. A per-user cap limits the blast radius
;; while allowing setup of many agents in a single session.
(def ^:private authorize-decision-throttler
  (throttle/make-throttler :user-id :attempts-threshold 20 :attempt-ttl-ms one-hour-ms))

(defmacro ^:private with-throttling-429
  "Like [[throttle/with-throttling]], but turns a throttle exception into an
   OAuth-flavoured 429 response (`too_many_requests`) with Retry-After."
  {:style/indent 1}
  [bindings & body]
  `(try
     (throttle/with-throttling ~bindings ~@body)
     (catch ExceptionInfo e#
       (if (u.throttle/throttle-exception? e#)
         (u.throttle/throttle-response e# {:error             "too_many_requests"
                                           :error_description (ex-message e#)})
         (throw e#)))))

(defn- retry-after-seconds
  "Return how many seconds `throttle-key` must wait before another attempt."
  [{:keys [attempts attempts-threshold attempt-ttl-ms]} throttle-key]
  (if-let [[_ blocking-attempt-ms] (nth (filter (fn [[attempt-key]] (= throttle-key attempt-key)) @attempts)
                                        (dec attempts-threshold) nil)]
    (quot (+ 999 (max 0 (- (+ blocking-attempt-ms attempt-ttl-ms) (u.throttle/now-ms)))) 1000)
    0))

(defn- do-with-token-throttling
  "Apply the token throttles to `f`.
   The client limit keys on the stored `client_id` of the client the given ID resolves to, found the same way
   the token request finds it, so the two agree on which client an ID names however the app DB compares strings.
   Requests use only the IP limit when the client ID is missing or names no client."
  [ip-address client-id f]
  (let [client-id (when (seq client-id)
                    (:client_id (oauth-server.db/oauth-client client-id)))
        response  (with-throttling-429 [token-ip-throttler ip-address]
                    (if client-id
                      (with-throttling-429 [token-client-throttler client-id]
                        (f))
                      (f)))]
    (if (= 429 (:status response))
      (let [retry-after (max (retry-after-seconds token-ip-throttler ip-address)
                             (if client-id (retry-after-seconds token-client-throttler client-id) 0))]
        (-> response
            (assoc-in [:headers "Retry-After"] (str retry-after))
            (assoc-in [:body :error_description]
                      (format "Too many attempts! You must wait %d seconds before trying again." retry-after))))
      response)))

;;; ------------------------------------------------ Endpoints ----------------------------------------------------

(api.macros/defendpoint :post "/register"
  :- [:map [:status [:enum 201 400 403 404 429]] [:body :any]]
  "Handles dynamic client registration (RFC 7591)."
  [_route-params
   _query-params
   body :- [:maybe {:decode/api {:enter (fn [body] (when (map? body) body))}}
            ;; the RFC 7591 client metadata we keep -- see the column list in `metabase.oauth-server.store`
            [:map {:closed true}
             [:application_type           {:optional true} [:maybe :string]]
             [:client_name                {:optional true} [:maybe :string]]
             [:client_uri                 {:optional true} [:maybe :string]]
             [:contacts                   {:optional true} [:maybe [:sequential :string]]]
             [:grant_types                {:optional true} [:maybe [:sequential :string]]]
             [:logo_uri                   {:optional true} [:maybe :string]]
             [:redirect_uris              {:optional true} [:maybe [:sequential :string]]]
             [:response_types             {:optional true} [:maybe [:sequential :string]]]
             [:scope                      {:optional true} [:maybe :string]]
             [:token_endpoint_auth_method {:optional true} [:maybe :string]]]]
   request]
  (if-not (oauth-settings/oauth-server-dynamic-registration-enabled)
    {:status  403
     :headers {"Content-Type" "application/json"}
     :body    {"error" "registration_not_supported"}}
    (with-throttling-429 [registration-throttler (request/ip-address request)]
      (or (when-let [provider (oauth-server/get-provider)]
            (cond
              (nil? body)
              (invalid-client-metadata-response "Invalid or missing JSON body")

              ;; Only an omitted `scope` gets the default below; an empty one would register a client that
              ;; can never authorize.
              (and (contains? body :scope) (str/blank? (:scope body)))
              (invalid-client-metadata-response (empty-scope-description))

              ;; A client's registered scopes are the ceiling /authorize checks requests against, so a
              ;; self-nominated wildcard such as `*` would later be granted as one. A scope that is not grantable
              ;; (see [[oauth-server/grantable-scopes-only]]) is therefore never stored: it is dropped below, and the
              ;; response names the scope that was stored (RFC 7591 section 3.2.1). That covers a scope that is not
              ;; registered and a registered scope that only Metabot's tools use. A `scope` that names no grantable
              ;; scope is refused, because the default below is for an omitted `scope` only.
              (and (contains? body :scope) (nil? (oauth-server/grantable-scopes-only (:scope body))))
              (invalid-client-metadata-response (no-supported-scopes-description))

              :else
              (try
                ;; MCP clients frequently omit application_type, scope, and may request
                ;; unsupported grant types. We are required to support poorly-configured
                ;; clients, so we apply sensible defaults here:
                ;; - application_type defaults to "native" (not the RFC default "web") so
                ;;   CLI tools and desktop apps can use HTTP loopback redirects.
                ;; - scope defaults to every scope any surface advertises. That is a ceiling on
                ;;   what the client may later request, not a grant (RFC 7591), and clients derive
                ;;   what to request from discovery metadata rather than from this value.
                (let [body       (cond-> body
                                   (not (contains? body :application_type))
                                   (assoc :application_type "native")
                                   (not (contains? body :scope))
                                   (assoc :scope (str/join " " (oauth-server/supported-scopes)))
                                   (contains? body :scope)
                                   (update :scope oauth-server/grantable-scopes-only)
                                   ;; Remove client_credentials grant type — tokens issued without a
                                   ;; user context are unusable for MCP (validate-bearer-token requires
                                   ;; a valid user-id).
                                   (contains? body :grant_types)
                                   (update :grant_types (fn [gts] (vec (remove #{"client_credentials"} gts)))))
                      response   (oidc/dynamic-register-client provider body)
                      client-id  (:client_id response)]
                  ;; Mark as dynamically registered (the library doesn't know about registration_type)
                  (proto/update-client (:client-store provider) client-id {:registration-type "dynamic"})
                  ;; Open the audit trail for this DCR client with a pending decision.
                  (client-event/record-registration! client-id)
                  {:status  201
                   :headers {"Content-Type" "application/json"}
                   :body    response})
                (catch ExceptionInfo e
                  (reg/registration-error-response
                   (ex-message e)
                   (:error_description (ex-data e)))))))
          {:status 404 :body {:error "not_found"}}))))

(api.macros/defendpoint :get "/register/:client-id"
  :- [:map [:status [:enum 200 401 404]] [:body :map]]
  "Handles client configuration read (RFC 7592)."
  [{:keys [client-id]} :- [:map {:closed true}
                           [:client-id ms/NonBlankString]]
   _query-params
   _body
   request]
  (or (when-let [provider (oauth-server/get-provider)]
        (let [token (oauth-server/extract-bearer-token request)]
          (if (str/blank? token)
            {:status  401
             :headers {"Content-Type" "application/json"}
             :body    {"error" "invalid_token"}}
            (let [{:keys [status body]} (oidc/dynamic-read-client provider client-id token)]
              {:status  status
               :headers {"Content-Type" "application/json"}
               :body    body}))))
      {:status 404 :body {:error "not_found"}}))

(defn- authorization-error-code
  "The RFC 6749 section 4.1.2.1 (or RFC 8707) `error` code for the ex-data of an exception thrown while validating an
   authorization request."
  [{:keys [oauth-error error] :as data}]
  (or oauth-error
      ;; oidc-provider names a code only for its PKCE and resource-indicator errors; its response_type and scope
      ;; errors are told apart by the data they carry, and malformed parameters carry neither.
      error
      (cond
        (contains? data :response-type) "unsupported_response_type"
        (contains? data :requested)     "invalid_scope"
        :else                           "invalid_request")))

(defn- token-error-code
  "The RFC 6749 section 5.2 `error` code for the ex-data of an exception thrown while handling a token request."
  [{:keys [oauth-error error] :as data}]
  (or oauth-error
      error
      ;; oidc-provider names a code only for its PKCE, expired refresh token, and resource-indicator errors. Its other
      ;; grant failures carry the code or refresh token that failed, or the client or redirect URI the grant is bound
      ;; to as `:expected`/`:actual`. Malformed requests carry none of these. A missing `redirect_uri` also carries
      ;; `:code`, and `invalid_grant` is right for it too: the code is consumed by then, so a retry cannot succeed.
      ;; Its scope rejections carry `:requested`, and `invalid_scope` tells the client the scope is at fault.
      (cond
        (or (contains? data :code)
            (contains? data :refresh-token)
            (and (contains? data :expected) (contains? data :actual)))
        "invalid_grant"

        (contains? data :requested)
        "invalid_scope"

        :else
        "invalid_request")))

(defn- error-description
  "The `error_description` for an exception's ex-data: the one it carries, else `fallback`."
  [data fallback]
  (or (:error-description data)
      (:error_description data)
      fallback))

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

(defn narrow-scope-to-resource
  "Narrow an OAuth `scope` string to what the requested `resources` accept.

  An MCP token has one or more MCP `resources` listed and only MCP `resources`. Anything else (including missing
  `resources`) is a REST token. An MCP `resource` matches the current site URL and an MCP path.

  Narrows MCP tokens to only MCP scopes, and REST tokens to anything but MCP scopes. Narrowing is the way we deal with
  mutually exclusive scopes and surfaces. Mixed resources throw invalid_scope. Returns `nil` if there are no scopes
  valid to the resource."
  [resources scope]
  (let [mcp-endpoints (into #{}
                            (map #(canonical-resource-uri (str (system/site-url) %)))
                            (mcp/mcp-endpoint-paths))
        resources-by-type (group-by #(if (mcp-endpoints %) :resource/mcp :resource/rest)
                                    (into #{}
                                          (keep canonical-resource-uri)
                                          (cond-> resources (string? resources) vector)))]
    (cond
      (and (seq (:resource/mcp  resources-by-type))
           (seq (:resource/rest resources-by-type)))
      (throw (ex-info "cannot mix mcp and rest resources in one token"
                      {:oauth-error       "invalid_scope"
                       :error-description "Request a token for MCP resources or for other resources, not both."
                       :resource          resources}))

      (seq (:resource/mcp  resources-by-type))
      (not-empty (str/join " " (filter (set (mcp/v2-scopes)) (scope-tokens scope))))

      :else
      (not-empty (str/join " " (remove (set (mcp/v2-scopes)) (scope-tokens scope)))))))

(defn- token-error-response
  "The token endpoint's response to an exception `e` thrown while handling a token request."
  [e]
  (log/warnf "OAuth token request failed: %s" (ex-message e))
  (let [data  (ex-data e)
        error (token-error-code data)]
    {:status  (if (= error "invalid_client") 401 400)
     :headers {"Content-Type"  "application/json"
               "Cache-Control" "no-store"
               "Pragma"        "no-cache"}
     :body    {:error             error
               :error_description (error-description data invalid-token-request-description)}}))

(defn- scope-to-grant
  "The scope a parsed authorization request may be granted: its requested scopes filtered to the grantable ones (see
  [[oauth-server/grantable-scopes-only]]), then narrowed to the `resource` indicator it names (none means REST). Throws
  `ex-info` carrying `:oauth-error` and `:error-description` when the request names no scope, when none of its scopes
  are grantable, when none of them survive narrowing, or when incompatible resources are requested.

  Applied by the consent page, the decision endpoint, and a refresh that names a `scope`. The consent form's
  signature proves only that the form was not tampered with by a third party: it is keyed by the CSRF token the
  page shows the user, so the user can re-sign anything. The endpoint that issues the code has to apply these
  rules itself.

  Never returns a blank scope. The decision endpoint leans on that: it answers a nil grant with 403 `params_tampered`,
  which is only the right status while the sole way to reach it is a choice naming an unoffered scope. A blank offer
  would make an honest approval look like tampering."
  [parsed]
  {:post [(not (str/blank? %))]}
  ;; A scope-less request would otherwise mint a token with no scopes.
  (when (str/blank? (:scope parsed))
    (throw (ex-info "no scope was requested"
                    {:oauth-error       "invalid_scope"
                     :error-description (missing-scope-description)})))
  (let [;; A client can hold an unregistered scope from before registration validated them, and `scope-matches?` would
        ;; honor `*` or `agent:*` as a wildcard grant, so one must never survive. A client can also hold a registered
        ;; scope that only Metabot's tools use, from before registration stopped storing those; a token could do
        ;; nothing with one. Dropping rather than refusing (RFC 6749 section 3.3) keeps a client that still holds a
        ;; since-deprecated scope able to re-authorize, and the refusal would reach a browser tab rather than the
        ;; client program. Filtered before narrowing, so this filter does not depend on `resource`.
        grantable (or (oauth-server/grantable-scopes-only (:scope parsed))
                      (throw (ex-info "no requested scope is a grantable scope"
                                      {:oauth-error       "invalid_scope"
                                       :error-description (no-supported-scopes-description)})))]
    (or (narrow-scope-to-resource (:resource parsed) grantable)
        (throw (ex-info "no requested scope is accepted by the named resource"
                        {:oauth-error       "invalid_scope"
                         :error-description (narrowed-away-scope-description)
                         :resource          (:resource parsed)})))))

(defn- with-default-mcp-resource
  "The `request` map of `:scope` and `:resource`, with the MCP server's resource indicator as its `:resource` when it
  names none and every grantable scope it asks for (see [[oauth-server/grantable-scopes-only]]) is an MCP scope.
  Returns the map unchanged otherwise, and when no Site URL is set."
  [request]
  (let [mcp-resource (oauth-server/mcp-resource-url)
        scopes       (scope-tokens (oauth-server/grantable-scopes-only (:scope request)))]
    (cond-> request
      (and (empty? (:resource request))
           mcp-resource
           (seq scopes)
           (every? (set (mcp/v2-scopes)) scopes))
      ;; Some MCP clients, Microsoft Copilot Studio among them, never send `resource`. Without this, [[scope-to-grant]]
      ;; reads the request as one for a REST token and drops every MCP scope, leaving nothing to grant. A request that
      ;; also asks for a grantable non-MCP scope stays a REST request, so MCP and REST tokens stay separate. A scope
      ;; that is not grantable does not count, so a request for it alongside MCP scopes gets the MCP resource: a scope
      ;; Metabase no longer registers, such as the retired `agent:table:read`, or a scope that only Metabot's tools
      ;; use.
      (assoc :resource [mcp-resource]))))

(defn- refreshable-token
  "The stored refresh token a refresh `body` names, when oidc-provider would get as far as checking its scope: the
   client authenticates, may use the refresh grant, and owns the token, and the token is unexpired. Otherwise nil.

   Authenticates with oidc-provider's own `authenticate-client`, so a client that fails it gets exactly the error the
   library would give. Skipped when the token does not resolve, which the library rejects without needing this."
  [provider authorization-header {:keys [refresh_token] :as body}]
  (when-let [token-data (some->> (not-empty refresh_token)
                                 (oidc.store/get-refresh-token (:token-store provider)))]
    (let [client (oidc.token-endpoint/authenticate-client body authorization-header (:client-store provider))
          now    (.millis ^Clock (:clock (:provider-config provider)))]
      (when (and (some #{"refresh_token"} (:grant-types client))
                 (= (:client-id token-data) (:client-id client))
                 ;; the token store filters out revoked tokens, not expired ones
                 (let [expiry (:expiry token-data)]
                   (or (nil? expiry) (<= now expiry))))
        token-data))))

(defn- with-refresh-scope-to-grant
  "The token request `body` with the `scope` of a refresh trimmed the same way authorization trims one: scopes that
   are not grantable are dropped and the rest narrowed by [[scope-to-grant]] to the request's `resource`, else the one
   the refresh token was issued for, which is the resource oidc-provider issues the new token for. Scopes the refresh
   token does not hold are then dropped too, as RFC 6749 section 3.3 allows, so a client that always refreshes with the
   same `scope` keeps working after the user declines part of it at consent; the response's `scope` says what was
   granted. Throws `ex-info` carrying `:oauth-error` `invalid_scope` when no requested scope survives.

   When neither the request nor the refresh token names a resource, the body names the one [[with-default-mcp-resource]]
   gives the requested scopes that the token holds, so the new tokens carry it.
   A refresh with no `scope` keeps every scope the token holds, so it names the MCP resource only when every one of
   them, grantable or not, is an MCP scope.

   Trimmed only once [[refreshable-token]] finds the request would reach oidc-provider's scope check, so a dead token,
   another client's token, or bad client credentials still get the library's own answer. A blank `scope` is dropped,
   which RFC 6749 section 6 treats as the original grant; oidc-provider would read it as asking for no scopes and mint
   a token with none. Any other `body` is returned unchanged."
  [provider authorization-header {:keys [grant_type scope resource refresh_token] :as body}]
  (cond
    (not= grant_type "refresh_token")
    body

    (str/blank? scope)
    ;; Only a token with no resource needs anything here. The token is read on every such refresh, but
    ;; [[refreshable-token]], which authenticates the client a second time, runs only for one that needs binding. See
    ;; the `:else` arm for why naming the resource binds the new tokens.
    (let [body         (dissoc body :scope)
          stored       (when (empty? resource)
                         (some->> (not-empty refresh_token) (oidc.store/get-refresh-token (:token-store provider))))
          ;; Not [[with-default-mcp-resource]], which looks only at the grantable scopes.
          mcp-resource (when (and stored
                                  (empty? (:resource stored))
                                  (seq (:scope stored))
                                  (every? (set (mcp/v2-scopes)) (:scope stored)))
                         (oauth-server/mcp-resource-url))]
      (cond-> body
        (and mcp-resource (refreshable-token provider authorization-header body))
        (assoc :resource [mcp-resource])))

    :else
    (if-let [token-data (refreshable-token provider authorization-header body)]
      (let [named     (or (not-empty resource) (:resource token-data))
            held      (into #{} (:scope token-data))
            ;; The default resource comes from the requested scopes that the token holds. A scope that the token does
            ;; not hold is dropped below, so it must not choose the resource: a REST scope that the token does not
            ;; hold, next to an MCP scope that it does, would make this a REST refresh and narrow the MCP scope away.
            ;; When the token holds no requested scope that is grantable, the refresh is refused whatever the
            ;; resource; the whole request then chooses it, so the refusal names the same reason as before.
            in-grant  (str/join " " (filter held (scope-tokens scope)))
            target    (with-default-mcp-resource
                        {:scope    (if (oauth-server/grantable-scopes-only in-grant) in-grant scope)
                         :resource named})
            requested (scope-tokens (scope-to-grant {:scope scope, :resource (:resource target)}))
            ;; oidc-provider splits `scope` on single spaces and stores what it gets, so pass it deduplicated and
            ;; single-spaced.
            granted   (or (not-empty (str/join " " (filter held requested)))
                          (throw (ex-info "no requested scope is held by the refresh token"
                                          {:oauth-error       "invalid_scope"
                                           :error-description not-held-scope-description})))]
        (cond-> (assoc body :scope granted)
          ;; A token issued before MCP and REST tokens were separated holds MCP scopes but no resource. oidc-provider
          ;; checks a refresh's `resource` against the token's only when the token has one, so naming the default
          ;; here binds the new tokens to it and later refreshes need no default.
          (and (empty? named) (seq (:resource target)))
          (assoc :resource (:resource target))))
      body)))

(defn- without-scopes-outside-client-ceiling
  "The authorization request `query-params` with every scope the client may not request removed from its `scope`, as
   RFC 6749 section 3.3 allows. The client's ceiling is the `:scopes` its store returns.

   oidc-provider refuses a whole request when one of its scopes is outside that ceiling, and the refusal reaches the
   user as an error in a browser tab, not the client program. A client can name such a scope in good faith, for
   example one that `scopes_supported` listed when the client last read it and that Metabase has since removed.
   [[with-refresh-scope-to-grant]] treats a scope the refresh token does not hold the same way.

   The kept scopes are joined with one space each, without repeats, whether or not a scope was dropped: the provider
   splits `scope` on a single space, so it would read extra whitespace as an empty scope outside the ceiling.

   Returns `query-params` unchanged when the client is unknown or when it may request none of the scopes, so the
   provider gives its own answer: `invalid_scope` for a request with no scope inside the ceiling."
  [provider {:keys [client_id scope] :as query-params}]
  (let [ceiling (some->> (not-empty client_id) (proto/get-client (:client-store provider)) :scopes set)
        kept    (when ceiling (filter ceiling (scope-tokens scope)))]
    (cond-> query-params
      (seq kept) (assoc :scope (str/join " " kept)))))

(defn- authorization-consent-response
  "Validate the authorization request `query-params` and return the consent page response, which sets the CSRF
   cookie. Throws `ex-info` when the request is invalid; its data may carry `:oauth-error` and `:error-description`."
  [provider query-params request]
  (let [_            (check-resource-indicators! (:resource query-params))
        query-params (without-scopes-outside-client-ceiling provider query-params)
        ;; A blank scope is dropped so the provider validates the rest of the request first; the missing scope is
        ;; then reported as `invalid_scope` by [[scope-to-grant]].
        parsed       (oidc/parse-authorization-request provider
                                                       (cond-> query-params
                                                         (str/blank? (:scope query-params)) (dissoc :scope)))
        ;; Defaulted and narrowed before signing, so the signature binds the resource and the granted scope through
        ;; the consent form round-trip. The decision endpoint takes the resource from the form without defaulting it,
        ;; and narrows again because the user can re-sign the form (see [[scope-to-grant]]). The resource goes on the
        ;; request rather than only shaping the scope, so the code and every token it yields carry it.
        parsed       (with-default-mcp-resource parsed)
        parsed       (assoc parsed :scope (scope-to-grant parsed))
        client       (proto/get-client (:client-store provider) (:client_id parsed))
        csrf-token   (generate-csrf-token)
        oauth-params (select-keys parsed oauth-param-keys)
        params-sig   (sign-oauth-params csrf-token oauth-params)]
    (-> {:status                               200
         :headers                              {"Content-Type" "text/html; charset=utf-8"}
         ;; the page's inline script is nonce'd, so it needs the nonce in `script-src`
         mw.security/script-nonce-response-key true
         :body                                 (consent-page/render-consent-page
                                                {:client-name  (some-> (:client-name client) (truncate 64))
                                                 :nonce        (:nonce request)
                                                 :csrf-token   csrf-token
                                                 :params-sig   params-sig
                                                 :scopes       (requested-scope-descriptions (:scope oauth-params))
                                                 :oauth-params oauth-params})}
        (response/set-cookie csrf-cookie-name csrf-token (csrf-cookie-opts 600)))))

#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case]}
(api.macros/defendpoint :get "/authorize"
  :- [:map [:status [:enum 200 302 400 404]] [:body [:or :string :map]]]
  "Handles the authorization endpoint (GET /oauth/authorize)."
  [_route-params
   query-params :- [:map {:closed true}
                    [:client_id             {:optional true} [:maybe :string]]
                    [:response_type         {:optional true} [:maybe :string]]
                    [:redirect_uri          {:optional true} [:maybe :string]]
                    [:scope                 {:optional true} [:maybe :string]]
                    [:state                 {:optional true} [:maybe :string]]
                    [:code_challenge        {:optional true} [:maybe :string]]
                    [:code_challenge_method {:optional true} [:maybe :string]]
                    [:nonce                 {:optional true} [:maybe :string]]
                    [:resource              {:optional true} [:maybe [:or :string [:sequential :string]]]]]
   _body
   request]
  (if-not (may-consent? request)
    {:status  302
     :headers {"Location" (login-redirect-url request)}
     :body    ""}
    (or (when-let [provider (oauth-server/get-provider)]
          (try
            (authorization-consent-response provider query-params request)
            (catch ExceptionInfo e
              (log/warnf "OAuth authorize request failed: %s" (ex-message e))
              ;; Reported to the user in their own browser, never by redirecting to the client's redirect URI.
              ;; Dynamic registration is unauthenticated, so a client can register any redirect URI it likes, and
              ;; redirecting errors there would turn a link on this host into a zero-click open redirector
              ;; (RFC 9700 section 4.11).
              (let [data  (ex-data e)
                    error (authorization-error-code data)]
                {:status  400
                 :headers {"Content-Type" "application/json"}
                 :body    {:error             error
                           :error_description (error-description data invalid-authorization-request-description)}}))))
        {:status 404 :body {:error "not_found"}})))

(api.macros/defendpoint :post "/authorize/decision"
  :- [:map [:status [:enum 302 400 401 403 404 429]] [:body [:or :string :map]]]
  "Handles the authorization decision (POST /oauth/authorize/decision)."
  [_route-params
   _query-params
   body :- [:map {:closed true, :decode/api {:enter (fn [body] (if (map? body) body {}))}}
            [:csrf_token            {:optional true} [:maybe :string]]
            [:params_sig            {:optional true} [:maybe :string]]
            [:approved              {:optional true} [:maybe :string]]
            [:client_id             {:optional true} [:maybe :string]]
            [:response_type         {:optional true} [:maybe :string]]
            [:redirect_uri          {:optional true} [:maybe :string]]
            [:scope                 {:optional true} [:maybe :string]]
            [:granted_scope         {:optional true} [:maybe [:or :string [:sequential :string]]]]
            [:state                 {:optional true} [:maybe :string]]
            [:code_challenge        {:optional true} [:maybe :string]]
            [:code_challenge_method {:optional true} [:maybe :string]]
            [:nonce                 {:optional true} [:maybe :string]]
            [:resource              {:optional true} [:maybe [:or :string [:sequential :string]]]]]
   request]
  (if-not (may-consent? request)
    {:status  401
     :headers {"Content-Type" "application/json"}
     :body    {:error "unauthorized"}}
    (with-throttling-429 [authorize-decision-throttler (:metabase-user-id request)]
      (or (when-let [provider (oauth-server/get-provider)]
            (let [cookie-token (get-in request [:cookies csrf-cookie-name :value])
                  form-token   (some-> (:csrf_token body) str)
                  auth-params  (select-keys body oauth-param-keys)
                  params-sig   (some-> (:params_sig body) str)]
              (if (or (str/blank? cookie-token)
                      (str/blank? form-token)
                      (not (oidc-util/constant-time-eq? cookie-token form-token)))
                {:status  403
                 :headers {"Content-Type" "application/json"}
                 :body    {:error "csrf_validation_failed"}}
                (let [approved (= "true" (str (:approved body)))]
                  (try
                    (check-resource-indicators! (:resource auth-params))
                    (let [parsed        (oidc/parse-authorization-request provider auth-params)
                          ;; Verify the HMAC against the *parsed* params (same normalized form as the consent page).
                          ;; This must happen after parsing to ensure form-encoding round-trips don't cause mismatches.
                          parsed-params (select-keys parsed oauth-param-keys)
                          signature-ok? (and (not (str/blank? params-sig))
                                             (some? (re-matches #"[a-fA-F0-9]+" params-sig))
                                             (even? (count params-sig))
                                             (verify-oauth-params-signature cookie-token parsed-params params-sig))
                          ;; The signature says the form was not tampered with by a third party, not that its
                          ;; scope was ever validated: it is keyed by the CSRF token printed on the consent page,
                          ;; so the user can re-sign anything. This is where the code is issued, so the scope
                          ;; rules apply here too. A denial grants nothing and needs none of them. Evaluated only
                          ;; once the signature holds, so a forged form is still answered `params_tampered`.
                          offered       (when (and signature-ok? approved)
                                          (scope-tokens (scope-to-grant parsed)))
                          ;; The offered scope is what the consent page showed; the user's ticked boxes are
                          ;; unsigned, so they may only narrow the offer.
                          granted       (when (and signature-ok? approved)
                                          (granted-scopes offered (form-values (:granted_scope body))))]
                      (cond
                        (or (not signature-ok?)
                            ;; A choice naming a scope the consent page never offered.
                            (and approved (nil? granted)))
                        {:status  403
                         :headers {"Content-Type" "application/json"}
                         :body    {:error "params_tampered"}}

                        ;; Nothing granted would mint a token that can do nothing.
                        (and approved (empty? granted))
                        {:status  400
                         :headers {"Content-Type" "application/json"}
                         :body    {:error             "invalid_request"
                                   :error_description "No scope was selected."}}

                        :else
                        (redirect-authorization-decision provider
                                                         (cond-> parsed
                                                           approved
                                                           (assoc :scope (str/join " " granted)))
                                                         approved
                                                         request)))
                    (catch ExceptionInfo e
                      (log/warnf "OAuth authorization decision failed: %s" (ex-message e))
                      {:status  400
                       :headers {"Content-Type" "application/json"}
                       :body    {:error             "invalid_request"
                                 :error_description invalid-authorization-request-description}}))))))
          {:status 404 :body {:error "not_found"}}))))

(api.macros/defendpoint :post "/token"
  :- [:map [:status [:enum 200 400 401 404 429]] [:body :map]]
  "Handles the token endpoint (POST /oauth/token)."
  [_route-params
   _query-params
   body :- [:map {:closed true, :decode/api {:enter (fn [body] (if (map? body) body {}))}}
            [:grant_type    {:optional true} [:maybe :string]]
            [:assertion     {:optional true} [:maybe :string]]
            [:code          {:optional true} [:maybe :string]]
            [:redirect_uri  {:optional true} [:maybe :string]]
            [:refresh_token {:optional true} [:maybe :string]]
            [:client_id     {:optional true} [:maybe [:string {:max max-client-id-length}]]]
            [:client_secret {:optional true} [:maybe :string]]
            [:scope         {:optional true} [:maybe :string]]
            [:code_verifier {:optional true} [:maybe :string]]
            [:resource      {:optional true} [:maybe [:or :string [:sequential :string]]]]]
   request]
  (let [ip-address           (request/ip-address request)
        authorization-header (get-in request [:headers "authorization"])
        client-id            (or (:client-id (oidc.token-endpoint/parse-basic-auth authorization-header))
                                 (:client_id body))
        ;; oidc-provider would give the new tokens an empty `resource` in place of the old token's, so it counts as
        ;; none. An empty string stays, for [[check-resource-indicators!]] to refuse.
        body                 (cond-> body
                               (= [] (:resource body)) (dissoc :resource))]
    (try
      (do-with-token-throttling ip-address client-id
                                (fn []
                                  (try
                                    (or (when-let [provider (oauth-server/get-provider)]
                                          (check-resource-indicators! (:resource body))
                                          (let [response (if (= jwt-bearer/grant-type (:grant_type body))
                                                           (jwt-bearer/exchange-jwt-for-token!
                                                            provider request
                                                            {:assertion (:assertion body)
                                                             :scopes    (when (some? (:scope body))
                                                                          (or (scope-tokens (:scope body)) []))
                                                             :resource  (:resource body)})
                                                           (oidc/token-request provider
                                                                               (with-refresh-scope-to-grant provider authorization-header body)
                                                                               authorization-header))]
                                            {:status  200
                                             :headers {"Content-Type"  "application/json"
                                                       "Cache-Control" "no-store"
                                                       "Pragma"        "no-cache"}
                                             :body    response}))
                                        {:status 404 :body {:error "not_found"}})
                                    (catch ExceptionInfo e
                                      ;; A refused JWT that passed verification is no guess, so it returns uncounted
                                      (if (jwt-bearer/verified-refusal? e)
                                        (token-error-response e)
                                        (throw e))))))
      (catch ExceptionInfo e
        (token-error-response e)))))

(api.macros/defendpoint :post "/revoke"
  :- [:map [:status [:enum 200 404]]]
  "Handles the token revocation endpoint (POST /oauth/revoke) per RFC 7009."
  [_route-params
   _query-params
   _body :- [:map {:closed true :decode/api {:enter (fn [body] (if (map? body) body {}))}}
             [:token           {:optional true} [:maybe :string]]
             [:token_type_hint {:optional true} [:maybe :string]]
             [:client_id       {:optional true} [:maybe :string]]
             [:client_secret   {:optional true} [:maybe :string]]]
   request]
  (or (when-let [provider (oauth-server/get-provider)]
        ((oidc/revocation-handler provider) request))
      {:status 404 :body {:error "not_found"}}))
