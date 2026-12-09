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
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useGetTestFixtureQuery } from "metabase-enterprise/api";
import type { TestFixture } from "metabase-types/api";

import { TestFixtureExportMenu } from "../../components/TestFixtureExportMenu";
import { TestFixtureGrid } from "../../components/TestFixtureGrid";
import { getFixtureDraft } from "../../test-fixtures";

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
  const { columns, rows } = useMemo(() => getFixtureDraft(fixture), [fixture]);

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
        actions={<TestFixtureExportMenu fixture={fixture} />}
      />
      <TestFixtureGrid columns={columns} rows={rows} />
    </PageContainer>
  );
}
