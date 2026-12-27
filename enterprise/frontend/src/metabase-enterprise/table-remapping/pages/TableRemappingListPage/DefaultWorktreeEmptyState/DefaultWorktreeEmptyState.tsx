import { t } from "ttag";

import { EntityEmptyState } from "metabase/common/components/EntityEmptyState";
import { getIsSyncUiVisible } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import * as Urls from "metabase/urls";

/** What the default worktree shows, because tables can only be remapped in the others. */
export function DefaultWorktreeEmptyState() {
  const hasWorktrees = useSelector(getIsSyncUiVisible);

  return (
    <EntityEmptyState
      icon="table2"
      title={t`Tables can only be remapped in a worktree`}
      description={t`Check out a worktree to use one table in place of another there. The main branch always uses the original tables.`}
      actionLabel={hasWorktrees ? t`Go to worktrees` : undefined}
      actionUrl={Urls.dataStudioWorktrees()}
    />
  );
}
