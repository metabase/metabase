import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { AppBarControls } from "./components/AppBarControls";
import { SettingsModal } from "./components/SettingsModal";
import { SettingsNavItem } from "./components/SettingsNavItem";
import { SettingsPage } from "./components/SettingsPage";
import { SetupMenuItem } from "./components/SetupMenuItem";
import { TableRemappingDatabaseSection } from "./components/TableRemappingDatabaseSection";
import { WorktreesNavItem } from "./components/WorktreesNavItem";
import { getDataStudioRoutes, getTransformRoutes } from "./routes";
import { canAccessTableRemappings } from "./selectors";

export function initializePlugin() {
  if (hasPremiumFeature("remote_sync")) {
    PLUGIN_REMOTE_SYNC.isEnabled = true;
    PLUGIN_REMOTE_SYNC.SettingsNavItem = SettingsNavItem;
    PLUGIN_REMOTE_SYNC.SettingsPage = SettingsPage;
    PLUGIN_REMOTE_SYNC.SettingsModal = SettingsModal;
    PLUGIN_REMOTE_SYNC.SetupMenuItem = SetupMenuItem;
    PLUGIN_REMOTE_SYNC.WorktreesNavItem = WorktreesNavItem;
    PLUGIN_REMOTE_SYNC.DatabaseSection = TableRemappingDatabaseSection;
    PLUGIN_REMOTE_SYNC.getDataStudioRoutes = getDataStudioRoutes;
    PLUGIN_REMOTE_SYNC.getTransformRoutes = getTransformRoutes;
    PLUGIN_REMOTE_SYNC.canAccessTableRemappings = canAccessTableRemappings;
    PLUGIN_REMOTE_SYNC.AppBarControls = AppBarControls;
  }
}
