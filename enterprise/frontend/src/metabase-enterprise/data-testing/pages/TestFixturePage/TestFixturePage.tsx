import { useMemo } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useNumberFormatter } from "metabase/common/hooks/use-number-formatter";
import { formatRowCount } from "metabase/common/utils/format-row-count";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useParams } from "metabase/router";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Card,
  Center,
  Code,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { useGetTestFixtureQuery } from "metabase-enterprise/api";
import type { DataTestColumn, TestFixture } from "metabase-types/api";

import { DataTestDataCard } from "../../components/DataTestDataCard";
import { DataTestSection } from "../../components/DataTestSection";

type TestFixtureRouteParams = {
  fixtureId: string;
};

export function TestFixturePage() {
  const params = useParams<TestFixtureRouteParams>();
  const fixtureId = Urls.extractEntityId(params.fixtureId);
  const {
    data: fixture,
    isLoading,
    error,
  } = useGetTestFixtureQuery(fixtureId ?? skipToken);
  usePageTitle(fixture?.name ?? t`Test fixtures`);

  if (fixture === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={isLoading}
          error={fixtureId === undefined ? t`Not found.` : error}
        />
      </Center>
    );
  }

  return <TestFixtureView fixture={fixture} />;
}

type TestFixtureViewProps = {
  fixture: TestFixture;
};

function TestFixtureView({ fixture }: TestFixtureViewProps) {
  const formatNumber = useNumberFormatter();

  return (
    <PageContainer data-testid="test-fixture-page">
      <PaneHeader
        title={<PanelHeaderTitle>{fixture.name}</PanelHeaderTitle>}
        icon="table2"
        breadcrumbs={
          <DataStudioBreadcrumbs>
            <Link to={Urls.dataStudioTestFixtures()}>{t`Test fixtures`}</Link>
            {fixture.name}
          </DataStudioBreadcrumbs>
        }
      />
      <DataTestSection
        label={t`Columns`}
        description={t`A test that uses this fixture casts each cell to its column's type.`}
      >
        <TestFixtureColumnsCard columns={fixture.columns} />
      </DataTestSection>
      <DataTestSection
        label={t`Rows`}
        description={t`A test reads these rows in place of the table its input names.`}
      >
        <DataTestDataCard
          name={fixture.name}
          icon="table2"
          description={formatRowCount(fixture.rows.length, formatNumber)}
          data={{
            format: "rows",
            columns: fixture.columns,
            rows: fixture.rows,
          }}
        />
      </DataTestSection>
    </PageContainer>
  );
}

type TestFixtureColumnsCardProps = {
  columns: DataTestColumn[];
};

type ColumnEntry = DataTestColumn & {
  id: string;
};

function TestFixtureColumnsCard({ columns }: TestFixtureColumnsCardProps) {
  const entries = useMemo(
    () => columns.map((column) => ({ ...column, id: column.name })),
    [columns],
  );
  const tableColumns = useMemo(() => getColumnTableColumns(), []);
  const instance = useTreeTableInstance({
    data: entries,
    columns: tableColumns,
    getNodeId: (entry) => entry.id,
  });

  return (
    <Card withBorder p={0}>
      <TreeTable instance={instance} static ariaLabel={t`Columns`} />
    </Card>
  );
}

function getColumnTableColumns(): TreeTableColumnDef<ColumnEntry>[] {
  return [
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 160,
    },
    {
      id: "cast_type",
      accessorKey: "cast_type",
      header: t`Type`,
      minWidth: 160,
      cell: ({ row }) => <Code>{row.original.cast_type}</Code>,
    },
  ];
}
