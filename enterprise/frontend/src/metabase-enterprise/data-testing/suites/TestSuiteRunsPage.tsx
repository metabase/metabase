import { t } from "ttag";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useLocation, useNavigate } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import { Center, Group, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import { useListTestSuiteRunsQuery } from "metabase-enterprise/api";
import type { TestSuiteRun } from "metabase-types/api";

import { DataTestRunTable } from "../components/DataTestRuns/DataTestRunTable";
import { getParsedParams } from "../components/DataTestRuns/utils";
import { PAGE_SIZE } from "../constants";

import { RunSuiteButton, SuiteHeader } from "./components";
import { useRouteTestSuite } from "./use-route-test-suite";
import { formatPassedCount, isRunInProgress } from "./utils";

const EMPTY_RUNS: TestSuiteRun[] = [];

export function TestSuiteRunsPage() {
  const { suite, isLoading, error } = useRouteTestSuite();
  const navigate = useNavigate();
  const { page = 0 } = getParsedParams(useLocation());
  const runsRequest =
    suite !== undefined
      ? { id: suite.id, offset: page * PAGE_SIZE, limit: PAGE_SIZE }
      : skipToken;
  const { currentData: cachedRuns } = useListTestSuiteRunsQuery(runsRequest);
  const {
    currentData: data,
    isFetching: isLoadingRuns,
    error: runsError,
  } = useListTestSuiteRunsQuery(runsRequest, {
    pollingInterval: cachedRuns?.data.some(isRunInProgress)
      ? POLLING_INTERVAL
      : undefined,
  });
  usePageTitle(suite?.name ?? t`Test suite`);

  if (suite === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  const runs = data?.data ?? EMPTY_RUNS;

  return (
    <PageContainer data-testid="test-suite-runs">
      <SuiteHeader suite={suite} selectedTab="runs" />
      <Stack flex={1} mih={0} gap="lg">
        <Group justify="end">
          <RunSuiteButton suite={suite} triggeredFrom="suite_runs" />
        </Group>
        {data === undefined || runsError != null ? (
          <LoadingAndErrorWrapper loading={isLoadingRuns} error={runsError} />
        ) : (
          <DataTestRunTable
            runs={runs}
            total={data.total}
            page={page}
            onPageChange={(nextPage) =>
              navigate(
                Urls.dataStudioTestSuiteRuns(suite.id, { page: nextPage }),
                {
                  replace: true,
                },
              )
            }
            hasFilters={false}
            ariaLabel={t`Suite runs`}
            getRunUrl={(runId) => Urls.dataStudioTestSuiteRun(suite.id, runId)}
            extraColumns={[
              {
                id: "tests-passed",
                header: t`Tests passed`,
                width: 140,
                accessorFn: (run) =>
                  formatPassedCount(run.members) ?? EMPTY_CELL_PLACEHOLDER,
              },
            ]}
          />
        )}
      </Stack>
    </PageContainer>
  );
}
