import { t } from "ttag";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { Center, TestOverviewRun } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { TestSuite, TestSuiteRun } from "metabase-types/api";

import { useTestLink } from "../hooks/use-test-link";
import { useTestOverviewRun } from "../hooks/use-test-overview-run";

import { SuiteMemberTable } from "./SuiteMemberTable";
import { RunSuiteButton, SuiteHeader } from "./components";
import type { SuiteMemberRow } from "./types";
import {
  useRouteTestSuite,
  useTestSuiteRunWithPolling,
} from "./use-route-test-suite";
import { getSuiteTestKey } from "./utils";

export function TestSuiteOverviewPage() {
  const { suite, isLoading, error } = useRouteTestSuite();
  const getLink = useTestLink();
  const lastRunId = suite?.last_run?.id;
  const overviewRun = useTestOverviewRun(
    suite?.last_run,
    suite !== undefined && lastRunId !== undefined
      ? getLink(Urls.dataStudioTestSuiteRun(suite.id, lastRunId))
      : undefined,
  );
  const { data: lastRun, error: lastRunError } = useTestSuiteRunWithPolling(
    suite !== undefined && lastRunId !== undefined
      ? { id: suite.id, runId: lastRunId }
      : skipToken,
  );
  usePageTitle(suite?.name ?? t`Test suite`);

  const pageError = error ?? lastRunError;
  if (suite === undefined || isLoading || pageError != null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={pageError} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="test-suite-overview">
      <SuiteHeader suite={suite} selectedTab="overview" />
      <TestOverviewRun
        lastRun={overviewRun}
        title={t`Run this suite`}
        description={t`Runs each test in the suite that you can run, in order, on its own test data. Tests you can't run, and tests that no longer exist, are skipped and count as not passed. Action test runs are rolled back, but SQL that a rollback can't undo can still change real data.`}
        neverRunMessage={t`This suite hasn't been run before.`}
        runAction={{
          button: (
            <RunSuiteButton suite={suite} triggeredFrom="suite_overview" />
          ),
        }}
      />
      <TitleSection
        label={t`Tests`}
        description={
          suite.description ?? t`The tests this suite runs, in order.`
        }
      >
        <SuiteMemberTable
          rows={getSuiteMemberRows(suite, lastRun)}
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
  return suite.members.map((member) => {
    const key = getSuiteTestKey(member.test_type, member.test_entity_id);
    return {
      id: key,
      testType: member.test_type,
      testEntityId: member.test_entity_id,
      member,
      outcome: outcomes.get(key),
    };
  });
}
