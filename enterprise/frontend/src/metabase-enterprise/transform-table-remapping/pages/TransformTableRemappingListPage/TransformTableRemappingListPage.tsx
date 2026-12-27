import { t } from "ttag";

import { EntityEmptyState } from "metabase/common/components/EntityEmptyState";
import { NotFound } from "metabase/common/components/ErrorPages";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { TransformsHeader } from "metabase/transforms/components/TransformsHeader";
import { Card } from "metabase/ui";

import { canAccessTransformTableRemappings } from "../../selectors";

export function TransformTableRemappingListPage() {
  const canAccess = useSelector(canAccessTransformTableRemappings);
  usePageTitle(t`Table remapping`);

  if (!canAccess) {
    return <NotFound />;
  }

  return (
    <PageContainer data-testid="transform-table-remapping-list" gap={0}>
      <TransformsHeader />
      <Card withBorder p={0}>
        <EntityEmptyState
          icon="table2"
          title={t`No table remappings yet`}
          description={t`When you run a transform in a worktree, it writes to a replacement for its target table, and queries in the worktree read the replacement. The database of the transform must have table remapping turned on in its settings.`}
        />
      </Card>
    </PageContainer>
  );
}
