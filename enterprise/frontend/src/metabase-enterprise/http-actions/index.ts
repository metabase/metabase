import { PLUGIN_HTTP_ACTIONS } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { getDataStudioHttpActionRoutes } from "./routes";

/**
 * Initialize the Data Studio HTTP actions section, gated on the `data-apps` token feature.
 */
export function initializePlugin() {
  if (hasPremiumFeature("data-apps")) {
    PLUGIN_HTTP_ACTIONS.isEnabled = true;
    PLUGIN_HTTP_ACTIONS.getDataStudioRoutes = getDataStudioHttpActionRoutes;
  }
}
