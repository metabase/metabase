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
          {isTypeChanged
            ? t`Library and transforms now always sync, but some content isn't in your repository, so Git integration switched to read-write.`
            : t`Library and transforms now always sync, but some content isn't in your repository, so Git integration stopped pulling automatically.`}{" "}
          {getNextStepMessage({
            isProtected: isReadWrite && !canPush,
            isTypeChanged,
            isAutoImportChanged,
          })}
        </Text>
      }
      closable
      onClose={() => setIsDismissed(true)}
      py="lg"
    />
  );
}

type NextStepOptions = {
  isProtected: boolean;
  isTypeChanged: boolean;
  isAutoImportChanged: boolean;
};

function getNextStepMessage(options: NextStepOptions) {
  const settingsLink = (
    <Anchor
      key="link"
      component={Link}
      to={Urls.remoteSyncSettings()}
      fw="bold"
      c="inherit"
      td="underline"
    >
      {t`Admin settings`}
    </Anchor>
  );

  return match(options)
    .with(
      { isProtected: true },
      () => jt`Turn off main branch protection in ${settingsLink} to push it.`,
    )
    .with(
      { isTypeChanged: true, isAutoImportChanged: true },
      () =>
        jt`Push it, then go back to read-only with automatic pulls in ${settingsLink}.`,
    )
    .with(
      { isTypeChanged: true },
      () => jt`Push it, then go back to read-only in ${settingsLink}.`,
    )
    .with(
      { isTypeChanged: false },
      () => jt`Push it, then turn automatic pulls back on in ${settingsLink}.`,
    )
    .exhaustive();
}
