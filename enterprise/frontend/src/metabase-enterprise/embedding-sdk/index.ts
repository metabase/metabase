import {
  PLUGIN_EMBEDDING_SDK,
  PLUGIN_FEATURE_LEVEL_PERMISSIONS,
} from "metabase/plugins";
import { canDownloadResults } from "metabase-enterprise/feature_level_permissions/query-downloads";
import { hasPremiumFeature } from "metabase-enterprise/settings";

/**
 * Initialize embedding SDK plugin features that depend on hasPremiumFeature.
 */
export function initializePlugin() {
  if (hasPremiumFeature("embedding_sdk")) {
    PLUGIN_EMBEDDING_SDK.isEnabled = () => true;
  }

  if (hasPremiumFeature("advanced_permissions")) {
    PLUGIN_FEATURE_LEVEL_PERMISSIONS.canDownloadResults = canDownloadResults;
  }
}
