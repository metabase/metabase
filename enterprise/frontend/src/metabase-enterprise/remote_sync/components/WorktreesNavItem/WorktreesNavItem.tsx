import { t } from "ttag";

import { getIsSyncUiVisible } from "metabase/common/remote-sync/selectors";
import { AreaLayoutTab } from "metabase/nav/components/AreaLayoutTab";
import type { RemoteSyncWorktreesNavItemProps } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import * as Urls from "metabase/urls";

export function WorktreesNavItem({
  isNavbarOpened,
  isSelected,
}: RemoteSyncWorktreesNavItemProps) {
  const isVisible = useSelector(getIsSyncUiVisible);

  if (!isVisible) {
    return null;
  }

  return (
    <AreaLayoutTab
      label={t`Worktrees`}
      icon="git_branch"
      to={Urls.dataStudioWorktrees()}
      isSelected={isSelected}
      showLabel={isNavbarOpened}
    />
  );
}
