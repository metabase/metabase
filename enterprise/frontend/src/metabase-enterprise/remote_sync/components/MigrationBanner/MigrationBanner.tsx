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
  const canPush = useSelector(getCanPush);
  const isFolder = useSetting("git-sync-mode") === "folder";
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
          {getChangeMessage(isTypeChanged, isAutoImportChanged)}{" "}
          {getPushMessage(isReadWrite, canPush)}
        </Text>
      }
      closable
      onClose={() => setIsDismissed(true)}
      py="lg"
    />
  );
}

function getChangeMessage(
  isTypeChanged: boolean,
  isAutoImportChanged: boolean,
) {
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

  if (isTypeChanged && isAutoImportChanged) {
    return jt`${settingsLink} is now read-write, without automatic pulls, because some content isn't in your repository.`;
  }
  if (isTypeChanged) {
    return jt`${settingsLink} is now read-write because some content isn't in your repository.`;
  }
  return jt`${settingsLink} no longer pulls automatically because some content isn't in your repository.`;
}

function getPushMessage(isReadWrite: boolean, canPush: boolean) {
  return match({ isReadWrite, canPush })
    .with({ isReadWrite: false }, () => t`Switch to read-write to push it.`)
    .with(
      { canPush: false },
      () => t`Turn off main branch protection to push it.`,
    )
    .with({ canPush: true }, () => t`Push your changes to add it.`)
    .exhaustive();
}
