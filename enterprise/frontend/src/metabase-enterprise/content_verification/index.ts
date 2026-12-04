import { PLUGIN_CONTENT_VERIFICATION } from "metabase/plugins";
import type { State } from "metabase/redux/store";
import { PLUGIN_SEARCH_FILTERS } from "metabase/search/plugins";
import { getIsRemoteSyncEnabled } from "metabase/settings";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { getVerifiedFilter } from "./VerifiedFilter";
import { MetricFilterControls, getDefaultMetricFilters } from "./metrics";
import { ModelFilterControls, getDefaultModelFilters } from "./models";

/**
 * Initialize content verification plugin features that depend on hasPremiumFeature.
 */
export function initializePlugin() {
  if (hasPremiumFeature("content_verification")) {
    Object.assign(PLUGIN_SEARCH_FILTERS, { getVerifiedFilter });
    Object.assign(PLUGIN_CONTENT_VERIFICATION, {
      getIsContentVerificationEnabled: (state: State) =>
        !getIsRemoteSyncEnabled(state),
      ModelFilterControls,
      getDefaultModelFilters,
      getDefaultMetricFilters,
      MetricFilterControls,
    });
  }
}
