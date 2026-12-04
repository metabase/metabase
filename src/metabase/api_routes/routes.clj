(ns metabase.api-routes.routes
  (:require
   [compojure.route :as route]
   [metabase.actions-rest.api]
   [metabase.activity-feed.api]
   [metabase.agent-api.api]
   [metabase.agent-api.query-guards :as agent-api.query-guards]
   [metabase.ai-tracing.api]
   [metabase.analytics.api]
   [metabase.analytics.api.metaplow-proxy]
   [metabase.analytics.api.proxy]
   [metabase.api-keys.api]
   [metabase.api.docs]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.api.routes.common :as routes.common :refer [+static-apikey]]
   [metabase.api.util]
   [metabase.api.util.handlers :as handlers]
   [metabase.bookmarks.api]
   [metabase.bug-reporting.api]
   [metabase.cache.api]
   [metabase.channel.rest.api]
   [metabase.cloud-migration.api]
   [metabase.collections-rest.api]
   [metabase.comments.api]
   [metabase.config.core :as config]
   [metabase.dashboards-rest.api]
   [metabase.data-studio.api]
   [metabase.documents.api]
   [metabase.dynamic-goals.api]
   [metabase.eid-translation.api]
   [metabase.embedding-hub.api]
   [metabase.embedding-rest.api]
   [metabase.explorations.api]
   [metabase.frontend-errors.api]
   [metabase.geojson.rest.api]
   [metabase.glossary.api]
   [metabase.health-inspector.api]
   [metabase.http-request.api]
   [metabase.indexed-entities.api]
   [metabase.indexes-rest.api]
   [metabase.llm.api]
   [metabase.logger.rest.api]
   [metabase.login-history.api]
   [metabase.mcp.callback-api]
   [metabase.mcp.core :as mcp]
   [metabase.mcp.v2.api]
   [metabase.measures.api]
   [metabase.metabot.api]
   [metabase.metabot.core :as metabot]
   [metabase.metrics.api]
   [metabase.model-persistence.api]
   [metabase.native-query-snippets.api]
   [metabase.notification.api]
   [metabase.oauth-server.api.admin]
   [metabase.osi.ai-context.api]
   [metabase.permissions-rest.api]
   [metabase.premium-features.rest.api]
   [metabase.public-sharing-rest.api]
   [metabase.pulse.api]
   [metabase.queries-rest.api]
   [metabase.query-processor.api]
   [metabase.request.core :as request]
   [metabase.revisions.api]
   [metabase.search.api]
   [metabase.segments.rest.api]
   [metabase.server.streaming-response :as streaming-response]
   [metabase.session.api]
   [metabase.settings-rest.api]
   [metabase.setup-rest.api]
   [metabase.sso.api]
   [metabase.sync.api]
   [metabase.task-history.api]
   [metabase.testing-api.api]
   [metabase.testing-api.core]
   [metabase.tiles.api]
   [metabase.timeline.api]
   [metabase.transforms-rest.api.transform]
   [metabase.transforms-rest.api.transform-job]
   [metabase.transforms-rest.api.transform-tag]
   [metabase.upload.api]
   [metabase.user-key-value.api]
   [metabase.users-rest.api]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.warehouse-schema-rest.api]
   [metabase.warehouses-rest.api]
   [metabase.xrays.api]))

