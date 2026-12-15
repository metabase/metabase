import { useMemo } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { EntityIdCopyButton } from "metabase/common/components/EntityIdFooter";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useParams } from "metabase/router";
import { Center, Group, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useGetTestFixtureQuery } from "metabase-enterprise/api";
import type { TestFixture } from "metabase-types/api";

import { TestFixtureExportMenu } from "../../components/TestFixtureExportMenu";
import { TestFixtureGrid } from "../../components/TestFixtureGrid";
import { TestFixtureTabs } from "../../components/TestFixtureTabs";
import { TestFixtureTestList } from "../../components/TestFixtureTestList";
import { getFixtureDraft } from "../../test-fixtures";

type TestFixtureRouteParams = {
  fixtureId: string;
};

type TestFixtureTab = "rows" | "tests";

export function TestFixturePage() {
  return <TestFixtureRoutePage tab="rows" />;
}

export function TestFixtureTestsPage() {
  return <TestFixtureRoutePage tab="tests" />;
}

type TestFixtureRoutePageProps = {
  tab: TestFixtureTab;
};

function TestFixtureRoutePage({ tab }: TestFixtureRoutePageProps) {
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

  return <TestFixtureView fixture={fixture} tab={tab} />;
}

type TestFixtureViewProps = {
  fixture: TestFixture;
  tab: TestFixtureTab;
};

function TestFixtureView({ fixture, tab }: TestFixtureViewProps) {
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
        actions={
          <Group
            h="var(--mantine-h3-line-height)"
            gap="lg"
            align="center"
            wrap="nowrap"
          >
            <TestFixtureEntityId entityId={fixture.entity_id} />
            {tab === "rows" && <TestFixtureExportMenu fixture={fixture} />}
          </Group>
        }
        tabs={<TestFixtureTabs fixtureId={fixture.id} />}
      />
      {tab === "rows" ? (
        <TestFixtureRows fixture={fixture} />
      ) : (
        <TestFixtureTestList fixtureId={fixture.id} />
      )}
    </PageContainer>
  );
}

type TestFixtureEntityIdProps = {
  entityId: TestFixture["entity_id"];
};

function TestFixtureEntityId({ entityId }: TestFixtureEntityIdProps) {
  return (
    <Group gap="sm" align="center" wrap="nowrap">
      <Text size="sm" lh="1rem" c="text-secondary">{t`Entity ID`}</Text>
      <EntityIdCopyButton entityId={entityId} />
    </Group>
  );
}

type TestFixtureRowsProps = {
  fixture: TestFixture;
};

function TestFixtureRows({ fixture }: TestFixtureRowsProps) {
  const { columns, rows } = useMemo(() => getFixtureDraft(fixture), [fixture]);
  return <TestFixtureGrid columns={columns} rows={rows} />;
}
