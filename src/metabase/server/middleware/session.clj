(ns metabase.server.middleware.session
  "Ring middleware related to session and API-key based authentication (binding current user and permissions).

  How do authenticated API requests work? There are two main paths to authentication: a session or an API key.

  For session authentication, Metabase looks for a cookie called `metabase.SESSION`. This is the normal way of
  doing things; this cookie gets set automatically upon login. `metabase.SESSION` is an HttpOnly cookie and thus can't
  be viewed by FE code. If the session is a full-app embedded session, then the cookie is `metabase.EMBEDDED_SESSION`
  instead.

  If present, the `X-Metabase-Session` header is used for authentication instead of cookies - the `metabase.SESSION` and
  `metabase.EMBEDDED_SESSION` cookies are ignored in this case.

  The second main path to authentication is an API key. For this, we look at the `X-Api-Key` header. If that matches
  an ApiKey in our database, you'll be authenticated as that ApiKey's associated User."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [java-time.api :as t]
   [malli.error :as me]
   [medley.core :as m]
   [metabase.analytics.core :as analytics]
   [metabase.api-keys.core :as api-key]
   [metabase.api-keys.schema :as api-keys.schema]
   [metabase.api-scope.workspace-manager :as api-scope.workspace-manager]
   [metabase.api.macros.scope :as scope]
   [metabase.config.core :as config]
   [metabase.initialization-status.core :as init-status]
   [metabase.premium-features.core :as premium-features]
   [metabase.request.core :as request]
   [metabase.request.schema :as request.schema]
   [metabase.server.db :as server.db]
   [metabase.session.core :as session]
   [metabase.session.models.session :as models.session]
   [metabase.settings.core :as setting]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.password :as u.password]))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                wrap-session-key                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private ^String metabase-session-header "x-metabase-session")

