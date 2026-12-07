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
      title={t`Official collections and verification are hidden with git integration`}
      titleProps={SETTINGS_CARD_TITLE_PROPS}
      stackProps={SETTINGS_CARD_STACK_PROPS}
    >
      <Text>
        {t`With git integration on, synced collections are the official ones, and Official collections and content verification are hidden, including the Official and verified badges and the Verify actions. To keep content official, move it into a synced collection.`}
      </Text>
      <OfficialCollectionsTable collections={collections} />
    </SettingsSection>
  );
}
