import { PLUGIN_IS_EE_BUILD } from "metabase/plugins";

// SETTINGS OVERRIDES:
PLUGIN_IS_EE_BUILD.isEEBuild = () => true;

import "./shared";
// PLUGINS THAT DON'T USE hasPremiumFeature (imported immediately):
import "./license";
// PLUGINS THAT USE hasPremiumFeature (import initialization functions):
import { initializePlugin as initializeAdvancedPermissions } from "./advanced_permissions";
import { initializePlugin as initializeAiControls } from "./ai-controls";
import { initializePlugin as initializeApplicationPermissions } from "./application_permissions";
import { initializePlugin as initializeAuditApp } from "./audit_app";
import { initializePlugin as initializeAuth } from "./auth";
import { initializePlugin as initializeCaching } from "./caching";
import { initializePlugin as initializeCollectionCleanup } from "./collection-cleanup";
import { initializePlugin as initializeContentVerification } from "./content-verification";
import { initializePlugin as initializeContentTranslation } from "./content_translation";
import { initializePlugin as initializeCustomViz } from "./custom_viz";
import { initializePlugin as initializeDataApps } from "./data-apps";
import { initializePlugin as initializeLibrary } from "./data-studio/library";
import { initializePlugin as initializeDataTesting } from "./data-testing";
import { initializePlugin as initializeDatabaseReplication } from "./database_replication";
import { initializePlugin as initializeDatabaseRouting } from "./database_routing";
import { initializePlugin as initializeDependencies } from "./dependencies";
import { initializePlugin as initializeEmbedding } from "./embedding";
import { initializePlugin as initializeEmbeddingSdk } from "./embedding-sdk";
import { initializePlugin as initializeEmbeddingIframeSdk } from "./embedding_iframe_sdk";
import { initializePlugin as initializeEmbeddingIframeSdkSetup } from "./embedding_iframe_sdk_setup";
import { initializePlugin as initializeFeatureLevelPermissions } from "./feature_level_permissions";
import { initializePlugin as initializeGroupManagers } from "./group_managers";
import { initializePlugin as initializeMetabot } from "./metabot";
import { initializePlugin as initializeModelPersistence } from "./model_persistence";
import { initializePlugin as initializeMonitorApiKeyUsage } from "./monitor/api-key-usage";
import { initializePlugin as initializeMonitorContentDiagnostics } from "./monitor/content-diagnostics";
import { initializePlugin as initializeMonitorDependencyDiagnostics } from "./monitor/dependency-diagnostics";
import { initializePlugin as initializeMonitorOAuthClientManagement } from "./monitor/oauth-client-management";
import { initializePlugin as initializeMonitorSessionManagement } from "./monitor/session-management";
import { initializePlugin as initializeTools } from "./monitor/tools";
import { initializePlugin as initializeMultiFactorAuth } from "./multi_factor_auth";
import { initializePlugin as initializeOfficialCollections } from "./official-collections";
import { initializePlugin as initializePermissionPreview } from "./permission_preview";
import { initializePlugin as initializeRemoteSync } from "./remote_sync";
import { initializePlugin as initializeReplacement } from "./replacement";
import { initializePlugin as initializeResourceDownloads } from "./resource_downloads";
import { initializePlugin as initializeSandboxes } from "./sandboxes";
import { initializePlugin as initializeSchemaViewer } from "./schema_viewer";
import { initializePlugin as initializeSecurityCenter } from "./security_center";
import { initializePlugin as initializeSemanticSearch } from "./semantic_search";
import { initializePlugin as initializeSharing } from "./sharing";
import { initializePlugin as initializeSmtpOverride } from "./smtp-override";
import { initializePlugin as initializeSnippets } from "./snippets";
import { initializePlugin as initializeSupport } from "./support";
import { initializePlugin as initializeTableEditing } from "./table-editing";
import { initializePlugin as initializeTenants } from "./tenants";
import { initializePlugin as initializeTransforms } from "./transforms";
import { initializePlugin as initializeTransformsInspector } from "./transforms-inspector";
import { initializePlugin as initializeTransformsPython } from "./transforms-python";
import { initializePlugin as initializeUploadManagement } from "./upload_management";
import { initializePlugin as initializeUserProvisioning } from "./user_provisioning";
import { initializePlugin as initializeWhitelabel } from "./whitelabel";
import { initializePlugin as initializeWorkspaces } from "./workspaces";
import { initializePlugin as initializeWritableConnection } from "./writable_connection";

/**
 * Initialize all enterprise plugins that use hasPremiumFeature.
 * Must be called after token features are available.
 * (Let's try to keep the list sorted alphabetically).
 */
export function initializePlugins() {
  initializeAdvancedPermissions();
  initializeAiControls();
  initializeApplicationPermissions();
  initializeAuditApp();
  initializeAuth();
  initializeCaching();
  initializeCollectionCleanup();
  initializeContentTranslation();
  initializeContentVerification();
  initializeCustomViz();
  initializeDataApps();
  initializeDatabaseReplication();
  initializeDatabaseRouting();
  initializeDependencies();
  initializeEmbedding();
  initializeEmbeddingIframeSdk();
  initializeEmbeddingIframeSdkSetup();
  initializeEmbeddingSdk();
  initializeFeatureLevelPermissions();
  initializeGroupManagers();
  initializeLibrary();
  initializeMetabot();
  initializeModelPersistence();
  initializeMonitorApiKeyUsage();
  initializeMonitorContentDiagnostics();
  initializeMonitorDependencyDiagnostics();
  initializeMonitorOAuthClientManagement();
  initializeMonitorSessionManagement();
  initializeMultiFactorAuth();
  initializeOfficialCollections();
  initializePermissionPreview();
  initializeRemoteSync();
  initializeReplacement();
  initializeResourceDownloads();
  initializeSandboxes();
  initializeSchemaViewer();
  initializeSecurityCenter();
  initializeSemanticSearch();
  initializeSharing();
  initializeSmtpOverride();
  initializeSnippets();
  initializeSupport();
  initializeTableEditing();
  initializeTenants?.();
  initializeTools();
  initializeTransforms();
  initializeTransformsInspector();
  initializeDataTesting();
  initializeTransformsPython();
  initializeUploadManagement();
  initializeUserProvisioning();
  initializeWhitelabel();
  initializeWorkspaces();
  initializeWritableConnection();
}
