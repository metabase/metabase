import { PLUGIN_OFFICIAL_COLLECTIONS } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { CollectionAuthorityLevelDisplay } from "./components/CollectionAuthorityLevelDisplay";
import { CollectionAuthorityLevelIcon } from "./components/CollectionAuthorityLevelIcon";
import { FormCollectionAuthorityLevel } from "./components/FormCollectionAuthorityLevel";

export function initializePlugin() {
  if (hasPremiumFeature("official_collections")) {
    PLUGIN_OFFICIAL_COLLECTIONS.isEnabled = true;
    PLUGIN_OFFICIAL_COLLECTIONS.FormCollectionAuthorityLevelPicker =
      FormCollectionAuthorityLevel;
    PLUGIN_OFFICIAL_COLLECTIONS.CollectionAuthorityLevelIcon =
      CollectionAuthorityLevelIcon;
    PLUGIN_OFFICIAL_COLLECTIONS.CollectionAuthorityLevelDisplay =
      CollectionAuthorityLevelDisplay;
  }
}
