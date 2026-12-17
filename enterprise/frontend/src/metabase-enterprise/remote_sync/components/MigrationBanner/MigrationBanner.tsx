import { match } from "ts-pattern";
import { jt, t } from "ttag";

import { Banner } from "metabase/common/components/Banner";
import { Link } from "metabase/common/components/Link";
import {
  getCanPush,
  getIsDefaultWorktree,
  getIsRemoteSyncConfigured,
} from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { useSetting, useUserSetting } from "metabase/settings";
import { Anchor, Text } from "metabase/ui";
import * as Urls from "metabase/urls";

export function MigrationBanner() {
  const isConfigured = useSelector(getIsRemoteSyncConfigured);
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);
  const isFolder = useSetting("git-sync-mode") === "folder";
  const canPush = useSelector(getCanPush);
  const isReadWrite = useSetting("git-sync-type") === "read-write";
  const isTypeChanged =
    useSetting("git-sync-original-type") != null && isReadWrite;
  const isAutoImportChanged =
    useSetting("git-sync-original-auto-import") != null;
  const [isDismissed, setIsDismissed] = useUserSetting(
    "dismissed-git-sync-migration-banner",
    { shouldDebounce: false },
  );

  if (
    !isConfigured ||
    !isDefaultWorktree ||
    isFolder ||
    isDismissed ||
    (!isTypeChanged && !isAutoImportChanged)
  ) {
    return null;
  }

  return (
    <Banner
      icon="warning_round_filled"
      bg="background_surface-warning"
      contentGroupProps={{ wrap: "nowrap" }}
      body={
        <Text lh="inherit">
          {getChangeMessage(isTypeChanged)}{" "}
          {isReadWrite && !canPush
            ? t`Turn off main branch protection to push it.`
            : getPushMessage(isTypeChanged, isAutoImportChanged)}
        </Text>
      }
      closable
      onClose={() => setIsDismissed(true)}
      py="lg"
    />
  );
}

function getChangeMessage(isTypeChanged: boolean) {
  const settingsLink = (
    <Anchor
      key="link"
      component={Link}
      to={Urls.remoteSyncSettings()}
      fw="bold"
      c="inherit"
      td="underline"
    >
      {t`Git integration`}
    </Anchor>
  );

  return isTypeChanged
    ? jt`You have content that isn't in your repository yet, so ${settingsLink} is now read-write.`
    : jt`You have content that isn't in your repository yet, so ${settingsLink} stopped pulling automatically.`;
}

function getPushMessage(isTypeChanged: boolean, isAutoImportChanged: boolean) {
  return match({ isTypeChanged, isAutoImportChanged })
    .with(
      { isTypeChanged: true, isAutoImportChanged: true },
      () => t`Push it, then go back to read-only with automatic pulls.`,
    )
    .with({ isTypeChanged: true }, () => t`Push it, then go back to read-only.`)
    .with(
      { isTypeChanged: false },
      () => t`Push it, then turn automatic pulls back on.`,
    )
    .exhaustive();
}
