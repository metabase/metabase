import { useMemo } from "react";
import { t } from "ttag";

import {
  SETTINGS_CARD_STACK_PROPS,
  SETTINGS_CARD_TITLE_PROPS,
  SettingsSection,
} from "metabase/settings-components";
import { Text } from "metabase/ui";
import type { Collection } from "metabase-types/api";

import type { SettingsFormValues } from "../../../types";

import { OfficialCollectionsTable } from "./OfficialCollectionsTable";
import { getTurnOnMessage, getUnsyncedRows } from "./utils";

type OfficialCollectionsWarningProps = {
  collections: Collection[];
  tenantCollections: Collection[];
  values: SettingsFormValues;
};

export function OfficialCollectionsWarning({
  collections,
  tenantCollections,
  values,
}: OfficialCollectionsWarningProps) {
  const rows = useMemo(
    () => getUnsyncedRows(collections, values.collections),
    [collections, values.collections],
  );
  const tenantRows = useMemo(
    () => getUnsyncedRows(tenantCollections, values.collections),
    [tenantCollections, values.collections],
  );

  if (rows.length === 0 && tenantRows.length === 0) {
    return null;
  }

  const turnOnMessage = getTurnOnMessage([...rows, ...tenantRows], values);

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
      {rows.length > 0 && (
        <OfficialCollectionsTable title={t`Collections`} rows={rows} />
      )}
      {tenantRows.length > 0 && (
        <OfficialCollectionsTable
          title={t`Shared tenant collections`}
          rows={tenantRows}
        />
      )}
      {turnOnMessage != null && <Text>{turnOnMessage}</Text>}
    </SettingsSection>
  );
}
