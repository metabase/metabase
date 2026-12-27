import { useState } from "react";
import { t } from "ttag";

import { useListDatabasesQuery } from "metabase/api";
import { EntityEmptyState } from "metabase/common/components/EntityEmptyState";
import { NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { getIsDefaultWorktree } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { TransformsHeader } from "metabase/transforms/components/TransformsHeader";
import { Card, Icon, Stack, TextInput, TreeTableSkeleton } from "metabase/ui";
import { useListTableRemappingsQuery } from "metabase-enterprise/api";
import type { TableRemapping } from "metabase-types/api";

import { canAccessTableRemappings } from "../../selectors";

import { DefaultWorktreeEmptyState } from "./DefaultWorktreeEmptyState";
import { DeleteTableRemappingModal } from "./DeleteTableRemappingModal";
import { TableRemappingTable } from "./TableRemappingTable";

export function TableRemappingListPage() {
  const canAccess = useSelector(canAccessTableRemappings);

  const isDefaultWorktree = useSelector(getIsDefaultWorktree);

  if (!canAccess) {
    return <NotFound />;
  }

  return isDefaultWorktree ? <DefaultWorktreePage /> : <TableRemappingList />;
}

function DefaultWorktreePage() {
  return (
    <PageContainer data-testid="table-remapping-list" gap={0}>
      <TransformsHeader />
      <Card withBorder p={0}>
        <DefaultWorktreeEmptyState />
      </Card>
    </PageContainer>
  );
}

function TableRemappingList() {
  const [searchQuery, setSearchQuery] = useState("");
  const [remappingToDelete, setRemappingToDelete] =
    useState<TableRemapping | null>(null);
  const {
    data: remappings = [],
    isLoading: isLoadingRemappings,
    error: remappingsError,
  } = useListTableRemappingsQuery();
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
    <PageContainer data-testid="table-remapping-list" gap={0}>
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
          ) : remappings.length === 0 ? (
            <EntityEmptyState
              icon="table2"
              title={t`No table remappings yet`}
              description={t`Use one table in place of another`}
            />
          ) : (
            <TableRemappingTable
              remappings={remappings}
              databases={databases}
              searchQuery={searchQuery}
              onDelete={setRemappingToDelete}
            />
          )}
        </Card>
      </Stack>
      {remappingToDelete != null && (
        <DeleteTableRemappingModal
          remapping={remappingToDelete}
          onClose={() => setRemappingToDelete(null)}
        />
      )}
    </PageContainer>
  );
}
