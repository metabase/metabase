(ns metabase-enterprise.api-routes.routes
  "API routes that are only available when running Metabase® Enterprise Edition™. Even tho these routes are available,
  not all routes might work unless we have a valid premium features token to enable those features.

  These routes should generally live under prefixes like `/api/ee/<feature>/` -- see the
  `enterprise/backend/README.md` for more details."
  (:require
   [metabase-enterprise.api.core :as ee.api]
   [metabase-enterprise.data-studio.api]
   [metabase-enterprise.data-testing.action-api]
   [metabase-enterprise.data-testing.api]
   [metabase-enterprise.data-testing.card-api]
   [metabase-enterprise.data-testing.fixture-api]
   [metabase-enterprise.data-testing.measure-api]
   [metabase-enterprise.data-testing.run-api]
   [metabase-enterprise.data-testing.segment-api]
   [metabase-enterprise.data-testing.suite-api]
   [metabase-enterprise.dependencies.api]
   [metabase-enterprise.erd.api]
   [metabase-enterprise.library.api]
   [metabase-enterprise.lint.api]
   [metabase-enterprise.remote-sync.api]
   [metabase-enterprise.serialization.api]
   [metabase-enterprise.transforms.api]
   [metabase-enterprise.workspaces.api]
   [metabase.api.macros :as api.macros]
   [metabase.api.util.handlers :as handlers]
   [metabase.config.core :as config]
   [metabase.util.i18n :refer [deferred-tru]]))

(def ^:private full-profile-route-namespaces
  "Enterprise API route namespaces loaded lazily in `:sidecar` boot profile and eagerly in `:full` boot profile."
  '[metabase-enterprise.action-v2.api
    metabase-enterprise.advanced-config.api.logs
    metabase-enterprise.advanced-permissions.api.routes
    metabase-enterprise.audit-app.api.routes
    metabase-enterprise.billing.api.routes
    metabase-enterprise.browser-sandboxing.api
    metabase-enterprise.cloud-add-ons.api
    metabase-enterprise.cloud-proxy.api
    metabase-enterprise.content-diagnostics.api
    metabase-enterprise.content-translation.routes
    metabase-enterprise.content-verification.api.routes
    metabase-enterprise.custom-viz-plugin.api
    metabase-enterprise.data-apps.api
    metabase-enterprise.data-complexity-score.api
    metabase-enterprise.database-replication.api
    metabase-enterprise.database-routing.api
    metabase-enterprise.email.api
    metabase-enterprise.gsheets.api
    metabase-enterprise.mcp.api.permissions
    metabase-enterprise.metabot-analytics.api
    metabase-enterprise.metabot.api
    metabase-enterprise.metabot.api.routes
    metabase-enterprise.mfa.routes
    metabase-enterprise.permission-debug.api
    metabase-enterprise.replacement.api
    metabase-enterprise.sandbox.api.routes
    metabase-enterprise.scim.routes
    metabase-enterprise.search.semantic.api
    metabase-enterprise.security-center.api
    metabase-enterprise.session-management.api
    metabase-enterprise.stale.api
    metabase-enterprise.support-access-grants.api
    metabase-enterprise.tenants.api
    metabase-enterprise.transforms-python.api
    metabase-enterprise.upload-management.api])

(when (and (not *compile-files*)
           (not (config/sidecar-boot-profile?)))
  (run! require full-profile-route-namespaces))

(def ^:private required-feature->message
  {:advanced-permissions       (deferred-tru "Advanced Permissions")
   :ai-controls                (deferred-tru "AI Controls")
   :attached-dwh               (deferred-tru "Attached DWH")
   :audit-app                  (deferred-tru "Audit app")
   :collection-cleanup         (deferred-tru "Collection Cleanup")
   :content-diagnostics        (deferred-tru "Content Diagnostics")
   :content-translation        (deferred-tru "Content translation")
   :custom-viz                 (deferred-tru "Custom Visualizations")
   :data-apps                  (deferred-tru "Data Apps")
   :library                    (deferred-tru "Library")
   :dependencies               (deferred-tru "Dependency Tracking")
   :schema-viewer              (deferred-tru "Schema Viewer")
   :embedding                  (deferred-tru "Embedding")
   :remote-sync                (deferred-tru "Git Integration")
   :etl-connections            (deferred-tru "ETL Connections")
   :etl-connections-pg         (deferred-tru "ETL Connections PG replication")
   :scim                       (deferred-tru "SCIM configuration")
   :semantic-search            (deferred-tru "Semantic Search")
   :admin-security-center      (deferred-tru "Security Center")
   :serialization              (deferred-tru "Serialization")
   :session-management         (deferred-tru "Session management")
   :table-data-editing         (deferred-tru "Table Data Editing")
   :tenants                    (deferred-tru "Tenants")
   :upload-management          (deferred-tru "Upload Management")
   :database-routing           (deferred-tru "Database Routing")
   :metabot-v3                (deferred-tru "Metabot")
   :cloud-custom-smtp          (deferred-tru "Custom SMTP")
   :support-users              (deferred-tru "Support Users")
   :transforms-python          (deferred-tru "Transforms Python")
   :transforms-testing         (deferred-tru "Transforms Testing")
   :workspaces                 (deferred-tru "Workspaces")})

