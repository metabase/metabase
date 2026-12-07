import { t } from "ttag";

import { skipToken, useListCollectionsQuery } from "metabase/api";
import { OFFICIAL_COLLECTION } from "metabase/common/collections/constants";
import { PLUGIN_OFFICIAL_COLLECTIONS } from "metabase/plugins";
import {
  SETTINGS_CARD_STACK_PROPS,
  SETTINGS_CARD_TITLE_PROPS,
  SettingsSection,
} from "metabase/settings-components";
import { Text } from "metabase/ui";

import { OfficialCollectionsTable } from "./OfficialCollectionsTable";

export function OfficialCollectionsWarning() {
  const { data: collections = [] } = useListCollectionsQuery(
    PLUGIN_OFFICIAL_COLLECTIONS.isEnabled
      ? { "authority-level": OFFICIAL_COLLECTION.type }
      : skipToken,
  );

  if (collections.length === 0) {
    return null;
  }

  return (
    <SettingsSection
      title={t`Move your old Official collections to git`}
      titleProps={SETTINGS_CARD_TITLE_PROPS}
      stackProps={SETTINGS_CARD_STACK_PROPS}
    >
      <Text>
        {t`Git integration replaces the old Official collections and content verification features. Synced content is what's official now. When git integration is enabled, the old features are hidden, including their badges.`}
      </Text>
      <Text>
        {t`To keep their content official, move your old Official collections into a synced collection. Each one goes into git with all of its contents and sub-collections. Here's every collection that was marked as official.`}
      </Text>
      <OfficialCollectionsTable collections={collections} />
    </SettingsSection>
  );
}
