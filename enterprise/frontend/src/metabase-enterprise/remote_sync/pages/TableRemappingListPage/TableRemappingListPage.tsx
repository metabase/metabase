import { useState } from "react";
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
import { useListTableRemappingsQuery } from "metabase-enterprise/api";
import type { RemoteSyncTableRemappingId } from "metabase-types/api";

import { canAccessTableRemappings } from "../../selectors";

import { DeleteTableRemappingModal } from "./DeleteTableRemappingModal";
import { TableRemappingTable } from "./TableRemappingTable";

export function TableRemappingListPage() {
  const canAccess = useSelector(canAccessTableRemappings);
  usePageTitle(t`Table remapping`);

  return canAccess ? <TableRemappingList /> : <NotFound />;
}

function TableRemappingList() {
  const [searchQuery, setSearchQuery] = useState("");
  const [remappingIdToDelete, setRemappingIdToDelete] =
    useState<RemoteSyncTableRemappingId | null>(null);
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
  const remappingToDelete = remappings.find(
    (remapping) => remapping.id === remappingIdToDelete,
  );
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
          aria-label={t`Search`}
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
          ) : remappings.length > 0 ? (
            <TableRemappingTable
              remappings={remappings}
              databases={databases}
              searchQuery={searchQuery}
              onDelete={setRemappingIdToDelete}
            />
          ) : (
            <TableRemappingEmptyState />
          )}
        </Card>
      </Stack>
      {remappingToDelete != null && (
        <DeleteTableRemappingModal
          remapping={remappingToDelete}
          onClose={() => setRemappingIdToDelete(null)}
        />
      )}
    </PageContainer>
  );
}

function TableRemappingEmptyState() {
  return (
    <EntityEmptyState
      icon="table2"
      title={t`No table remappings yet`}
      description={t`When you run a transform in a worktree, it writes to a replacement for its target table, and queries in the worktree read the replacement. The database of the transform must have table remapping turned on in its settings.`}
    />
  );
}
