(ns metabase.api-routes.routes
  (:require
   [compojure.route :as route]
   [metabase.api-keys.api]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.api.routes.common :as routes.common :refer [+static-apikey]]
   [metabase.api.util]
   [metabase.api.util.handlers :as handlers]
   [metabase.collections-rest.api]
   [metabase.config.core :as config]
   [metabase.dashboards-rest.api]
   [metabase.data-studio.api]
   [metabase.eid-translation.api]
   [metabase.embedding-rest.api]
   [metabase.measures.api]
   [metabase.metrics.api]
   [metabase.native-query-snippets.api]
   [metabase.permissions-rest.api]
   [metabase.premium-features.rest.api]
   [metabase.queries-rest.api]
   [metabase.query-processor.api]
   [metabase.request.core :as request]
   [metabase.revisions.api]
   [metabase.segments.rest.api]
   [metabase.server.streaming-response :as streaming-response]
   [metabase.session.api]
   [metabase.settings-rest.api]
   [metabase.setup-rest.api]
   [metabase.sync.api]
   [metabase.transforms-rest.api.transform]
   [metabase.transforms-rest.api.transform-job]
   [metabase.transforms-rest.api.transform-tag]
   [metabase.users-rest.api]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.warehouse-schema-rest.api]
   [metabase.warehouses-rest.api]))

(comment metabase.api-keys.api/keep-me
         metabase.api.util/keep-me
         metabase.collections-rest.api/keep-me
         metabase.dashboards-rest.api/keep-me
         metabase.data-studio.api/keep-me
         metabase.eid-translation.api/keep-me
         metabase.measures.api/keep-me
         metabase.metrics.api/keep-me
         metabase.native-query-snippets.api/keep-me
         metabase.permissions-rest.api/keep-me
         metabase.query-processor.api/keep-me
         metabase.revisions.api/keep-me
         metabase.segments.rest.api/keep-me
         metabase.settings-rest.api/keep-me
         metabase.setup-rest.api/keep-me
         metabase.transforms-rest.api.transform/keep-me
         metabase.transforms-rest.api.transform-job/keep-me
         metabase.transforms-rest.api.transform-tag/keep-me
         metabase.users-rest.api/keep-me
         metabase.warehouses-rest.api/keep-me)

(def ^:private full-profile-route-namespaces
  "API route namespaces loaded lazily in `:sidecar` boot profile and eagerly in `:full` boot profile."
  '[metabase.actions-rest.api
    metabase.activity-feed.api
    metabase.agent-api.api
    metabase.agent-api.query-guards
    metabase.ai-tracing.api
    metabase.analytics.api
    metabase.analytics.api.metaplow-proxy
    metabase.analytics.api.proxy
    metabase.api.docs
    metabase.bookmarks.api
    metabase.bug-reporting.api
    metabase.cache.api
    metabase.channel.rest.api
    metabase.cloud-migration.api
    metabase.comments.api
    metabase.documents.api
    metabase.dynamic-goals.api
    metabase.embedding-hub.api
    metabase.explorations.api
    metabase.frontend-errors.api
    metabase.geojson.rest.api
    metabase.glossary.api
    metabase.health-inspector.api
    metabase.indexed-entities.api
    metabase.indexes-rest.api
    metabase.llm.api
    metabase.logger.rest.api
    metabase.login-history.api
    metabase.mcp.callback-api
    metabase.mcp.core
    metabase.mcp.v2.api
    metabase.metabot.api
    metabase.metabot.core
    metabase.model-persistence.api
    metabase.notification.api
    metabase.oauth-server.api.admin
    metabase.osi.ai-context.api
    metabase.public-sharing-rest.api
    metabase.pulse.api
    metabase.search.api
    metabase.sso.api
    metabase.task-history.api
    metabase.testing-api.api
    metabase.testing-api.core
    metabase.tiles.api
    metabase.timeline.api
    metabase.upload.api
    metabase.user-key-value.api
    metabase.xrays.api])

