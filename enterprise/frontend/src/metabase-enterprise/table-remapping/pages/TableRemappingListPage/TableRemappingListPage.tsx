import { t } from "ttag";

import { EntityEmptyState } from "metabase/common/components/EntityEmptyState";
import { NotFound } from "metabase/common/components/ErrorPages";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { getIsDefaultWorktree } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { TransformsHeader } from "metabase/transforms/components/TransformsHeader";
import { Card } from "metabase/ui";

import { canAccessTableRemappings } from "../../selectors";

import { DefaultWorktreeEmptyState } from "./DefaultWorktreeEmptyState";

export function TableRemappingListPage() {
  const canAccess = useSelector(canAccessTableRemappings);
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);

  if (!canAccess) {
    return <NotFound />;
  }

  return (
    <PageContainer data-testid="table-remapping-list" gap={0}>
      <TransformsHeader />
      <Card withBorder p={0}>
        {isDefaultWorktree ? (
          <DefaultWorktreeEmptyState />
        ) : (
          <EntityEmptyState
            icon="table2"
            title={t`No table remappings yet`}
            description={t`Use one table in place of another`}
          />
        )}
      </Card>
    </PageContainer>
  );
}
