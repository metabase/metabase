import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useNavigate } from "metabase/router";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Card,
  Ellipsified,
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
    <PageContainer data-testid="test-fixture-list-page">
      <PaneHeader
        title={<PanelHeaderTitle>{t`Test fixtures`}</PanelHeaderTitle>}
        icon="table2"
        breadcrumbs={
          <DataStudioBreadcrumbs>{t`Test fixtures`}</DataStudioBreadcrumbs>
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
      <TextInput
        placeholder={t`Search...`}
        aria-label={t`Search test fixtures`}
        leftSection={<Icon name="search" />}
        bdrs="sm"
        value={searchQuery}
        onChange={(event) => setSearchQuery(event.target.value)}
      />
      <Card withBorder p={0}>
        <TreeTable
          instance={treeTableInstance}
          emptyState={
            searchQuery ? (
              <ListEmptyState label={t`No test fixtures found`} />
            ) : (
              <ListEmptyState
                label={t`No test fixtures yet`}
                description={t`Create test fixtures with git integration.`}
              />
            )
          }
          ariaLabel={t`Test fixtures`}
          onRowClick={handleRowActivate}
        />
      </Card>
    </Stack>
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
