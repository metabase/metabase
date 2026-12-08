import { t } from "ttag";

import {
  SETTINGS_CARD_STACK_PROPS,
  SETTINGS_CARD_TITLE_PROPS,
  SettingsSection,
} from "metabase/settings-components";
import { Text } from "metabase/ui";
import type { Collection } from "metabase-types/api";

import { OfficialCollectionsTable } from "./OfficialCollectionsTable";

type OfficialCollectionsWarningProps = {
  collections: Collection[];
  tenantCollections: Collection[];
};

export function OfficialCollectionsWarning({
  collections,
  tenantCollections,
}: OfficialCollectionsWarningProps) {
  if (collections.length === 0 && tenantCollections.length === 0) {
    return null;
  }

  return (
    <SettingsSection
      title={t`Move your old Official collections to git`}
      titleProps={SETTINGS_CARD_TITLE_PROPS}
      stackProps={SETTINGS_CARD_STACK_PROPS}
    >
      <Text>
        {t`Git integration replaces the old Official collections and content verification features. Synced content is what's official now. When git integration is enabled, the old features are hidden, including their badges. Metabot's "Only use verified or curated content" setting stays while it's on.`}
      </Text>
      <Text>
        {t`To keep their content official, turn on the collections that hold them in the Advanced section below, where they're marked as "Official content". Each collection you turn on goes into git with all of its contents and sub-collections. Here's every collection that's still marked as official, under its parent collections.`}
      </Text>
      {collections.length > 0 && (
        <OfficialCollectionsTable
          title={t`Collections`}
          collections={collections}
        />
      )}
      {tenantCollections.length > 0 && (
        <OfficialCollectionsTable
          title={t`Shared tenant collections`}
          collections={tenantCollections}
        />
      )}
    </SettingsSection>
  );
}
