import type { ModalComponentProps } from "metabase/common/components/ModalRoute";
import { PLUGIN_IS_EE_BUILD, PLUGIN_SUPPORT } from "metabase/plugins";
import { PluginPlaceholderModal } from "metabase/plugins/components/PluginPlaceholder";
import { hasPremiumFeature } from "metabase-enterprise/settings";
import { featureGatedComponent } from "metabase-enterprise/settings/feature-gated-route";

import {
  GrantAccessModal,
  SupportSettingsSection,
} from "./components/SupportSettingsSection";

export function initializePlugin() {
  if (!PLUGIN_IS_EE_BUILD.isEEBuild()) {
    return;
  }

  PLUGIN_SUPPORT.GrantAccessModal = featureGatedComponent<ModalComponentProps>(
    "support-users",
    GrantAccessModal,
    PluginPlaceholderModal,
  );

  if (hasPremiumFeature("support-users")) {
    PLUGIN_SUPPORT.isEnabled = true;
    PLUGIN_SUPPORT.SupportSettings = SupportSettingsSection;
  }
}
