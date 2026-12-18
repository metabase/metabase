import { PLUGIN_DATA_APPS } from "metabase/plugins";
import { useListDataAppsQuery } from "metabase-enterprise/api";
import { decorateHttpActionRow } from "metabase-enterprise/http-actions/decorate-http-action-row";
import {
  LazyHttpActionPage,
  getServiceRoutes,
} from "metabase-enterprise/http-actions/routes";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { getDataStudioDataAppRoutes } from "./data-studio/routes";
import { EmbedDataAppPicker } from "./embedding/EmbedDataAppPicker";
import { getRoutes, registerDataAppsPagePrefetch } from "./host/routes";
import { DataAppsNavbarSection } from "./navbar/DataAppsNavbarSection";

export { isDataAppOpenable } from "./utils";

function useDataApps({ skip }: { skip: boolean }) {
  return useListDataAppsQuery(undefined, { skip });
}

/**
 * Initialize data-apps plugin features, gated on the `data-apps` token feature.
 */
export function initializePlugin() {
  if (hasPremiumFeature("data-apps")) {
    PLUGIN_DATA_APPS.isEnabled = true;
    PLUGIN_DATA_APPS.getRoutes = getRoutes;
    PLUGIN_DATA_APPS.getDataStudioRoutes = getDataStudioDataAppRoutes;
    PLUGIN_DATA_APPS.getServiceRoutes = getServiceRoutes;
    PLUGIN_DATA_APPS.HttpActionPage = LazyHttpActionPage;
    PLUGIN_DATA_APPS.decorateHttpActionRow = decorateHttpActionRow;
    PLUGIN_DATA_APPS.MainNavbarSection = DataAppsNavbarSection;
    PLUGIN_DATA_APPS.useDataApps = useDataApps;
    PLUGIN_DATA_APPS.EmbedDataAppPicker = EmbedDataAppPicker;
    registerDataAppsPagePrefetch();
  }
}
