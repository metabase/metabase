import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import { PLUGIN_METABOT_SLASH_COMMANDS } from "metabase/metabot";
import {
  PLUGIN_ADMIN_USER_MENU_ITEMS,
  PLUGIN_ADMIN_USER_MENU_ROUTES,
  PLUGIN_AUDIT,
} from "metabase/plugins";
import { Menu } from "metabase/ui";
import * as Urls from "metabase/urls";
import { handleMetabotSlashCommand } from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/slash-commands";
import {
  getAiAuditingRoutes,
  getAiAuditingUpsellRoutes,
  registerAiAuditingPagePrefetch,
  registerAiAuditingUpsellPagePrefetch,
} from "metabase-enterprise/monitor/ai-auditing/routes";
import { hasPremiumFeature } from "metabase-enterprise/settings";
import type { User } from "metabase-types/api";

import { AnalyticsExportStatus } from "./components/AnalyticsExportStatus";
import { CollectionExportAnalytics } from "./components/CollectionExportAnalytics";
import { CollectionInstanceAnalyticsIcon } from "./components/CollectionInstanceAnalyticsIcon";
import { InsightsLink } from "./components/InsightsLink";
import { InsightsMenuItem } from "./components/InsightsMenuItem";
import { useGetDefaultCollectionId } from "./hooks";
import { getUserMenuRoutes } from "./routes";
import { isAuditDb } from "./utils";

const getUserMenuItems = (user: User): React.ReactNode => [
  <Menu.Item
    component={ForwardRefLink}
    to={Urls.unsubscribeUser(user)}
    key="unsubscribe"
  >
    {t`Unsubscribe from all subscriptions / alerts`}
  </Menu.Item>,
];

/**
 * Initialize audit app plugin features that depend on hasPremiumFeature.
 */
export function initializePlugin() {
  if (hasPremiumFeature("audit_app")) {
    PLUGIN_ADMIN_USER_MENU_ITEMS.push(getUserMenuItems);
    PLUGIN_ADMIN_USER_MENU_ROUTES.push(getUserMenuRoutes);
    PLUGIN_AUDIT.isEnabled = true;
    PLUGIN_AUDIT.isAuditDb = isAuditDb;
    PLUGIN_AUDIT.InsightsLink = InsightsLink;
    PLUGIN_AUDIT.InsightsMenuItem = InsightsMenuItem;
    PLUGIN_AUDIT.AnalyticsExportStatus = AnalyticsExportStatus;
    PLUGIN_AUDIT.CollectionExportAnalytics = CollectionExportAnalytics;
    PLUGIN_AUDIT.CollectionInstanceAnalyticsIcon =
      CollectionInstanceAnalyticsIcon;
    PLUGIN_AUDIT.useGetDefaultCollectionId = useGetDefaultCollectionId;
    PLUGIN_AUDIT.isAiAuditingEnabled = true;
    if (hasPremiumFeature("ai_controls")) {
      PLUGIN_AUDIT.getAiAuditingRoutes = getAiAuditingRoutes;
      registerAiAuditingPagePrefetch();
    } else {
      PLUGIN_AUDIT.getAiAuditingRoutes = getAiAuditingUpsellRoutes;
      registerAiAuditingUpsellPagePrefetch();
    }
    PLUGIN_METABOT_SLASH_COMMANDS.handleSlashCommand =
      handleMetabotSlashCommand;
  }
}
