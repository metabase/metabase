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
import {
  Button,
  Card,
  Flex,
  Icon,
  Stack,
  TextInput,
  TreeTableSkeleton,
} from "metabase/ui";
import { useListTableRemappingsQuery } from "metabase-enterprise/api";
import type { TableRemapping } from "metabase-types/api";

import {
  canAccessTableRemappings,
  canCreateTableRemappings,
} from "../../selectors";

import { DefaultWorktreeEmptyState } from "./DefaultWorktreeEmptyState";
import { DeleteTableRemappingModal } from "./DeleteTableRemappingModal";
import { NewTableRemappingModal } from "./NewTableRemappingModal";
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
  const [isNewModalOpened, setIsNewModalOpened] = useState(false);
  const [remappingToDelete, setRemappingToDelete] =
    useState<TableRemapping | null>(null);
  const canCreate = useSelector(canCreateTableRemappings);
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

  const openNewModal = () => setIsNewModalOpened(true);

  if (error != null) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  return (
    <PageContainer data-testid="table-remapping-list" gap={0}>
      <TransformsHeader />
      <Stack style={{ overflow: "hidden" }}>
        <Flex gap="sm">
          <TextInput
            placeholder={t`Search...`}
            leftSection={<Icon name="search" />}
            bdrs="sm"
            flex={1}
            value={searchQuery}
            onChange={(event) => setSearchQuery(event.target.value)}
          />
          {canCreate && (
            <Button
              leftSection={<Icon name="add" />}
              disabled={isLoading}
              onClick={openNewModal}
            >{t`New`}</Button>
          )}
        </Flex>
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
              actionLabel={canCreate ? t`New remapping` : undefined}
              onActionClick={openNewModal}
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
      {isNewModalOpened && (
        <NewTableRemappingModal
          databases={databases}
          onClose={() => setIsNewModalOpened(false)}
        />
      )}
      {remappingToDelete != null && (
        <DeleteTableRemappingModal
          remapping={remappingToDelete}
          onClose={() => setRemappingToDelete(null)}
        />
      )}
    </PageContainer>
  );
}