(defmulti ^:private wrap-session-key-with-strategy
  "Attempt to add `:metabase-session-key` to `request` based on a specific strategy. Return modified request if
  successful or `nil` if we should try another strategy."
  {:arglists '([strategy request])}
  (fn [strategy _]
    strategy))

(defmethod wrap-session-key-with-strategy :embedded-cookie
  [_ {:keys [cookies headers], :as request}]
  (when-let [session (get-in cookies [request/metabase-embedded-session-cookie :value])]
    (when-let [anti-csrf-token (get headers request/anti-csrf-token-header)]
      (assoc request :metabase-session-key session, :anti-csrf-token anti-csrf-token :metabase-session-type :full-app-embed))))

(defmethod wrap-session-key-with-strategy :normal-cookie
  [_ {:keys [cookies], :as request}]
  (when-let [session (get-in cookies [request/metabase-session-cookie :value])]
    (when (seq session)
      (assoc request :metabase-session-key session :metabase-session-type :normal))))

(defmethod wrap-session-key-with-strategy :header
  [_ {:keys [headers], :as request}]
  (when-let [session (get headers metabase-session-header)]
    (when (seq session)
      (assoc request :metabase-session-key session))))

(defmethod wrap-session-key-with-strategy :best
  [_ request]
  (some
   (fn [strategy]
     (wrap-session-key-with-strategy strategy request))
   [:header :embedded-cookie :normal-cookie]))

(defn wrap-session-key
  "Middleware that sets the `:metabase-session-key` keyword on the request if a session id can be found.
  We first check the http headers for `X-METABASE-SESSION`, then if no header is found we look in the request
  :cookies for `metabase.SESSION`. If neither is found then no keyword is bound to the request."
  [handler]
  (fn [request respond raise]
    (let [request (or (wrap-session-key-with-strategy :best request)
                      request)]
      (handler request respond raise))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             wrap-current-user-info                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- valid-session-key?
  "Validates that the given session-key looks like a session key (a UUID string). Session keys are only ever compared
  against `core_session.key_hashed`; this check short-circuits obviously-invalid values before we hash them."
  [session-key]
  (or (not session-key) (u/uuid-string? session-key)))

(mu/defn- current-user-info-for-session :- [:maybe [:merge
                                                    ::request.schema/current-user-info
                                                    [:map {:closed true}
                                                     [:metabase/authed-session-key-hash :string]]]]
  "Return User ID and superuser status for Session with `session-key` if it is valid and not expired, plus
  `:metabase/authed-session-key-hash`, the `key_hashed` value the row was matched on."
  [session-key     :- [:maybe :string]
   anti-csrf-token :- [:maybe :string]]
  (when (and session-key (valid-session-key? session-key) (init-status/complete?))
    (let [session-key-hash (session/hash-session-key session-key)]
      (when-let [{:keys [auth-provider] :as user-info}
                 (server.db/session-user-info session-key-hash
                                              anti-csrf-token
                                              (config/config-int :max-session-age)
                                              (premium-features/enable-advanced-permissions?)
                                              (and (premium-features/enable-tenants?)
                                                   (setting/get :use-tenants))
                                              (request/enabled-session-timeout-seconds)
                                              (session/mfa-required?))]
        (-> user-info
            (dissoc :auth-provider)
            ;; is-group-manager? could return `nil, convert it to boolean so it's guaranteed to be only true/false
            (update :is-group-manager? boolean)
            (assoc :metabase/authed-session-key-hash session-key-hash
                   :embedding/auth-method            (or auth-provider "session")))))))

(defn- matching-api-key?
  "Whether `passed-api-key` matches the hash stored in `user-data`. The stored bcrypt hash is encrypted at rest and this
  path reads the raw column (bypassing the model's decrypting transform), so it is decrypted before the bcrypt compare;
  a value that is not valid ciphertext — e.g. a plaintext hash injected via direct SQL — decrypts to nil and is
  rejected rather than trusted. With no usable hash we still compute a useless hash so the two cases can't be told apart
  by timing."
  [{:keys [api-key] :as _user-data} passed-api-key salt]
  (if-let [stored-hash (when api-key
                         (u/ignore-exceptions (encryption/maybe-decrypt api-key)))]
    (u.password/verify-password passed-api-key salt stored-hash)
    (u.password/do-useless-hash)))

(def ^:private api-key-scopes
  "The API keys this middleware authenticates, by the key's `scope` column: the scope the key's hash is salted for
  (`api-key/key-hash-salt`), and the `:token-scopes` of the request. A key whose scope is not here does not
  authenticate: SCIM keys belong to the SCIM endpoints alone."
  {nil                 {:scope nil, :token-scopes nil}
   "workspace-manager" {:scope        :workspace-manager
                        :token-scopes #{api-scope.workspace-manager/workspace-manager}}})

(mu/defn- current-user-info-for-api-key :- [:maybe ::request.schema/current-user-info]
  "Return User ID and superuser status for the raw key `api-key`. A `workspace-manager` key is checked against its
  salted hash and also sets `:token-scopes`, so it reaches only the endpoints tagged with that scope. Return nil for a key whose scope is
  neither nil nor `workspace-manager`."
  [api-key :- [:maybe :string]]
  (when (and api-key
             (init-status/complete?))
    ;; make sure the API key is valid before we entertain the idea of allowing it.
    (if-let [error (some-> (mr/explain ::api-keys.schema/key.raw api-key)
                           me/humanize
                           pr-str)]
      (do
        ;; 99% sure the error message is not going to include the API key but just to be extra super safe let's not log
        ;; it if the error message includes the key itself.
        (if (str/includes? error api-key)
          (log/error "Ignoring invalid API Key")
          (log/errorf "Ignoring invalid API Key: %s" error))
        nil)
      (let [user-info (-> (server.db/api-key-user-info (api-key/prefix api-key)
                                                       (premium-features/enable-advanced-permissions?))
                          (m/update-existing :is-group-manager? boolean))]
        (when (and (matching-api-key? user-info api-key
                                      (api-key/key-hash-salt (:scope (api-key-scopes (:api-key-scope user-info)))))
                   (contains? api-key-scopes (:api-key-scope user-info)))
          (let [token-scopes (:token-scopes (api-key-scopes (:api-key-scope user-info)))]
            (-> user-info
                (dissoc :api-key :api-key-scope)
                (cond-> token-scopes (assoc :token-scopes token-scopes))
                (assoc :embedding/auth-method "api-key"))))))))

(mr/def ::oauth-bearer
  "Fns that authenticate a request by its OAuth bearer token, the scope that grants full access, the scopes that make
  a token an MCP token, and the request paths where a bearer token is the only credential accepted."
  [:map
   {:closed true}
   [:extract-token     ifn?]
   [:resolve-token     ifn?]
   [:full-access-scope ms/NonBlankString]
   [:mcp-scopes        [:set ms/NonBlankString]]
   [:bearer-only-paths [:set [:re #"^/"]]]
   [:set-client-last-used-at ifn?]])

(defn- bearer-only-path?
  "Whether request `path` is one of `bearer-only-paths` or below one. Compares paths, never a host, and follows segment
  boundaries, so `/api/mcpfoo` is not below `/api/mcp`."
  [bearer-only-paths path]
  (boolean (and path
                (some #(or (= path %) (str/starts-with? path (str % "/")))
                      bearer-only-paths))))

(mr/def ::mcp-ui-credentials
  "Fns that authenticate a request by the credential an MCP App UI carries."
  [:map
   {:closed true}
   [:on-surface?        ifn?]
   [:resolve-credential ifn?]
   [:scope-satisfied?   ifn?]])

(def ^:private full-access-token-scopes
  "The `:token-scopes` value that grants a bearer-authenticated request access to the general
   REST API as its user. The `::scope/unrestricted` keyword sentinel (not the `\"*\"` string)
   is the only thing that lets a scoped token through endpoints that declare no `:scope` (see
   [[metabase.api.macros.scope/ensure-scopes-checked]])."
  #{::scope/unrestricted})

(defn- oauth-token->token-scopes
  "Map the OAuth scopes granted to a bearer access token onto the `:token-scopes` value the API scope middleware
  understands.

  Rules, in this order:
  1. A token holding any of `mcp-scopes` is an MCP token and keeps only those.
  2. A full-access scope is replaced by the unrestricted sentinel.
  3. Anything else is unchanged."
  [full-access-scope mcp-scopes granted-scopes]
  (cond
    (some mcp-scopes granted-scopes)
    (set/intersection granted-scopes mcp-scopes)

    (contains? granted-scopes full-access-scope)
    (into full-access-token-scopes (disj granted-scopes full-access-scope))

    :else
    granted-scopes))

(mu/defn- current-user-info-for-oauth-token :- [:maybe ::request.schema/current-user-info]
  "Return current-user-info for a valid OAuth bearer access token on `request`, or nil. Mirrors the
   shape returned by the session/api-key resolvers and additionally attaches `:token-scopes`, so the
   merged request carries both the user identity and the access the token was granted, and marks it
   `:authenticated-via-oauth?`. A token with no scopes does not authenticate. This is the only place an
   OAuth access token authenticates a request to the general (`/api/*`) API."
  [{:keys [extract-token resolve-token full-access-scope mcp-scopes]} :- [:maybe ::oauth-bearer]
   request                                                           :- ::request.schema/request]
  (when (and extract-token (init-status/complete?))
    (when-let [token (extract-token request)]
      (when-let [{:keys [user-id scopes access-token-id client-id]} (resolve-token token)]
        ;; Downstream, nil `:token-scopes` passes as scope-unaware auth, so a scope-less token is refused here.
        (when (seq scopes)
          (some-> (server.db/oauth-user-info user-id (premium-features/enable-advanced-permissions?))
                  (m/update-existing :is-group-manager? boolean)
                  (assoc :token-scopes             (oauth-token->token-scopes full-access-scope mcp-scopes scopes)
                         :authenticated-via-oauth? true
                         :metabase/authed-oauth-access-token-id access-token-id
                         :metabase/authed-oauth-client-id client-id
                         :embedding/auth-method "oauth")))))))

(defn- current-user-info-for-mcp-ui-credential
  "Resolve the short-lived credential from an MCP App tool result.

   Two gates, both owned by [[metabase.mcp.ui-surface/request-surface]]. The first decides whether the
   credential authenticates this route at all; a route off the surface is not authenticated, and the request
   falls through as anonymous. The second decides whether the scopes the minting MCP session actually held —
   carried on the credential as a signed claim — cover what the route costs.

   `::scope/mcp-ui`, NOT `::scope/unrestricted`: the surface decides which routes the credential may pass
   through, and it must not also decide what privilege it arrives with. Stamped unrestricted, a credential
   that reached anything off the surface arrived with full session privilege. `::mcp-ui` satisfies no
   endpoint's declared `:scope`.

   `:token-scopes-checked` is what lets those routes serve the credential at all: they declare no `:scope` of
   their own, and annotating them would push MCP vocabulary into `session` and `query-processor`. It is set
   only when the second gate passes, so a route added to the surface without a scope decision, or reached by
   a routing change, is refused by `ensure-scopes-checked` rather than served.

   Both keys are needed, and the stamp is the easy one to mistake for decoration now that the gate computes
   the decision on its own: `ensure-scopes-checked` passes anything whose `:token-scopes` is nil. Drop the
   stamp and an unsatisfied route is served rather than refused. `dataset-routes-cost-the-query-scope-test`
   is what catches that."
  [{:keys [on-surface? resolve-credential scope-satisfied?]} request]
  (when (and on-surface?
             (init-status/complete?)
             (on-surface? (:request-method request) (:uri request)))
    (when-let [{:keys [uid sid] :as claims}
               (resolve-credential (get-in request [:headers "x-metabase-mcp-ui-auth"]))]
      (some-> (server.db/oauth-user-info uid (premium-features/enable-advanced-permissions?))
              (m/update-existing :is-group-manager? boolean)
              (assoc :token-scopes #{::scope/mcp-ui}
                     :token-scopes-checked (scope-satisfied? (:request-method request) (:uri request) claims)
                     :mcp-ui-session-id sid
                     :mcp-ui-credential claims
                     :embedding/auth-method "mcp-ui")))))

(defn- credentials
  "The user info from the first credential on `request` that authenticates: session, then API key, then OAuth bearer
  token, then MCP UI credential."
  [{:keys [oauth-bearer mcp-ui-credentials]}
   {:keys [metabase-session-key anti-csrf-token], {:strs [x-api-key]} :headers, :as request}]
  (or (current-user-info-for-session metabase-session-key anti-csrf-token)
      (current-user-info-for-api-key x-api-key)
      ;; bearer tokens below also carry `:token-scopes`
      (current-user-info-for-oauth-token oauth-bearer request)
      (current-user-info-for-mcp-ui-credential mcp-ui-credentials request)))

(def ^:private preview-token-header "x-metabase-preview-token")

(defn- current-user-info-for-preview-token
  "The user info of the live preview with `preview-token`, or `{:preview-token-refused? true}` when there is none.
  Either way the request's session is dropped, so nothing falls back to the admin's cookie or `X-Metabase-Session`."
  [preview-token]
  (assoc (or (when (init-status/complete?)
               (session/preview-user-info preview-token))
             {:preview-token-refused? true})
         :metabase-session-key nil
         :metabase-session-type nil))

(defn- merge-current-user-info
  [{:keys [oauth-bearer] :as options}
   {:keys [uri], {:strs [x-metabase-locale], preview-token preview-token-header} :headers, :as request}]
  (merge
   request
   (cond
     (bearer-only-path? (:bearer-only-paths oauth-bearer) uri)
     (current-user-info-for-oauth-token oauth-bearer request)

     ;; a header with an empty value is a token too, and is refused
     (some? preview-token)
     (current-user-info-for-preview-token preview-token)

     :else
     (credentials options request))
   (when x-metabase-locale
     (log/tracef "Found X-Metabase-Locale header: using %s as user locale" (pr-str x-metabase-locale))
     {:user-locale (i18n/normalized-locale-string x-metabase-locale)})))

(defn wrap-current-user-info
  "Add `:metabase-user-id`, `:is-superuser?`, `:is-group-manager?` and `:user-locale` to the request if a valid session
  token, API key, OAuth bearer access token, OR MCP UI credential was passed. A bearer token additionally sets
  `:token-scopes` (the access it was granted); precedence is session > API key > bearer > MCP UI credential.
  Bearer tokens and MCP UI credentials authenticate only when `options` supplies their `:oauth-bearer` and
  `:mcp-ui-credentials` fns. On a path in `:bearer-only-paths`, or below one, only a bearer token authenticates.

  Elsewhere, an `X-Metabase-Preview-Token` header is the only credential read, even when its token is refused.

  `:metabase/authed-session-key-hash` is set only when it was the session that authenticated the request, and carries
  the `key_hashed` value of the one that did. `:metabase/authed-oauth-access-token-id` and
  `:metabase/authed-oauth-client-id` are set only when an OAuth bearer token authenticated the request, and carry the id
  of its OAuthAccessToken and the `client_id` of the client that issued it; an MCP UI credential sets neither."
  ([handler]
   (wrap-current-user-info handler nil))
  ([handler options]
   (fn [request respond raise]
     (let [request' (tracing/with-span :db-app "db-app.session-lookup" {}
                      (merge-current-user-info options request))]
       (analytics/with-auth-method! (:embedding/auth-method request')
         (handler request' respond raise))))))

(defn refuse-invalid-preview-token
  "Middleware that answers a request whose preview token is no live preview's with a 401. Without it, the request would
  go on signed out, and routes that need no sign-in would answer."
  [handler]
  (fn [{:keys [preview-token-refused?], :as request} respond raise]
    (if preview-token-refused?
      (raise (ex-info (i18n/tru "The preview has ended or its token is invalid.")
                      {:status-code 401}))
      (handler request respond raise))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               bind-current-user                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmacro ^:private with-current-user-for-request
  [request & body]
  `(request/do-with-current-user ~request (fn [] ~@body)))

(defn bind-current-user
  "Middleware that binds [[metabase.api.common/*current-user*]], [[*current-user-id*]], [[*is-superuser?*]], and
  [[metabase.settings.models.setting/*user-local-values*]].

  *  `*current-user-id*`                int ID or nil of user associated with request
  *  `*current-user*`                   delay that returns current user (or nil) from DB
  *  `metabase.util.i18n/*user-locale*` ISO locale code e.g `en` or `en-US` to use for the current User.
                                        Overrides `site-locale` if set.
  *  `*is-superuser?*`                  Boolean stating whether current user is a superuser.
  *  `*is-group-manager?*`              Boolean stating whether current user is a group manager of at least one group.
  *  `*user-local-values*`              atom containing a map of user-local settings and values for the current user"
  [handler]
  (fn [request respond raise]
    (with-current-user-for-request request
      (handler request respond raise))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            activity tracking                                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- maybe-update-session-activity!
  "Update the `last_active_at` column for the session whose `key_hashed` is `session-key-hash`, throttled to avoid a
   DB write on every request."
  [session-key-hash]
  (when (session/record-session-activity-update! session-key-hash)
    (try
      (models.session/touch-session! session-key-hash)
      (catch Exception e
        (log/warnf "Failed to update session last_active_at: %s" (ex-message e))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              reset-cookie-timeout                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn reset-session-timeout*
  "Implementation for `reset-cookie-timeout` respond handler."
  [request response request-time]
  (if (and
       ;; Only reset the timeout if the request includes a session cookie.
       (:metabase-session-type request)
       ;; Do not reset the timeout if it is being updated in the response, e.g. if it is being deleted
       (not (contains? (:cookies response) request/metabase-session-timeout-cookie)))
    (request/set-session-timeout-cookie response request (:metabase-session-type request) request-time)
    response))

(defn reset-session-timeout
  "Middleware that records the activity of a session-authenticated request (the session's `last_active_at`) and of an
   OAuth bearer request (the issuing client's `last_used_at`), each at most once per throttle window, and resets the
   expiry date on session cookies when the session-timeout setting is set. The cookie is left alone if that setting is
   nil or the timeout cookie has already expired."
  ([handler]
   (reset-session-timeout handler nil))
  ([handler options]
   (let [set-client-last-used-at (get-in options [:oauth-bearer :set-client-last-used-at])]
     (fn [request respond raise]
       (let [;; The expiry time for the cookie is relative to the time the request is received, rather than the time of
             ;; the response.
             request-time (t/zoned-date-time (t/zone-id "GMT"))]
         (handler request
                  (fn [response]
                    (when-let [session-key-hash (:metabase/authed-session-key-hash request)]
                      (maybe-update-session-activity! session-key-hash))
                    (when-let [oauth-client-id (and set-client-last-used-at
                                                    (:metabase/authed-oauth-client-id request))]
                      (set-client-last-used-at oauth-client-id))
                    (respond (reset-session-timeout* request response request-time)))
                  raise))))))
