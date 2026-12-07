(ns metabase.core.init
  "Loads all namespaces that need to be loaded for side effects on system launch. By convention, these
  namespaces should follow the pattern

    metabase.<module-name>.init

  In `:sidecar` boot profile (`MB_BOOT_PROFILE=sidecar`), non-sidecar module `.init` namespaces are skipped at
  startup to cut classloading time and memory; in `:full` boot profile (default), every module `.init` namespace
  is loaded eagerly as before.

  See https://metaboat.slack.com/archives/CKZEMT1MJ/p1736556522733279 for rationale behind this pattern."
  (:require
   [metabase.api-keys.init]
   [metabase.api-scope.init]
   [metabase.api.init]
   [metabase.app-db.init]
   [metabase.appearance.init]
   [metabase.auth-identity.init]
   [metabase.classloader.init]
   [metabase.collections.init]
   [metabase.config.core :as config]
   [metabase.dashboards.init]
   [metabase.driver.init]
   [metabase.eid-translation.init]
   [metabase.embedding.init]
   [metabase.events.init]
   [metabase.lib-be.init]
   [metabase.lib.init]
   [metabase.logger.init]
   [metabase.measures.init]
   [metabase.models.init]
   [metabase.native-query-snippets.init]
   [metabase.parameters.init]
   [metabase.permissions.init]
   [metabase.premium-features.init]
   [metabase.queries.init]
   [metabase.query-processor.init]
   [metabase.request.init]
   [metabase.revisions.init]
   [metabase.sample-data.init]
   [metabase.segments.init]
   [metabase.server.init]
   [metabase.session.init]
   [metabase.settings.init]
   [metabase.setup.init]
   [metabase.sql-parsing.init]
   [metabase.sql-tools.init]
   [metabase.sso.init]
   [metabase.sync.init]
   [metabase.system.init]
   [metabase.transforms-base.init]
   [metabase.transforms.init]
   [metabase.types.init]
   [metabase.users.init]
   [metabase.version.init]
   [metabase.warehouse-schema.init]
   [metabase.warehouses.init]))

(def ^:private full-profile-init-namespaces
  "Module `.init` namespaces loaded eagerly in `:full` boot profile, and skipped in `:sidecar` boot profile."
  '[metabase.actions.init
    metabase.activity-feed.init
    metabase.agent-api.init
    metabase.ai-tracing.init
    metabase.analytics.init
    metabase.audit-app.init
    metabase.batch-processing.init
    metabase.bookmarks.init
    metabase.bug-reporting.init
    metabase.cache.init
    metabase.change-log.init
    metabase.channel.init
    metabase.cloud-migration.init
    metabase.comments.init
    metabase.content-translation.init
    metabase.content-verification.init
    metabase.documents.init
    metabase.explorations.init
    metabase.geojson.init
    metabase.glossary.init
    metabase.health-inspector.init
    metabase.indexed-entities.init
    metabase.indexes.init
    metabase.llm.init
    metabase.login-history.init
    metabase.mcp.init
    metabase.metabot.init
    metabase.mfa.init
    metabase.model-persistence.init
    metabase.mq.init
    metabase.notification.init
    metabase.oauth-server.init
    metabase.osi.init
    metabase.product-feedback.init
    metabase.public-sharing.init
    metabase.pulse.init
    metabase.search.init
    metabase.slackbot.init
    metabase.store-api.init
    metabase.task-history.init
    metabase.testing-api.init
    metabase.tiles.init
    metabase.timeline.init
    metabase.tracing.init
    metabase.upload.init
    metabase.usage-metadata.init
    metabase.user-key-value.init
    metabase.view-log.init
    metabase.xrays.init])

(when (and (not *compile-files*)
           (not (config/sidecar-boot-profile?)))
  (run! require full-profile-init-namespaces))

;; load EE init code on system launch if it exists.
(when (and (not *compile-files*)
           config/ee-available?)
  (require 'metabase-enterprise.core.init))
