import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import { useUpdateMetabotMutation } from "metabase/metabot";
import { useSelector } from "metabase/redux";
import { getIsRemoteSyncEnabled } from "metabase/settings";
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
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);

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
          // While Git integration is on, synced collections are the official ones, and an Official badge doesn't count.
          isRemoteSyncEnabled
            ? t`When enabled, Metabot will only use content that's verified, in a collection synced with Git, or published to the library. Git integration is on, so an Official badge alone doesn't count. This setting doesn't apply to AI explorations or SQL generation.`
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
