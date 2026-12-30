import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import { useUpdateMetabotMutation } from "metabase/metabot";
import { useSelector } from "metabase/redux";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { SettingHeader } from "metabase/settings-components";
import { Stack, Switch } from "metabase/ui";
import type { MetabotInfo } from "metabase-types/api";

type MetabotVerifiedContentConfigurationPaneProps = {
  metabot: MetabotInfo;
};

export function MetabotVerifiedContentConfigurationPane({
  metabot,
}: MetabotVerifiedContentConfigurationPaneProps) {
  const [updateMetabot, { isLoading: isUpdating }] = useUpdateMetabotMutation();
  const [sendToast] = useToast();
  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);

  const handleVerifiedContentToggle = async (checked: boolean) => {
    const result = await updateMetabot({
      id: metabot.id,
      use_verified_content: checked,
    });

    if (result.error) {
      sendToast({
        message: t`Error updating Metabot`,
        variant: "negative",
      });
    }
  };

  return (
    <Stack gap="sm">
      <SettingHeader
        id="verified-content"
        title={t`Verified or curated content`}
        description={
          isSyncedContentOfficial
            ? t`When enabled, Metabot will only use content in synced collections or published to the library. This setting doesn't apply to AI explorations or SQL generation.`
            : t`When enabled, Metabot will only use content that's verified, in an official collection, or published to the library. This setting doesn't apply to AI explorations or SQL generation.`
        }
      />
      <Switch
        label={t`Only use verified or curated content`}
        checked={!!metabot.use_verified_content}
        onChange={(e) => handleVerifiedContentToggle(e.target.checked)}
        disabled={isUpdating}
        w="auto"
      />
    </Stack>
  );
}
