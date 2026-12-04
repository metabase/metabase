import { PLUGIN_CONTENT_VERIFICATION } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { EntityModerationIcon } from "./components/EntityModerationIcon";
import { MetabotVerifiedContentConfigurationPane } from "./components/MetabotVerifiedContentConfigurationPane";
import { MetricFilterControls } from "./components/MetricFilterControls";
import { ModelFilterControls } from "./components/ModelFilterControls";
import {
  ModerationReviewTextForDashboard,
  ModerationReviewTextForQuestion,
} from "./components/ModerationReviewText";
import { ModerationStatusIcon } from "./components/ModerationStatusIcon";
import { useCardMenuItems, useDashboardMenuItems } from "./hooks";

/**
 * Initialize content verification plugin features that depend on hasPremiumFeature.
 */
export function initializePlugin() {
  if (hasPremiumFeature("content_verification")) {
    PLUGIN_CONTENT_VERIFICATION.isEnabled = true;
    PLUGIN_CONTENT_VERIFICATION.EntityModerationIcon = EntityModerationIcon;
    PLUGIN_CONTENT_VERIFICATION.ModerationReviewTextForQuestion =
      ModerationReviewTextForQuestion;
    PLUGIN_CONTENT_VERIFICATION.ModerationReviewTextForDashboard =
      ModerationReviewTextForDashboard;
    PLUGIN_CONTENT_VERIFICATION.ModerationStatusIcon = ModerationStatusIcon;
    PLUGIN_CONTENT_VERIFICATION.MetabotVerifiedContentConfigurationPane =
      MetabotVerifiedContentConfigurationPane;
    PLUGIN_CONTENT_VERIFICATION.ModelFilterControls = ModelFilterControls;
    PLUGIN_CONTENT_VERIFICATION.MetricFilterControls = MetricFilterControls;
    PLUGIN_CONTENT_VERIFICATION.useCardMenuItems = useCardMenuItems;
    PLUGIN_CONTENT_VERIFICATION.useDashboardMenuItems = useDashboardMenuItems;
  }
}
