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

export function OfficialCollectionsWarning() {
  const { hasOfficialCollections } = useListCollectionsQuery(
    PLUGIN_OFFICIAL_COLLECTIONS.isEnabled ? undefined : skipToken,
    {
      selectFromResult: ({ data = [] }) => ({
        hasOfficialCollections: data.some(
          (collection) =>
            collection.authority_level === OFFICIAL_COLLECTION.type,
        ),
      }),
    },
  );

  if (!hasOfficialCollections) {
    return null;
  }

  return (
    <SettingsSection
      title={t`Migrate your old Official collections to git`}
      titleProps={SETTINGS_CARD_TITLE_PROPS}
      stackProps={SETTINGS_CARD_STACK_PROPS}
    >
      <Text>
        {t`Git integration replaces the old Official Collections feature. Synced content is what's official now. When git integration is enabled, the old feature is hidden, including badges.`}
      </Text>
    </SettingsSection>
  );
}
