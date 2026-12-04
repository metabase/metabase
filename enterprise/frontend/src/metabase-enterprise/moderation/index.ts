import { PLUGIN_MODERATION, type RemoteSyncOpts } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { EntityModerationIcon } from "./components/EntityModerationIcon";
import { MetabotVerifiedContentConfigurationPane } from "./components/MetabotVerifiedContentConfigurationPane";
import {
  ModerationReviewTextForDashboard,
  ModerationReviewTextForQuestion,
} from "./components/ModerationReviewText";
import { ModerationStatusIcon } from "./components/ModerationStatusIcon";
import { useCardMenuItems, useDashboardMenuItems } from "./hooks/useMenuItems";
import { getModerationTimelineEvents, getStatusIcon } from "./service";

/**
 * Initialize moderation plugin features that depend on hasPremiumFeature.
 */
export function initializePlugin() {
  if (hasPremiumFeature("content_verification")) {
    Object.assign(PLUGIN_MODERATION, {
      EntityModerationIcon,
      ModerationReviewTextForQuestion,
      ModerationReviewTextForDashboard,
      ModerationStatusIcon,
      getStatusIcon: (status: string | undefined, opts: RemoteSyncOpts) =>
        opts.isRemoteSyncEnabled ? undefined : getStatusIcon(status),
      getModerationTimelineEvents,
      useCardMenuItems,
      useDashboardMenuItems,
      MetabotVerifiedContentConfigurationPane,
    });
  }
}
