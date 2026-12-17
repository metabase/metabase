import { PLUGIN_METABOT, PLUGIN_METABOT_DOCTOR } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import {
  MetabaseAIProviderSetup,
  hasMetabaseManagedProviderDetails,
} from "./components/MetabotAdmin/MetabaseAIProviderSetup";
import { TroubleshootingChat } from "./components/TroubleshootingChat";

export function initializePlugin() {
  // Without this token feature, the backend refuses each turn of the `doctor`
  // profile.
  if (hasPremiumFeature("metabot-doctor")) {
    PLUGIN_METABOT_DOCTOR.TroubleshootingChat = TroubleshootingChat;
  }

  if (
    hasPremiumFeature("offer-metabase-ai-managed") ||
    hasPremiumFeature("metabase-ai-managed") ||
    hasPremiumFeature("metabot-v3")
  ) {
    PLUGIN_METABOT.isEnabled = true;
    PLUGIN_METABOT.MetabaseAIProviderSetup = MetabaseAIProviderSetup;
    PLUGIN_METABOT.hasMetabaseManagedProviderDetails =
      hasMetabaseManagedProviderDetails;
  }
}
