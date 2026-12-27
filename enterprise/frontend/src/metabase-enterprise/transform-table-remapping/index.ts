import { PLUGIN_TRANSFORM_TABLE_REMAPPING } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { TransformTableRemappingDatabaseSection } from "./components/TransformTableRemappingDatabaseSection";
import { getTransformRoutes } from "./routes";
import { canAccessTransformTableRemappings } from "./selectors";

export function initializePlugin() {
  if (hasPremiumFeature("transform-table-remapping")) {
    PLUGIN_TRANSFORM_TABLE_REMAPPING.canAccessTransformTableRemappings =
      canAccessTransformTableRemappings;
    PLUGIN_TRANSFORM_TABLE_REMAPPING.getTransformRoutes = getTransformRoutes;
    PLUGIN_TRANSFORM_TABLE_REMAPPING.DatabaseSection =
      TransformTableRemappingDatabaseSection;
  }
}
