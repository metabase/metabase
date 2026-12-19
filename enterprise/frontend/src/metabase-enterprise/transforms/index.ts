import { PLUGIN_TRANSFORMS } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { ModelPersistenceAlert } from "./components/ModelPersistenceAlert";
import { TransformsUpsellPage } from "./upsells/pages/TransformsUpsellPage";

// transforms is not a regular plugin, but a set of addons - basic transforms + python transforms
export function initializePlugin() {
  PLUGIN_TRANSFORMS.TransformsUpsellPage = TransformsUpsellPage;
  PLUGIN_TRANSFORMS.isEnabled = !!hasPremiumFeature("transforms-basic");
  if (PLUGIN_TRANSFORMS.isEnabled) {
    PLUGIN_TRANSFORMS.ModelPersistenceAlert = ModelPersistenceAlert;
  }
}
