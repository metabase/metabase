(ns metabase.server.handler
  "Top-level Metabase Ring handler."
  (:require
   [metabase.analytics.core :as analytics]
   [metabase.api.macros :as api.macros]
   [metabase.config.core :as config]
   [metabase.embedding.sdk-react-18 :as embedding.sdk-react-18]
   [metabase.metabot.agent-api.usage :as agent-api.usage]
   [metabase.server.middleware.auth :as mw.auth]
   [metabase.server.middleware.body-limit :as mw.body-limit]
   [metabase.server.middleware.browser-cookie :as mw.browser-cookie]
   [metabase.server.middleware.data-app-scope :as mw.data-app-scope]
   [metabase.server.middleware.exceptions :as mw.exceptions]
   [metabase.server.middleware.isolated-origin :as mw.isolated-origin]
   [metabase.server.middleware.json :as mw.json]
   [metabase.server.middleware.log :as mw.log]
   [metabase.server.middleware.metadata-provider-cache :as mw.mp-cache]
   [metabase.server.middleware.misc :as mw.misc]
   [metabase.server.middleware.offset-paging :as mw.offset-paging]
   [metabase.server.middleware.premium-features-cache :as mw.pf-cache]
   [metabase.server.middleware.preview :as mw.preview]
   [metabase.server.middleware.request-id :as mw.request-id]
   [metabase.server.middleware.route-template-carrier :as mw.route-template-carrier]
   [metabase.server.middleware.security :as mw.security]
   [metabase.server.middleware.session :as mw.session]
   [metabase.server.middleware.settings-cache :as mw.settings-cache]
   [metabase.server.middleware.ssl :as mw.ssl]
   [metabase.server.middleware.trace :as mw.trace]
   [metabase.server.middleware.worktree :as mw.worktree]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [ring.core.protocols :as ring.protocols]
   [ring.middleware.cookies :refer [wrap-cookies]]
   [ring.middleware.gzip :refer [wrap-gzip]]
   [ring.middleware.keyword-params :refer [wrap-keyword-params]]
   [ring.middleware.params :refer [wrap-params]]))

;; TODO: this needed?
(comment analytics/keep-me)

(extend-protocol ring.protocols/StreamableResponseBody
  ;; java.lang.Double, java.lang.Long, and java.lang.Boolean will be given a Content-Type of "application/json; charset=utf-8"
  ;; so they should be strings, and will be parsed into their respective values.
  java.lang.Number
  (write-body-to-stream [num response output-stream]
    (ring.protocols/write-body-to-stream (str num) response output-stream))

  java.lang.Boolean
  (write-body-to-stream [bool response output-stream]
    (ring.protocols/write-body-to-stream (str bool) response output-stream))

  clojure.lang.Keyword
  (write-body-to-stream [kkey response output-stream]
    (ring.protocols/write-body-to-stream
     (if-let  [key-ns (namespace kkey)]
       (str key-ns "/" (name kkey))
       (name kkey))
     response output-stream)))

