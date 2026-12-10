import { t } from "ttag";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useParams } from "metabase/router";
import { Box, Card, Center, Flex, Stack, Text, Title } from "metabase/ui";
import type { TestSuite, TestSuiteRun } from "metabase-types/api";

import { DataTestRunInfo } from "../components/DataTestRunInfo";

import { type SuiteMemberRow, SuiteMemberTable } from "./SuiteMemberTable";
import { SuiteHeader } from "./components";
import {
  parseRouteId,
  useRouteTestSuite,
  useTestSuiteRunWithPolling,
} from "./use-route-test-suite";
import { getSuiteTestKey, useSuiteTestCatalog } from "./use-suite-test-catalog";

export function TestSuiteRunPage() {
  const runId = parseRouteId(useParams<{ runId: string }>().runId);
  const { suite, isLoading, error } = useRouteTestSuite();
  const catalog = useSuiteTestCatalog();
  const {
    data: run,
    isLoading: isLoadingRun,
    error: runError,
  } = useTestSuiteRunWithPolling(
    suite !== undefined && runId !== undefined
      ? { id: suite.id, runId }
      : skipToken,
  );
  usePageTitle(suite?.name ?? t`Test suite`);

  const isPageLoading = isLoading || isLoadingRun || catalog.isLoading;
  const pageError =
    error ??
    runError ??
    catalog.error ??
    (runId === undefined ? t`Not found.` : undefined);
  if (
    suite === undefined ||
    run === undefined ||
    isPageLoading ||
    pageError != null
  ) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isPageLoading} error={pageError} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="test-suite-run">
      <SuiteHeader suite={suite} selectedTab="runs" run={run} />
      <Flex gap="xl" align="start" wrap="wrap">
        <Stack
          component="section"
          aria-label={t`Tests`}
          flex="1 1 30rem"
          miw={0}
          gap="lg"
        >
          <Title order={4}>{t`Tests`}</Title>
          {run.members != null ? (
            <Card withBorder p={0} shadow="none">
              <SuiteMemberTable
                rows={getRunMemberRows(run, suite)}
                catalog={catalog}
                resultLabel={t`Result`}
                emptyMessage={t`This run had no tests`}
              />
            </Card>
          ) : (
            <Text c="text-secondary">{getMissingMembersMessage(run)}</Text>
          )}
        </Stack>
        <Box flex="0 1 20rem">
          <DataTestRunInfo run={run} />
        </Box>
      </Flex>
    </PageContainer>
  );
}

function getRunMemberRows(
  run: TestSuiteRun,
  suite: TestSuite,
): SuiteMemberRow[] {
  const suiteMembers = new Map(
    suite.members.map((member) => [
      getSuiteTestKey(member.test_type, member.test_entity_id),
      member,
    ]),
  );
  return (run.members ?? []).map((outcome) => {
    const key = getSuiteTestKey(outcome.test_type, outcome.test_entity_id);
    const suiteMember = suiteMembers.get(key);
    return {
      id: key,
      testType: outcome.test_type,
      testEntityId: outcome.test_entity_id,
      name: suiteMember?.name,
      memberStatus: suiteMember?.status,
      outcome,
    };
  });
}

function getMissingMembersMessage(run: TestSuiteRun) {
  switch (run.status) {
    case "started":
      return t`This run is still in progress.`;
    case "timeout":
      return t`This run timed out before its tests finished, so it has no results.`;
    default:
      return t`This run ended with an error before it recorded its results.`;
  }
}
