import { useState } from "react";
import { t } from "ttag";

import { EntityEmptyState } from "metabase/common/components/EntityEmptyState";
import { NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { TransformsHeader } from "metabase/transforms/components/TransformsHeader";
import { Card, Icon, Stack, TextInput, TreeTableSkeleton } from "metabase/ui";
import { useListTableRemappingsQuery } from "metabase-enterprise/api";

import { canAccessTableRemappings } from "../../selectors";

import { TableRemappingTable } from "./TableRemappingTable";

export function TableRemappingListPage() {
  const canAccess = useSelector(canAccessTableRemappings);
  usePageTitle(t`Worktree tables`);

  return canAccess ? <TableRemappingList /> : <NotFound />;
}

function TableRemappingList() {
  const [searchQuery, setSearchQuery] = useState("");
  const {
    data: remappings = [],
    isLoading,
    error,
  } = useListTableRemappingsQuery();
  const hasRemappings = !isLoading && remappings.length > 0;
  const isEmpty = !isLoading && remappings.length === 0;

  if (error != null) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  return (
    <PageContainer data-testid="table-remapping-list" gap={0}>
      <TransformsHeader />
      <Stack style={{ overflow: "hidden" }}>
        <TableRemappingSearchInput
          value={searchQuery}
          onChange={setSearchQuery}
        />
        <Card withBorder p={0}>
          {isLoading && (
            <TreeTableSkeleton columnWidths={[0.15, 0.25, 0.25, 0.2, 0.15]} />
          )}
          {hasRemappings && (
            <TableRemappingTable
              remappings={remappings}
              searchQuery={searchQuery}
            />
          )}
          {isEmpty && <TableRemappingEmptyState />}
        </Card>
      </Stack>
    </PageContainer>
  );
}

type TableRemappingSearchInputProps = {
  value: string;
  onChange: (value: string) => void;
};

function TableRemappingSearchInput({
  value,
  onChange,
}: TableRemappingSearchInputProps) {
  return (
    <TextInput
      placeholder={t`Search...`}
      aria-label={t`Search`}
      leftSection={<Icon name="search" />}
      bdrs="sm"
      value={value}
      onChange={(event) => onChange(event.target.value)}
    />
  );
}

function TableRemappingEmptyState() {
  return (
    <EntityEmptyState
      icon="table2"
      title={t`No worktree tables yet`}
      description={t`When you run a transform in a worktree, it writes to a replacement for its target table, and queries in the worktree read the replacement. To allow this, turn on "Run transforms in worktrees" on the page of the database in the admin settings.`}
    />
  );
}
