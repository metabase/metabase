import { jt, t } from "ttag";

import { Banner } from "metabase/common/components/Banner";
import { Link } from "metabase/common/components/Link";
import {
  getCanPush,
  getIsDefaultWorktree,
  getIsSyncUiVisible,
} from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { useSetting, useUserSetting } from "metabase/settings";
import { Anchor, Text } from "metabase/ui";
import * as Urls from "metabase/urls";

export function MigrationBanner() {
  const isSyncUiVisible = useSelector(getIsSyncUiVisible);
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);
  const canPush = useSelector(getCanPush);
  const isTypeChanged = useSetting("git-sync-original-type") != null;
  const isAutoImportChanged =
    useSetting("git-sync-original-auto-import") != null;
  const [isDismissed, setIsDismissed] = useUserSetting(
    "dismissed-git-sync-migration-banner",
    { shouldDebounce: false },
  );

  if (
    !isSyncUiVisible ||
    !isDefaultWorktree ||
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
          {canPush
            ? t`Push your changes to add it.`
            : t`Turn off main branch protection to push it.`}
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
