(ns metabase-enterprise.core.init
  "Loads all enterprise namespaces that need to be loaded for side effects on system launch. By convention, these
  namespaces should follow the pattern

    metabase-enterprise.<module-name>.init

  In `:sidecar` boot profile (`MB_BOOT_PROFILE=sidecar`), non-sidecar enterprise `.init` namespaces are skipped
  at startup; in `:full` boot profile (default), every enterprise `.init` namespace is loaded eagerly as before.

  See https://metaboat.slack.com/archives/CKZEMT1MJ/p1736556522733279 for rationale behind this pattern."
  (:require
   [metabase-enterprise.data-apps.init]
   [metabase-enterprise.data-testing.init]
   [metabase-enterprise.dependencies.init]
   [metabase-enterprise.remote-sync.init]
   [metabase-enterprise.serialization.init]
   [metabase-enterprise.sso.init]
   [metabase-enterprise.workspaces.init]
   [metabase.config.core :as config]))

(def ^:private full-profile-init-namespaces
  "Enterprise module `.init` namespaces loaded eagerly in `:full` boot profile, skipped in `:sidecar` profile."
  '[metabase-enterprise.action-v2.init
    metabase-enterprise.advanced-config.init
    metabase-enterprise.agent-api.init
    metabase-enterprise.api-keys.init
    metabase-enterprise.audit-app.init
    metabase-enterprise.cache.init
    metabase-enterprise.content-diagnostics.init
    metabase-enterprise.custom-viz-plugin.init
    metabase-enterprise.data-complexity-score.init
    metabase-enterprise.database-replication.init
    metabase-enterprise.database-routing.init
    metabase-enterprise.gsheets.init
    metabase-enterprise.impersonation.init
    metabase-enterprise.mcp.init
    metabase-enterprise.memoize-monitor.init
    metabase-enterprise.metabot.doctor.init
    metabase-enterprise.metabot.init
    metabase-enterprise.mfa.init
    metabase-enterprise.replacement.init
    metabase-enterprise.sandbox.init
    metabase-enterprise.scim.init
    metabase-enterprise.search.entity-retrieval.init
    metabase-enterprise.search.semantic.init
    metabase-enterprise.security-center.init
    metabase-enterprise.stale.init
    metabase-enterprise.support-access-grants.init
    metabase-enterprise.tenants.init
    metabase-enterprise.transforms-python.init])

(when (and (not *compile-files*)
           (not (config/sidecar-boot-profile?)))
  (run! require full-profile-init-namespaces))
