import { jt, t } from "ttag";

import { Banner } from "metabase/common/components/Banner";
import { Link } from "metabase/common/components/Link";
import {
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
  const syncType = useSetting("git-sync-type");
  const isTypeChanged =
    useSetting("git-sync-original-type") != null && syncType === "read-write";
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
          {getMessage(isTypeChanged, isAutoImportChanged)}
        </Text>
      }
      closable
      onClose={() => setIsDismissed(true)}
      py="lg"
    />
  );
}

function getMessage(isTypeChanged: boolean, isAutoImportChanged: boolean) {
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
    return jt`${settingsLink} is now read-write, without automatic pulls, because some content isn't in your repository. Push your changes to add it, then turn read-only and automatic pulls back on.`;
  }
  if (isTypeChanged) {
    return jt`${settingsLink} is now read-write because some content isn't in your repository. Push your changes to add it, then turn read-only back on.`;
  }
  return jt`${settingsLink} no longer pulls automatically because some content isn't in your repository. Push your changes to add it, then turn automatic pulls back on.`;
}