(def wrap-reload-dev-mw
  "In dev, reload files on the fly if they've changed. Returns nil in prod."
  (try
    (when (and
           config/is-dev?
           (not *compile-files*)
           ;; [[user/*enable-hot-reload*]] is set to true in `dev.clj` when the `--hot` flag is passed to the `:dev-start` alias
           (true? @(requiring-resolve 'user/*enable-hot-reload*)))
      (log/info "Wrap Reload Dev MW Enabled. Outdated namespaces will be recompiled when handling incoming requests")
      (let [wrap-reload (requiring-resolve 'ring.middleware.reload/wrap-reload)]
        (fn wrap-reload-dev-mw-fn [handler]
          (wrap-reload handler {:dirs ["src" "enterprise/backend/src"]}))))
    (catch Exception _ nil)))

(def wrap-remote-api-proxy-dev-mw
  "In dev, optionally proxy `/api` calls to a remote backend. Returns nil in prod."
  (try
    (when (and config/dev-available? (not *compile-files*))
      (requiring-resolve 'dev.server.middleware.proxy/wrap-remote-api-proxy))
    (catch Exception e
      (log/warnf "Failed to load dev remote API proxy middleware: %s" (ex-message e))
      nil)))

(defn- middleware
  "Ring async middleware has the form

    (defn middleware-fn [handler]
      (fn handler' [request respond raise]
        (handler request respond raise)))"
  [{:keys [cors] :as options}]
  ;; ▼▼▼ The returned `handlers` will see the requests in order from BOTTOM-TO-TOP, but the middleware is CONSTRUCTED/WRAPPED from TOP-TO-BOTTOM. ▼▼▼
  (->> [        ;; Inside of the middleware onion
        #'mw.preview/forget-embedding-client         ; logs the rows of a preview's reads with no embedding client
        ;; the two preview refusals are inside the exception handlers so a refusal is formatted like any API error
        #'mw.preview/refuse-unless-reading           ; 403 `preview-read-only` for a preview's request that isn't a read
        #'mw.session/refuse-invalid-preview-token    ; 401 for a request whose preview token is no live preview's
        #'mw.exceptions/catch-uncaught-exceptions    ; catch any Exceptions that weren't passed to `raise`
        #(#'mw.exceptions/catch-api-exceptions % cors) ; catch exceptions and return them in our expected format
        #'mw.log/log-api-call                        ; log info about the request, db call counts etc.
        #'agent-api.usage/wrap-record-cli-usage      ; record CLI usage analytics for metabase-cli REST API calls
        #'embedding.sdk-react-18/wrap-record-react-18-sdk-host ; record host apps that use the React SDK with React 18; must run after auth
        #'mw.browser-cookie/ensure-browser-id-cookie ; add cookie to identify browser; add `:browser-id` to the request
        #(#'mw.security/add-security-headers % cors) ; Add HTTP headers to API responses to prevent them from being cached
        #'mw.json/wrap-json-body                     ; extracts json POST/PUT body and makes it available on request
        #'mw.offset-paging/handle-paging             ; binds per-request parameters to handle paging
        #'mw.json/wrap-streamed-json-response        ; middleware to automatically serialize suitable objects as JSON in responses
        #'mw.mp-cache/wrap-metadata-provider-cache   ; initializes the Lib-BE metadata provider cache
        #'wrap-keyword-params                        ; converts string keys in :params to keyword keys
        #'wrap-params                                ; parses GET and POST params as :query-params/:form-params and both as :params
        #'mw.auth/verify-slack-request               ; looks for requests from slack and assocs a :slack/validated? on the request if valid
        #'mw.body-limit/wrap-limit-request-body      ; bounds unauthenticated request body sizes; must be inside wrap-current-user-info and outside everything that reads the body
        #'mw.misc/maybe-set-site-url                 ; set the value of `site-url` if it hasn't been set yet
        #(#'mw.session/reset-session-timeout % options) ; Resets the timeout cookie for user activity to [[metabase.request.cookies/session-timeout]]
        #'mw.worktree/wrap-worktree                  ; Runs the request in a superuser's worktree
        #'mw.session/bind-current-user               ; Binds *current-user* and *current-user-id* if :metabase-user-id is non-nil
        #'mw.data-app-scope/wrap-data-app-scope      ; narrows a data-app request (X-Metabase-Client: data-app) to the `data-app` scope (runs after current-user-info so it sees any resolved token scopes)
        ;; analytics/embedding-mw is here because it needs `:previewing-admin-id`, added by `wrap-current-user-info`
        #'analytics/embedding-mw                     ; reads sdk client headers, binds them to *client* and *version*, and tracks sdk-response metrics
        #(#'mw.session/wrap-current-user-info % options) ; looks for :metabase-session-key and sets :metabase-user-id and other info if Session ID is valid
        #'mw.pf-cache/wrap-premium-features-cache-check ; check cookie to refresh premium features cache if needed
        #'mw.settings-cache/wrap-settings-cache-check ; check cookie to refresh settings cache if needed
        #'mw.session/wrap-session-key                ; looks for a Metabase Session ID and assoc as :metabase-session-key
        #'mw.auth/wrap-static-api-key                ; looks for a static Metabase API Key on the request and assocs as :metabase-api-key
        #'wrap-cookies                               ; Parses cookies in the request map and assocs as :cookies
        #'mw.misc/add-version                        ; Adds a X-Metabase-Version header to the response
        #'mw.misc/add-content-type                   ; Adds a Content-Type header for any response that doesn't already have one
        #'mw.misc/disable-streaming-buffering        ; Add header to streaming (async) responses so nginx doesn't buffer keepalive bytes
        #'wrap-gzip                                  ; GZIP response if client can handle it
        #'mw.trace/wrap-trace                         ; Create root OpenTelemetry span per request (after request-id is available)
        #'mw.request-id/wrap-request-id              ; Add a unique request ID to the request
        #'mw.route-template-carrier/wrap-route-template-carrier ; Install a carrier so routing can report which route matched
        #'mw.misc/bind-request                       ; bind `metabase.middleware.misc/*request*` for the duration of the request
        #'mw.ssl/redirect-to-https-middleware
        ;; Outside the HTTPS redirect, so the isolated origin's own rules answer first: the redirect would send a
        ;; request to the site URL's host.
        #'mw.isolated-origin/isolated-origin-middleware
        wrap-reload-dev-mw                           ; reloads outdated clojure code when --hot flag is passed with the :dev-start alias
        wrap-remote-api-proxy-dev-mw                 ; proxies /api/* to remote backend if MB_REMOTE_API_URL is set (dev only)
        ;; Outside of middleware onion
        ]
       (remove nil?)))

(def ^:private Options
  "Middleware configuration from the application: extra CORS origins, and credentials beyond sessions and API keys.
  Every key is required, so a server built without them fails at startup rather than refusing those credentials."
  [:map
   {:closed true}
   [:cors
    [:map
     {:closed true}
     [:origins-fn         ifn?]
     [:sandbox-origin?-fn ifn?]]]
   [:oauth-bearer       ::mw.session/oauth-bearer]
   [:mcp-ui-credentials ::mw.session/mcp-ui-credentials]])

(def ^:private OptionsOrVar
  [:or Options [:fn {:error/message "a var holding handler options"} var?]])

(defn- current-options
  "The options map, dereferenced if `options` is a var.
  Throws if it does not match [[Options]]."
  [options]
  ;; Checked here because `mu/defn` does not validate schemas in prod.
  (mu/validate-throw Options (if (var? options) @options options)))

(mu/defn- apply-middleware :- ::api.macros/handler
  [handler :- ::api.macros/handler
   options :- Options]
  (reduce
   (fn [handler middleware-fn]
     (middleware-fn handler))
   handler
   (middleware options)))

;;; for interactive dev we'll create a handler that rebuilds itself (reapplies the middleware) whenever any of it
;;; changes, including the options when they are passed as a var.
(mu/defn- dev-handler :- ::api.macros/handler
  [server-routes :- ::api.macros/handler
   options       :- OptionsOrVar]
  (let [rebuild #(apply-middleware server-routes (current-options options))
        handler (atom (rebuild))]
    (doseq [varr  (concat [#'middleware
                           #'mw.exceptions/catch-api-exceptions
                           #'mw.security/add-security-headers
                           #'mw.session/reset-session-timeout
                           #'mw.session/wrap-current-user-info
                           options]
                          (middleware (current-options options)))
            :when (instance? clojure.lang.IRef varr)]
      (add-watch varr ::reload (fn [_key _ref _old-state _new-state]
                                 (log/infof "%s changed, rebuilding handler" varr)
                                 (reset! handler (rebuild)))))
    (fn dev-handler* [request respond raise]
      (@handler request respond raise))))

(mu/defn make-handler :- ::api.macros/handler
  "Create the primary entry point to the Ring HTTP server, with middleware configured by `options`.
  Pass `options` as a var to have the dev handler rebuild when it is redefined."
  [server-routes :- ::api.macros/handler
   options       :- OptionsOrVar]
  (if config/is-dev?
    (dev-handler server-routes options)
    (apply-middleware server-routes (current-options options))))
