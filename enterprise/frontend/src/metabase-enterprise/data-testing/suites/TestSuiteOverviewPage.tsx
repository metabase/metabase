import { t } from "ttag";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { TestSuite, TestSuiteRun } from "metabase-types/api";

import { DataTestRunSection } from "../components/DataTestOverview/DataTestRunSection";

import { SuiteMenu } from "./SuiteEditActions";
import { type SuiteMemberRow, SuiteMemberTable } from "./SuiteMemberTable";
import { RunSuiteButton, SuiteHeader } from "./components";
import {
  useRouteTestSuite,
  useTestSuiteRunWithPolling,
} from "./use-route-test-suite";
import { getSuiteTestKey, useSuiteTestCatalog } from "./use-suite-test-catalog";

export function TestSuiteOverviewPage() {
  const { suite, isLoading, error } = useRouteTestSuite();
  const catalog = useSuiteTestCatalog();
  const lastRunId = suite?.last_run?.id;
  const {
    data: lastRun,
    isLoading: isLoadingLastRun,
    error: lastRunError,
  } = useTestSuiteRunWithPolling(
    suite !== undefined && lastRunId !== undefined
      ? { id: suite.id, runId: lastRunId }
      : skipToken,
  );
  usePageTitle(suite?.name ?? t`Test suite`);

  const isPageLoading = isLoading || catalog.isLoading || isLoadingLastRun;
  const pageError = error ?? catalog.error ?? lastRunError;
  if (suite === undefined || isPageLoading || pageError != null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isPageLoading} error={pageError} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="test-suite-overview">
      <SuiteHeader
        suite={suite}
        selectedTab="overview"
        menu={<SuiteMenu suite={suite} />}
      />
      <DataTestRunSection
        lastRun={suite.last_run}
        label={t`Run this suite`}
        description={t`Runs each test in the suite, in order, on its own test data. Action tests are rolled back, but SQL that a rollback can't undo can still change real data.`}
        neverRunMessage={t`This suite hasn't been run before.`}
        runsUrl={Urls.dataStudioTestSuiteRuns(suite.id)}
        runButton={
          <RunSuiteButton suite={suite} triggeredFrom="suite_overview" />
        }
      />
      <TitleSection
        label={t`Tests`}
        description={
          suite.description ?? t`The tests this suite runs, in order.`
        }
      >
        <SuiteMemberTable
          rows={getSuiteMemberRows(suite, lastRun)}
          catalog={catalog}
          resultLabel={t`Last result`}
          emptyMessage={t`This suite has no tests`}
        />
      </TitleSection>
    </PageContainer>
  );
}

function getSuiteMemberRows(
  suite: TestSuite,
  lastRun: TestSuiteRun | undefined,
): SuiteMemberRow[] {
  const outcomes = new Map(
    (lastRun?.members ?? []).map((outcome) => [
      getSuiteTestKey(outcome.test_type, outcome.test_entity_id),
      outcome,
    ]),
  );
  return suite.members.map((member) => ({
    id: getSuiteTestKey(member.test_type, member.test_entity_id),
    testType: member.test_type,
    testEntityId: member.test_entity_id,
    name: member.name,
    memberStatus: member.status,
    outcome: outcomes.get(
      getSuiteTestKey(member.test_type, member.test_entity_id),
    ),
  }));
}
