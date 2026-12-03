import { PLUGIN_CONTENT_VERIFICATION } from "metabase/plugins";
import { PLUGIN_SEARCH_FILTERS } from "metabase/search/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { CuratedFilter } from "./CuratedFilter";
import { MetricFilterControls, getDefaultMetricFilters } from "./metrics";
import { ModelFilterControls, getDefaultModelFilters } from "./models";

/**
 * Initialize content verification plugin features that depend on hasPremiumFeature.
 */
export function initializePlugin() {
  if (
    hasPremiumFeature("content_verification") ||
    hasPremiumFeature("official_collections") ||
    hasPremiumFeature("library")
  ) {
    Object.assign(PLUGIN_SEARCH_FILTERS, { CuratedFilter });
    Object.assign(PLUGIN_CONTENT_VERIFICATION, {
      curatedSearchEnabled: true,
      ModelFilterControls,
      getDefaultModelFilters,
      getDefaultMetricFilters,
      MetricFilterControls,
    });
  }
  if (hasPremiumFeature("content_verification")) {
    Object.assign(PLUGIN_CONTENT_VERIFICATION, {
      contentVerificationEnabled: true,
    });
  }
}
