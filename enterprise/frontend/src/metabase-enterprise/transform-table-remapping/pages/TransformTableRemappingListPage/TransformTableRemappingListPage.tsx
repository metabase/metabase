import { type ComponentProps, useState } from "react";
import { t } from "ttag";

import { useListDatabasesQuery } from "metabase/api";
import { EntityEmptyState } from "metabase/common/components/EntityEmptyState";
import { NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { TransformsHeader } from "metabase/transforms/components/TransformsHeader";
import { Card, Icon, Stack, TextInput, TreeTableSkeleton } from "metabase/ui";
import { useListTransformTableRemappingsQuery } from "metabase-enterprise/api";
import type { TransformTableRemapping } from "metabase-types/api";

import { canAccessTransformTableRemappings } from "../../selectors";

import { DeleteTransformTableRemappingModal } from "./DeleteTransformTableRemappingModal";
import { TransformTableRemappingTable } from "./TransformTableRemappingTable";

export function TransformTableRemappingListPage() {
  const canAccess = useSelector(canAccessTransformTableRemappings);
  usePageTitle(t`Table remapping`);

  return canAccess ? <TransformTableRemappingList /> : <NotFound />;
}

function TransformTableRemappingList() {
  const [searchQuery, setSearchQuery] = useState("");
  const [remappingToDelete, setRemappingToDelete] =
    useState<TransformTableRemapping | null>(null);
  const {
    data: remappings = [],
    isLoading: isLoadingRemappings,
    error: remappingsError,
  } = useListTransformTableRemappingsQuery();
  const {
    data: { data: databases } = { data: [] },
    isLoading: isLoadingDatabases,
    error: databasesError,
  } = useListDatabasesQuery();
  const isLoading = isLoadingRemappings || isLoadingDatabases;
  const error = remappingsError ?? databasesError;

  if (error != null) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  return (
    <PageContainer data-testid="transform-table-remapping-list" gap={0}>
      <TransformsHeader />
      <Stack style={{ overflow: "hidden" }}>
        <TextInput
          placeholder={t`Search...`}
          leftSection={<Icon name="search" />}
          bdrs="sm"
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
        />
        <Card withBorder p={0}>
          {isLoading ? (
            <TreeTableSkeleton
              columnWidths={[0.15, 0.25, 0.25, 0.15, 0.15, 0.05]}
            />
          ) : (
            <TransformTableRemappingListContent
              remappings={remappings}
              databases={databases}
              searchQuery={searchQuery}
              onDelete={setRemappingToDelete}
            />
          )}
        </Card>
      </Stack>
      {remappingToDelete != null && (
        <DeleteTransformTableRemappingModal
          remapping={remappingToDelete}
          onClose={() => setRemappingToDelete(null)}
        />
      )}
    </PageContainer>
  );
}

function TransformTableRemappingListContent(
  props: ComponentProps<typeof TransformTableRemappingTable>,
) {
  if (props.remappings.length > 0) {
    return <TransformTableRemappingTable {...props} />;
  }

  return (
    <EntityEmptyState
      icon="table2"
      title={t`No table remappings yet`}
      description={t`When you run a transform in a worktree, it writes to a replacement for its target table, and queries in the worktree read the replacement. This page shows the remappings of the worktree that you are in. In its settings, the database of the transform must have table remapping turned on, and a schema for replacement tables.`}
    />
  );
}