(when (and (not *compile-files*)
           (not (config/sidecar-boot-profile?)))
  (run! require full-profile-route-namespaces))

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
  [[metabase.public-sharing-rest.api/error-response]]."
  [handler]
  (let [error-response-fn (delay (requiring-resolve 'metabase.public-sharing-rest.api/error-response))]
    (fn [request respond raise]
      (handler request
               (fn [response]
                 (respond (streaming-response/with-error-response-fn
                            response
                            @error-response-fn)))
               raise))))

(def ^:private ^{:arglists '([handler])} +sanitize-streaming-errors
  (routes.common/wrap-middleware-for-open-api-spec-generation sanitize-streaming-errors))

(defn- without-current-user
  "Middleware that runs `handler` with no current user, keeping only the request's locale."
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

(defn- dataset-handler []
  (let [base (api.macros/ns-handler 'metabase.query-processor.api)]
    (+auth
     (if (or *compile-files* (config/sidecar-boot-profile?))
       base
       (let [refuse-unscoped (requiring-resolve 'metabase.agent-api.query-guards/+refuse-unscoped-native-sql)
             check-sql       (requiring-resolve 'metabase.mcp.core/check-execute-sql-allowed!)
             query-run-link  (requiring-resolve 'metabase.metabot.core/+query-run-link)]
         ((routes.common/wrap-middleware-for-open-api-spec-generation
           (comp (partial refuse-unscoped check-sql)
                 query-run-link))
          base))))))

;;; ↓↓↓ KEEP THIS SORTED OR ELSE! ↓↓↓
(def ^:private route-map
  {"/action"               (+auth (handlers/lazy-ns-route 'metabase.actions-rest.api))
   "/activity"             (+auth (handlers/lazy-ns-route 'metabase.activity-feed.api))
   "/agent"                (handlers/lazy-route #((requiring-resolve 'metabase.agent-api.api/+agent-api-enabled)
                                                  @(requiring-resolve 'metabase.agent-api.api/routes)))
   "/alert"                (+auth (handlers/lazy-var-route 'metabase.pulse.api/alert-routes))
   "/analytics"            (+auth (handlers/lazy-ns-route 'metabase.analytics.api))
   "/analytics-proxy"      (+public-exceptions (handlers/lazy-var-route 'metabase.analytics.api.proxy/routes))
   "/api-key"              (+auth 'metabase.api-keys.api)
   "/automagic-dashboards" (+auth (handlers/lazy-var-route 'metabase.xrays.api/automagic-dashboards-routes))
   "/bookmark"             (+auth (handlers/lazy-ns-route 'metabase.bookmarks.api))
   "/bug-reporting"        (+auth (handlers/lazy-ns-route 'metabase.bug-reporting.api))
   "/cache"                (+auth (handlers/lazy-ns-route 'metabase.cache.api))
   "/card"                 (+auth metabase.queries-rest.api/card-routes)
   "/cards"                (+auth metabase.queries-rest.api/cards-routes)
   "/channel"              (+auth (handlers/lazy-var-route 'metabase.channel.rest.api/channel-routes))
   "/cloud-migration"      (+auth (handlers/lazy-ns-route 'metabase.cloud-migration.api))
   "/collection"           (+auth 'metabase.collections-rest.api)
   "/comment"              (+auth (handlers/lazy-var-route 'metabase.comments.api/routes))
   "/dashboard"            (+auth 'metabase.dashboards-rest.api)
   "/data-studio"          (+auth metabase.data-studio.api/routes)
   "/database"             (+auth 'metabase.warehouses-rest.api)
   "/dataset"              (dataset-handler)
   "/docs"                 (handlers/lazy-route #((requiring-resolve 'metabase.api.docs/make-routes) #'routes))
   "/document"             (+auth (handlers/lazy-var-route 'metabase.documents.api/routes))
   "/dynamic-goal"         (+auth (handlers/lazy-ns-route 'metabase.dynamic-goals.api))
   "/eid-translation"      (+auth 'metabase.eid-translation.api)
   "/email"                (+auth (handlers/lazy-var-route 'metabase.channel.rest.api/email-routes))
   "/embed"                (+message-only-exceptions (+without-current-user metabase.embedding-rest.api/embedding-routes))
   "/embed-mcp"            (+auth (handlers/lazy-var-route 'metabase.mcp.callback-api/routes))
   "/embed-theme"          (+auth metabase.embedding-rest.api/theme-routes)
   "/embedding-hub"        (handlers/lazy-var-route 'metabase.embedding-hub.api/routes)
   "/embedding-sdk"        (+auth metabase.embedding-rest.api/sdk-routes)
   "/eval-trace"           (handlers/lazy-route #((requiring-resolve 'metabase.ai-tracing.api/+eval-capture-enabled)
                                                  @(requiring-resolve 'metabase.ai-tracing.api/routes)))
   "/exploration"          (+auth (handlers/lazy-var-route 'metabase.explorations.api/routes))
   "/field"                (+auth metabase.warehouse-schema-rest.api/field-routes)
   "/frontend-errors"      (handlers/lazy-var-route 'metabase.frontend-errors.api/routes)
   "/geojson"              (handlers/lazy-ns-route 'metabase.geojson.rest.api)
   "/glossary"             (+auth (handlers/lazy-ns-route 'metabase.glossary.api))
   "/google"               (+auth (handlers/lazy-var-route 'metabase.sso.api/google-auth-routes))
   "/health-inspector"     (+auth (handlers/lazy-ns-route 'metabase.health-inspector.api))
   "/index"                (+auth (handlers/lazy-ns-route 'metabase.indexes-rest.api))
   "/ldap"                 (+auth (handlers/lazy-var-route 'metabase.sso.api/ldap-routes))
   "/llm"                  (+auth (handlers/lazy-var-route 'metabase.llm.api/routes))
   "/logger"               (+auth (handlers/lazy-ns-route 'metabase.logger.rest.api))
   "/login-history"        (+auth (handlers/lazy-ns-route 'metabase.login-history.api))
   "/mcp"                  (handlers/lazy-route #((requiring-resolve 'metabase.mcp.v2.api/+mcp-enabled)
                                                  @(requiring-resolve 'metabase.mcp.v2.api/handler)))
   "/measure"              (+auth 'metabase.measures.api)
   "/metabase-mcp"         (handlers/lazy-route #((requiring-resolve 'metabase.mcp.v2.api/+mcp-enabled)
                                                  @(requiring-resolve 'metabase.mcp.v2.api/handler)))
   "/metabot"              (handlers/lazy-var-route 'metabase.metabot.api/routes)
   "/metaplow-proxy"       (+public-exceptions (handlers/lazy-var-route 'metabase.analytics.api.metaplow-proxy/routes))
   "/metric"               (+auth 'metabase.metrics.api)
   "/model-index"          (+auth (handlers/lazy-ns-route 'metabase.indexed-entities.api))
   "/native-query-snippet" (+auth 'metabase.native-query-snippets.api)
   "/notification"         (handlers/lazy-var-route 'metabase.notification.api/notification-routes)
   "/notify"               (+static-apikey metabase.sync.api/notify-routes)
   "/oauth"                (+auth (handlers/lazy-ns-route 'metabase.oauth-server.api.admin))
   "/osi"                  {"/ai-context" (+auth (handlers/lazy-ns-route 'metabase.osi.ai-context.api))}
   "/permissions"          (+auth 'metabase.permissions-rest.api)
   "/persist"              (+auth (handlers/lazy-ns-route 'metabase.model-persistence.api))
   "/premium-features"     (+auth metabase.premium-features.rest.api/routes)
   "/preview_embed"        (+auth metabase.embedding-rest.api/preview-embedding-routes)
   "/public"               (+public-exceptions (+without-current-user (handlers/lazy-var-route 'metabase.public-sharing-rest.api/routes)))
   "/public-link-refusal"  (+auth (handlers/lazy-var-route 'metabase.public-sharing-rest.api/refusal-routes))
   "/pulse"                (handlers/lazy-var-route 'metabase.pulse.api/pulse-routes)
   "/revision"             (+auth 'metabase.revisions.api)
   "/search"               (+auth (handlers/lazy-route
                                   (fn []
                                     (require 'metabase.search.init)
                                     @(requiring-resolve 'metabase.search.api/routes))))
   "/segment"              (+auth 'metabase.segments.rest.api)
   "/session"              metabase.session.api/routes
   "/setting"              (+auth 'metabase.settings-rest.api)
   "/setup"                'metabase.setup-rest.api
   "/slack"                (+auth (handlers/lazy-var-route 'metabase.channel.rest.api/slack-routes))
   "/table"                (+auth metabase.warehouse-schema-rest.api/table-routes)
   "/task"                 (+auth (handlers/lazy-ns-route 'metabase.task-history.api))
   "/testing"              (handlers/lazy-route #(if @(requiring-resolve 'metabase.testing-api.core/enable-testing-routes?)
                                                   (do (require 'metabase.testing-api.api)
                                                       (api.macros/ns-handler 'metabase.testing-api.api))
                                                   pass-thru-handler))
   "/tiles"                (+auth (handlers/lazy-ns-route 'metabase.tiles.api))
   "/timeline"             (+auth (handlers/lazy-var-route 'metabase.timeline.api/timeline-routes))
   "/timeline-event"       (+auth (handlers/lazy-var-route 'metabase.timeline.api/timeline-event-routes))
   "/transform"            (+auth metabase.transforms-rest.api.transform/routes)
   "/transform-dag-run"    (+auth metabase.transforms-rest.api.transform/transform-dag-run-routes)
   "/transform-job"        (+auth metabase.transforms-rest.api.transform/transform-job-routes)
   "/transform-tag"        (+auth metabase.transforms-rest.api.transform/transform-tag-routes)
   "/upload"               (+auth (handlers/lazy-ns-route 'metabase.upload.api))
   "/user"                 (+auth 'metabase.users-rest.api)
   "/user-key-value"       (+auth (handlers/lazy-ns-route 'metabase.user-key-value.api))
   "/util"                 'metabase.api.util
   "/warehouse"            (+auth metabase.sync.api/warehouse-routes)})
;;; ↑↑↑ KEEP THIS SORTED OR ELSE ↑↑↑

(def ^{:arglists '([request respond raise])} routes
  "Ring routes for API endpoints."
  (handlers/routes
   (if (and config/ee-available? (not *compile-files*))
     (requiring-resolve 'metabase-enterprise.api-routes.routes/routes)
     pass-thru-handler)
   (handlers/route-map-handler route-map)
   (if (and config/dev-available? (not *compile-files*))
     (requiring-resolve 'dev.api.routes/routes)
     pass-thru-handler)
   not-found-handler))
