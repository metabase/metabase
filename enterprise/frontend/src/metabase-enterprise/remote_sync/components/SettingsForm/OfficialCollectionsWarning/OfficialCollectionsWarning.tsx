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
        {t`Git integration replaces Official collections and content verification: synced content is what's official now. While git integration is on, those features and their badges are hidden. Metabot's "Only use verified or curated content" setting stays visible until you turn it off.`}
      </Text>
      <Text>
        {t`The collections below are still marked as official, each under its parent collections. To keep them official, sync them: choose "Use git-backed version control", turn off "Protect the main branch", then turn on each collection marked "Official content" under Advanced. A collection you turn on syncs with everything in it, including sub-collections.`}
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