(comment metabase.actions-rest.api/keep-me
         metabase.activity-feed.api/keep-me
         metabase.agent-api.api/keep-me
         metabase.ai-tracing.api/keep-me
         metabase.analytics.api/keep-me
         metabase.analytics.api.metaplow-proxy/keep-me
         metabase.analytics.api.proxy/keep-me
         metabase.api-keys.api/keep-me
         metabase.api.util/keep-me
         metabase.bookmarks.api/keep-me
         metabase.bug-reporting.api/keep-me
         metabase.cache.api/keep-me
         metabase.cloud-migration.api/keep-me
         metabase.comments.api/keep-me
         metabase.collections-rest.api/keep-me
         metabase.dashboards-rest.api/keep-me
         metabase.data-studio.api/keep-me
         metabase.documents.api/keep-me
         metabase.dynamic-goals.api/keep-me
         metabase.eid-translation.api/keep-me
         metabase.explorations.api/keep-me
         metabase.frontend-errors.api/keep-me
         metabase.geojson.rest.api/keep-me
         metabase.glossary.api/keep-me
         metabase.http-request.api/keep-me
         metabase.indexed-entities.api/keep-me
         metabase.indexes-rest.api/keep-me
         metabase.logger.rest.api/keep-me
         metabase.login-history.api/keep-me
         metabase.mcp.callback-api/keep-me
         metabase.mcp.v2.api/keep-me
         metabase.oauth-server.api.admin/keep-me
         metabase.osi.ai-context.api/keep-me
         metabase.measures.api/keep-me
         metabase.metrics.api/keep-me
         metabase.model-persistence.api/keep-me
         metabase.native-query-snippets.api/keep-me
         metabase.permissions-rest.api/keep-me
         metabase.public-sharing-rest.api/keep-me
         metabase.query-processor.api/keep-me
         metabase.revisions.api/keep-me
         metabase.segments.rest.api/keep-me
         metabase.settings-rest.api/keep-me
         metabase.setup-rest.api/keep-me
         metabase.task-history.api/keep-me
         metabase.testing-api.api/keep-me
         metabase.tiles.api/keep-me
         metabase.transforms-rest.api.transform/keep-me
         metabase.transforms-rest.api.transform-job/keep-me
         metabase.transforms-rest.api.transform-tag/keep-me
         metabase.upload.api/keep-me
         metabase.user-key-value.api/keep-me
         metabase.users-rest.api/keep-me
         metabase.warehouses-rest.api/keep-me)