(defn- premium-handler [handler required-feature]
  (let [handler (cond-> handler
                  (simple-symbol? handler) api.macros/ns-handler)]
    (->> handler
         (ee.api/+require-premium-feature required-feature (required-feature->message required-feature)))))

(def ^:private naughty-routes-map
  "The following routes are NAUGHTY and do not follow the naming convention (i.e., they do not start with
  `/ee/<feature>/`).

  TODO -- Please fix them! See #22687"
  (cond-> {"/moderation-review" (handlers/lazy-var-route 'metabase-enterprise.content-verification.api.routes/routes)
           "/mt"                (handlers/lazy-var-route 'metabase-enterprise.sandbox.api.routes/sandbox-routes)}
    ;; In sidecar boot profile, avoid loading sandbox routes on every `/api/table` call.
    (not (config/sidecar-boot-profile?))
    (assoc "/table" (handlers/lazy-var-route 'metabase-enterprise.sandbox.api.routes/sandbox-table-routes))))

;;; ↓↓↓ KEEP THIS SORTED OR ELSE! ↓↓↓
(def ^:private ee-routes-map
  "/api/ee routes. The following routes are NICE and do follow the `/ee/<feature>/` naming convention. Please add new
  routes here and follow the convention."
  {"/action-v2"                    (premium-handler (handlers/lazy-var-route 'metabase-enterprise.action-v2.api/routes) :table-data-editing)
   "/advanced-permissions"         (premium-handler (handlers/lazy-var-route 'metabase-enterprise.advanced-permissions.api.routes/routes) :advanced-permissions)
   "/ai-controls"                  (handlers/routes
                                    (handlers/route-map-handler
                                     {"/mcp-permissions" (handlers/lazy-var-route 'metabase-enterprise.mcp.api.permissions/routes)})
                                    (premium-handler (handlers/lazy-var-route 'metabase-enterprise.metabot.api.routes/routes) :ai-controls))
   "/action-test"                  (premium-handler metabase-enterprise.data-testing.action-api/routes :transforms-testing)
   "/apps"                         (premium-handler (handlers/lazy-var-route 'metabase-enterprise.data-apps.api/routes) :data-apps)
   "/audit-app"                    (premium-handler (handlers/lazy-var-route 'metabase-enterprise.audit-app.api.routes/routes) :audit-app)
   "/billing"                      (handlers/lazy-var-route 'metabase-enterprise.billing.api.routes/routes)
   "/card-test"                    (premium-handler metabase-enterprise.data-testing.card-api/routes :transforms-testing)
   "/content-diagnostics"          (premium-handler (handlers/lazy-var-route 'metabase-enterprise.content-diagnostics.api/routes) :content-diagnostics)
   "/content-translation"          (premium-handler (handlers/lazy-var-route 'metabase-enterprise.content-translation.routes/routes) :content-translation)
   "/custom-viz-plugin"            (premium-handler (handlers/lazy-var-route 'metabase-enterprise.custom-viz-plugin.api/routes) :custom-viz)
   "/cloud-add-ons"                (handlers/lazy-var-route 'metabase-enterprise.cloud-add-ons.api/routes)
   "/cloud-proxy"                  (handlers/lazy-var-route 'metabase-enterprise.cloud-proxy.api/routes)
   "/data-complexity-score"        (handlers/lazy-var-route 'metabase-enterprise.data-complexity-score.api/routes)
   "/data-studio"                  (premium-handler metabase-enterprise.data-studio.api/routes :library)
   "/data-test-run"                (premium-handler metabase-enterprise.data-testing.run-api/routes :transforms-testing)
   "/database-replication"         (-> (handlers/lazy-var-route 'metabase-enterprise.database-replication.api/routes)
                                       (premium-handler :attached-dwh)
                                       (premium-handler :etl-connections)
                                       (premium-handler :etl-connections-pg))
   "/database-routing"             (premium-handler (handlers/lazy-var-route 'metabase-enterprise.database-routing.api/routes) :database-routing)
   "/dependencies"                 (premium-handler metabase-enterprise.dependencies.api/routes :dependencies)
   "/email"                        (premium-handler (handlers/lazy-var-route 'metabase-enterprise.email.api/routes) :cloud-custom-smtp)
   "/erd"                          (premium-handler metabase-enterprise.erd.api/routes :schema-viewer)
   "/remote-sync"                  (premium-handler metabase-enterprise.remote-sync.api/routes :remote-sync)
   "/replacement"                  (premium-handler (handlers/lazy-var-route 'metabase-enterprise.replacement.api/routes) :dependencies)
   "/gsheets"                      (-> (handlers/lazy-var-route 'metabase-enterprise.gsheets.api/routes)
                                       (premium-handler :attached-dwh)
                                       (premium-handler :etl-connections))
   "/library"                      (premium-handler metabase-enterprise.library.api/routes :library)
   "/lint"                         (premium-handler metabase-enterprise.lint.api/routes :dependencies)
   "/logs"                         (premium-handler (handlers/lazy-ns-route 'metabase-enterprise.advanced-config.api.logs) :audit-app)
   "/metabot"                      (premium-handler (handlers/lazy-ns-route 'metabase-enterprise.metabot.api) :metabot-v3)
   "/metabot-analytics"            (premium-handler (handlers/lazy-var-route 'metabase-enterprise.metabot-analytics.api/routes) :audit-app)
   "/mfa"                          (handlers/lazy-var-route 'metabase-enterprise.mfa.routes/routes)
   "/browser-sandboxing"           (handlers/lazy-var-route 'metabase-enterprise.browser-sandboxing.api/routes)
   "/permission_debug"             (premium-handler (handlers/lazy-var-route 'metabase-enterprise.permission-debug.api/routes) :advanced-permissions)
   "/test-fixture"                 (premium-handler metabase-enterprise.data-testing.fixture-api/routes :transforms-testing)
   "/test-suite"                   (premium-handler metabase-enterprise.data-testing.suite-api/routes :transforms-testing)
   "/transform-test"               (premium-handler metabase-enterprise.data-testing.api/routes :transforms-testing)
   "/transforms"                   (premium-handler metabase-enterprise.transforms.api/routes :transforms-python)
   "/transforms-python"            (premium-handler (handlers/lazy-var-route 'metabase-enterprise.transforms-python.api/routes) :transforms-python)
   "/scim"                         (premium-handler (handlers/lazy-var-route 'metabase-enterprise.scim.routes/routes) :scim)
   "/measure-test"                 (premium-handler metabase-enterprise.data-testing.measure-api/routes :transforms-testing)
   "/segment-test"                 (premium-handler metabase-enterprise.data-testing.segment-api/routes :transforms-testing)
   "/semantic-search"              (premium-handler (handlers/lazy-var-route 'metabase-enterprise.search.semantic.api/routes) :semantic-search)
   "/security-center"              (premium-handler (handlers/lazy-var-route 'metabase-enterprise.security-center.api/routes) :admin-security-center)
   "/serialization"                (premium-handler metabase-enterprise.serialization.api/routes :serialization)
   "/session-management"           (premium-handler (handlers/lazy-var-route 'metabase-enterprise.session-management.api/routes) :session-management)
   "/stale"                        (premium-handler (handlers/lazy-var-route 'metabase-enterprise.stale.api/routes) :collection-cleanup)
   "/support-access-grant"         (premium-handler (handlers/lazy-var-route 'metabase-enterprise.support-access-grants.api/routes) :support-users)
   "/tenant"                       (premium-handler (handlers/lazy-var-route 'metabase-enterprise.tenants.api/routes) :tenants)
   "/upload-management"            (premium-handler (handlers/lazy-var-route 'metabase-enterprise.upload-management.api/routes) :upload-management)
   "/workspace-instance"           (premium-handler metabase-enterprise.workspaces.api/instance-routes :workspaces)
   "/workspace-manager"            (premium-handler metabase-enterprise.workspaces.api/manager-routes :workspaces)})
;;; ↑↑↑ KEEP THIS SORTED OR ELSE ↑↑↑

(def ^:private routes-map
  (merge
   naughty-routes-map
   {"/ee" ee-routes-map}))

(def ^{:arglists '([request respond raise])} routes
  "API routes only available when running Metabase® Enterprise Edition™.

  Almost all of these start with `/api/ee, but a handful of naughty routes (see [[naughty-routes-map]]) do not follow
  this convention."
  (handlers/route-map-handler routes-map))
