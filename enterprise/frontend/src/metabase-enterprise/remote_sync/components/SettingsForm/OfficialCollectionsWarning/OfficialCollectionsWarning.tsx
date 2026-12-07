import { useMemo } from "react";
import { t } from "ttag";

import {
  SETTINGS_CARD_STACK_PROPS,
  SETTINGS_CARD_TITLE_PROPS,
  SettingsSection,
} from "metabase/settings-components";
import { Text } from "metabase/ui";
import type {
  Collection,
  RegularCollectionId,
  RemoteSyncType,
} from "metabase-types/api";

import { OfficialCollectionsTable } from "./OfficialCollectionsTable";
import { getUnsyncedCollections } from "./utils";

type OfficialCollectionsWarningProps = {
  syncType: RemoteSyncType;
  protectMainBranch: boolean;
  syncedCollections: Record<RegularCollectionId, boolean>;
  collections: Collection[];
  tenantCollections: Collection[];
};

export function OfficialCollectionsWarning({
  syncType,
  protectMainBranch,
  syncedCollections,
  collections,
  tenantCollections,
}: OfficialCollectionsWarningProps) {
  const unsyncedCollections = useMemo(
    () =>
      getUnsyncedCollections(collections, {
        syncType,
        protectMainBranch,
        syncedCollections,
      }),
    [collections, syncType, protectMainBranch, syncedCollections],
  );
  const unsyncedTenantCollections = useMemo(
    () =>
      getUnsyncedCollections(tenantCollections, {
        syncType,
        protectMainBranch,
        syncedCollections,
      }),
    [tenantCollections, syncType, protectMainBranch, syncedCollections],
  );

  if (
    unsyncedCollections.length === 0 &&
    unsyncedTenantCollections.length === 0
  ) {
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
        {t`To keep their content official, move your old Official collections into a synced collection. Each one goes into git with all of its contents and sub-collections. Here's every collection that was marked as official and isn't synced yet, under its parent collections.`}
      </Text>
      {unsyncedCollections.length > 0 && (
        <OfficialCollectionsTable
          title={t`Collections`}
          collections={unsyncedCollections}
        />
      )}
      {unsyncedTenantCollections.length > 0 && (
        <OfficialCollectionsTable
          title={t`Shared tenant collections`}
          collections={unsyncedTenantCollections}
        />
      )}
    </SettingsSection>
  );
}
