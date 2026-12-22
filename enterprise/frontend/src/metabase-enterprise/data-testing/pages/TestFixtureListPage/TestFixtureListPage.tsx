import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import { ForwardRefLink } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Button,
  Card,
  Ellipsified,
  Flex,
  Icon,
  Stack,
  TextInput,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { useListTestFixturesQuery } from "metabase-enterprise/api";
import type { TestFixture } from "metabase-types/api";

export function TestFixtureListPage() {
  usePageTitle(t`Test fixtures`);
  const { data: fixtures, isLoading, error } = useListTestFixturesQuery();

  return (
    <PageContainer gap={0} data-testid="test-fixture-list-page">
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs role="heading">{t`Test fixtures`}</DataStudioBreadcrumbs>
        }
      />
      {fixtures !== undefined ? (
        <TestFixtureTable fixtures={fixtures} />
      ) : (
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      )}
    </PageContainer>
  );
}

type TestFixtureTableProps = {
  fixtures: TestFixture[];
};

function TestFixtureTable({ fixtures }: TestFixtureTableProps) {
  const navigate = useNavigate();
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const [searchQuery, setSearchQuery] = useState("");
  const columns = useMemo(() => getColumns(), []);

  const handleRowActivate = useCallback(
    (row: Row<TestFixture>) => {
      navigate(Urls.dataStudioTestFixture(row.original.id));
    },
    [navigate],
  );

  const treeTableInstance = useTreeTableInstance({
    data: fixtures,
    columns,
    getNodeId: (fixture) => String(fixture.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    onRowActivate: handleRowActivate,
  });

  return (
    <Stack>
      <Flex gap="lg">
        <TextInput
          placeholder={t`Search...`}
          aria-label={t`Search test fixtures`}
          leftSection={<Icon name="search" />}
          bdrs="sm"
          flex="1"
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
        />
        {!isRemoteSyncReadOnly && (
          <Button
            component={ForwardRefLink}
            to={Urls.newDataStudioTestFixture()}
            leftSection={<Icon name="add" />}
          >{t`New`}</Button>
        )}
      </Flex>
      <Card withBorder p={0}>
        <TreeTable
          instance={treeTableInstance}
          emptyState={
            <TestFixtureListEmptyState
              hasSearchQuery={searchQuery !== ""}
              isRemoteSyncReadOnly={isRemoteSyncReadOnly}
            />
          }
          ariaLabel={t`Test fixtures`}
          onRowClick={handleRowActivate}
        />
      </Card>
    </Stack>
  );
}

type TestFixtureListEmptyStateProps = {
  hasSearchQuery: boolean;
  isRemoteSyncReadOnly: boolean;
};

function TestFixtureListEmptyState({
  hasSearchQuery,
  isRemoteSyncReadOnly,
}: TestFixtureListEmptyStateProps) {
  if (hasSearchQuery) {
    return <ListEmptyState label={t`No test fixtures found`} />;
  }
  const description = isRemoteSyncReadOnly
    ? t`Create test fixtures with git integration.`
    : t`Create a test fixture with New, or with git integration.`;
  return (
    <ListEmptyState label={t`No test fixtures yet`} description={description} />
  );
}

function getColumns(): TreeTableColumnDef<TestFixture>[] {
  return [
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 160,
      cell: ({ row }) => (
        <Ellipsified>
          <Icon name="table2" c="core-brand" mr="sm" />
          {row.original.name}
        </Ellipsified>
      ),
    },
    {
      id: "columns",
      accessorFn: (fixture) => fixture.columns.length,
      header: t`Columns`,
      width: 120,
    },
    {
      id: "rows",
      accessorFn: (fixture) => fixture.rows.length,
      header: t`Rows`,
      width: 120,
    },
    {
      id: "updated_at",
      accessorKey: "updated_at",
      header: t`Last edited`,
      minWidth: 140,
      cell: ({ row }) => (
        <Ellipsified>
          <DateTime value={row.original.updated_at} />
        </Ellipsified>
      ),
    },
  ];
}