(def ^:private ^{:arglists '([request respond raise])} pass-thru-handler
  "Always 'falls thru' to the next handler."
  (open-api/handler-with-open-api-spec
   (fn [_request respond _raise]
     (respond nil))
   ;; no OpenAPI spec for this handler.
   (fn [_prefix]
     nil)))

(def ^:private ^{:arglists '([request respond raise])} not-found-handler
  "Always returns a 404."
  (open-api/handler-with-open-api-spec
   (route/not-found (constantly {:status 404, :body (deferred-tru "API endpoint does not exist.")}))
   ;; no OpenAPI spec for this handler.
   (fn [_prefix]
     nil)))

(defn- ->handler [x]
  (cond-> x
    (simple-symbol? x) api.macros/ns-handler))

(defn- sanitize-streaming-errors
  "Middleware that reduces any error written by a streaming response body to
  [[metabase.public-sharing-rest.api/error-response]]. The public and embedding route wrappers catch and genericize
  exceptions thrown by the handler, but a streaming body runs after the handler has returned, so a query failure --
  or an exception attaching the Card's query as `ex-data` -- would otherwise reach an unauthenticated client as-is.

  This lives here rather than next to those wrappers in [[metabase.api.routes.common]] because the `api` module can't
  depend on `server` (which depends on the query processor, which depends on `api`)."
  [handler]
  (fn [request respond raise]
    (handler request
             (fn [response]
               (respond (streaming-response/with-error-response-fn
                          response
                          metabase.public-sharing-rest.api/error-response)))
             raise)))

(def ^:private ^{:arglists '([handler])} +sanitize-streaming-errors
  (routes.common/wrap-middleware-for-open-api-spec-generation sanitize-streaming-errors))

(defn- without-current-user
  "Middleware that runs `handler` with no current user, keeping only the request's locale: guest embeds and public links
  are authorized by their signed token or public UUID, never by the visitor's session."
  [handler]
  (fn [request respond raise]
    (request/do-with-current-user (select-keys request [:user-locale])
                                  #(handler request respond raise))))

(def ^:private ^{:arglists '([handler])} +without-current-user
  (routes.common/wrap-middleware-for-open-api-spec-generation without-current-user))

(defn- +auth                    [handler] (routes.common/+auth                    (->handler handler)))
(defn- +message-only-exceptions [handler] (routes.common/+message-only-exceptions (+sanitize-streaming-errors (->handler handler))))
(defn- +public-exceptions       [handler] (routes.common/+public-exceptions       (+sanitize-streaming-errors (->handler handler))))

(declare routes)

;;; !!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!
;;; !!                                                                                                !!
;;; !!                  DO NOT ADD `metabase.api.*` NAMESPACES THAT CONTAIN ENDPOINTS                 !!
;;; !!                                                                                                !!
;;; !!   Please read https://metaboat.slack.com/archives/CKZEMT1MJ/p1738972144181069 for more info    !!
;;; !!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!

;;; ↓↓↓ KEEP THIS SORTED OR ELSE! ↓↓↓
(def ^:private route-map
  {"/action"               (+auth 'metabase.actions-rest.api)
   "/activity"             (+auth 'metabase.activity-feed.api)
   "/agent"                (metabase.agent-api.api/+agent-api-enabled metabase.agent-api.api/routes)
   "/alert"                (+auth metabase.pulse.api/alert-routes)
   "/analytics"            (+auth 'metabase.analytics.api)
   "/analytics-proxy"      (+public-exceptions metabase.analytics.api.proxy/routes)
   "/api-key"              (+auth 'metabase.api-keys.api)
   "/automagic-dashboards" (+auth metabase.xrays.api/automagic-dashboards-routes)
   "/bookmark"             (+auth 'metabase.bookmarks.api)
   "/bug-reporting"        (+auth 'metabase.bug-reporting.api)
   "/cache"                (+auth 'metabase.cache.api)
   "/card"                 (+auth metabase.queries-rest.api/card-routes)
   "/cards"                (+auth metabase.queries-rest.api/cards-routes)
   "/channel"              (+auth metabase.channel.rest.api/channel-routes)
   "/cloud-migration"      (+auth 'metabase.cloud-migration.api)
   "/collection"           (+auth 'metabase.collections-rest.api)
   "/comment"              (+auth metabase.comments.api/routes)
   "/dashboard"            (+auth 'metabase.dashboards-rest.api)
   "/data-studio"          (+auth metabase.data-studio.api/routes)
   "/database"             (+auth 'metabase.warehouses-rest.api)
   ;; The MCP Apps iframe credential is accepted for `/dataset`, whose endpoints declare no scope, so the
   ;; endpoint scope middleware cannot hold the `agent:sql:run` line here. The credential carries the minting
   ;; token's scopes as a signed claim, and the guard
   ;; spends that claim to stop a credential without `agent:sql:run` from POSTing raw SQL, and MCP's group
   ;; policy to stop a user denied `execute_sql`. The spec-generation
   ;; wrapper keeps the guard transparent to [[metabase.api.open-api/open-api-spec]] — a bare middleware fn here
   ;; fails openapi.json generation for the whole /api tree.
   ;; The query of a chart in a Metabot reply names its conversation and message in request headers;
   ;; `+query-run-link` checks them for the run's QueryExecution.
   "/dataset"              (+auth ((routes.common/wrap-middleware-for-open-api-spec-generation
                                    (comp (partial agent-api.query-guards/+refuse-unscoped-native-sql
                                                   #'mcp/check-execute-sql-allowed!)
                                          metabot/+query-run-link))
                                   (api.macros/ns-handler 'metabase.query-processor.api)))
   "/docs"                 (metabase.api.docs/make-routes #'routes)
   "/document"             (+auth metabase.documents.api/routes)
   "/dynamic-goal"         (+auth 'metabase.dynamic-goals.api)
   "/eid-translation"      (+auth 'metabase.eid-translation.api)
   "/email"                (+auth metabase.channel.rest.api/email-routes)
   "/embed"                (+message-only-exceptions (+without-current-user metabase.embedding-rest.api/embedding-routes))
   "/embed-mcp"            (+auth metabase.mcp.callback-api/routes)
   "/embed-theme"          (+auth metabase.embedding-rest.api/theme-routes)
   "/embedding-hub"        metabase.embedding-hub.api/routes
   "/embedding-sdk"        (+auth metabase.embedding-rest.api/sdk-routes)
   "/eval-trace"           (metabase.ai-tracing.api/+eval-capture-enabled metabase.ai-tracing.api/routes)
   "/exploration"          (+auth metabase.explorations.api/routes)
   "/field"                (+auth metabase.warehouse-schema-rest.api/field-routes)
   "/frontend-errors"      metabase.frontend-errors.api/routes
   "/geojson"              'metabase.geojson.rest.api
   "/glossary"             (+auth 'metabase.glossary.api)
   "/google"               (+auth metabase.sso.api/google-auth-routes)
   "/health-inspector"     (+auth 'metabase.health-inspector.api)
   "/http-request"         (+auth 'metabase.http-request.api)
   "/index"                (+auth 'metabase.indexes-rest.api)
   "/ldap"                 (+auth metabase.sso.api/ldap-routes)
   "/llm"                  (+auth metabase.llm.api/routes)
   "/logger"               (+auth 'metabase.logger.rest.api)
   "/login-history"        (+auth 'metabase.login-history.api)
   ;; `/mcp` is a legacy alias of the canonical `/metabase-mcp` below, kept for back-compat with
   ;; existing clients. See [[metabase.mcp.paths/endpoint-paths]].
   "/mcp"                  (metabase.mcp.v2.api/+mcp-enabled metabase.mcp.v2.api/handler)
   "/measure"              (+auth 'metabase.measures.api)
   "/metabase-mcp"         (metabase.mcp.v2.api/+mcp-enabled metabase.mcp.v2.api/handler)
   "/metabot"              metabase.metabot.api/routes
   "/metaplow-proxy"       (+public-exceptions metabase.analytics.api.metaplow-proxy/routes)
   "/metric"               (+auth 'metabase.metrics.api)
   "/model-index"          (+auth 'metabase.indexed-entities.api)
   "/native-query-snippet" (+auth 'metabase.native-query-snippets.api)
   "/notification"         metabase.notification.api/notification-routes
   "/notify"               (+static-apikey metabase.sync.api/notify-routes)
   "/oauth"                (+auth 'metabase.oauth-server.api.admin)
   "/osi"                  {"/ai-context" (+auth 'metabase.osi.ai-context.api)}
   "/permissions"          (+auth 'metabase.permissions-rest.api)
   "/persist"              (+auth 'metabase.model-persistence.api)
   "/premium-features"     (+auth metabase.premium-features.rest.api/routes)
   "/preview_embed"        (+auth metabase.embedding-rest.api/preview-embedding-routes)
   "/public"               (+public-exceptions (+without-current-user metabase.public-sharing-rest.api/routes))
   "/public-link-refusal"  (+auth metabase.public-sharing-rest.api/refusal-routes)
   "/pulse"                metabase.pulse.api/pulse-routes
   "/revision"             (+auth 'metabase.revisions.api)
   "/search"               (+auth metabase.search.api/routes)
   "/segment"              (+auth 'metabase.segments.rest.api)
   "/session"              metabase.session.api/routes
   "/setting"              (+auth 'metabase.settings-rest.api)
   "/setup"                'metabase.setup-rest.api
   "/slack"                (+auth metabase.channel.rest.api/slack-routes)
   "/table"                (+auth metabase.warehouse-schema-rest.api/table-routes)
   "/task"                 (+auth 'metabase.task-history.api)
   "/testing"              (if metabase.testing-api.core/enable-testing-routes? 'metabase.testing-api.api pass-thru-handler)
   "/tiles"                (+auth 'metabase.tiles.api)
   "/timeline"             (+auth metabase.timeline.api/timeline-routes)
   "/timeline-event"       (+auth metabase.timeline.api/timeline-event-routes)
   "/transform"            (+auth metabase.transforms-rest.api.transform/routes)
   "/transform-dag-run"    (+auth metabase.transforms-rest.api.transform/transform-dag-run-routes)
   "/transform-job"        (+auth metabase.transforms-rest.api.transform/transform-job-routes)
   "/transform-tag"        (+auth metabase.transforms-rest.api.transform/transform-tag-routes)
   "/upload"               (+auth 'metabase.upload.api)
   "/user"                 (+auth 'metabase.users-rest.api)
   "/user-key-value"       (+auth 'metabase.user-key-value.api)
   "/util"                 'metabase.api.util
   "/warehouse"            (+auth metabase.sync.api/warehouse-routes)})
;;; ↑↑↑ KEEP THIS SORTED OR ELSE ↑↑↑

;;; !!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!
;;; !!                                                                                                !!
;;; !!                  DO NOT ADD `metabase.api.*` NAMESPACES THAT CONTAIN ENDPOINTS                 !!
;;; !!                                                                                                !!
;;; !!   Please read https://metaboat.slack.com/archives/CKZEMT1MJ/p1738972144181069 for more info    !!
;;; !!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!

(def ^{:arglists '([request respond raise])} routes
  "Ring routes for API endpoints."
  ;; EE routes defined in [[metabase-enterprise.api-routes.routes/routes]] always get the first chance to handle a
  ;; request, if they exist. If they don't exist, this handler returns `nil` which means we will try the next handler.
  ;; This could be a zero-arity `defenterprise` that returns the EE routes, with `pass-thru-handler` as its OSS
  ;; body, which would take this namespace off the OSS-to-EE allowlist in `metabase.core.modules-test`. The EE body
  ;; would have to return the var `#'routes`, not its value, or REPL reloads of the EE routes stop reaching this table.
  (handlers/routes
   (if (and config/ee-available? (not *compile-files*))
     (requiring-resolve 'metabase-enterprise.api-routes.routes/routes)
     pass-thru-handler)
   (handlers/route-map-handler route-map)
   (if (and config/dev-available? (not *compile-files*))
     (requiring-resolve 'dev.api.routes/routes)
     pass-thru-handler)
   not-found-handler))
