import { PLUGIN_TABLE_REMAPPING } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { getTransformRoutes } from "./routes";
import { canAccessTableRemappings } from "./selectors";

export function initializePlugin() {
  if (hasPremiumFeature("table-remapping")) {
    PLUGIN_TABLE_REMAPPING.canAccessTableRemappings = canAccessTableRemappings;
    PLUGIN_TABLE_REMAPPING.getTransformRoutes = getTransformRoutes;
  }
}
