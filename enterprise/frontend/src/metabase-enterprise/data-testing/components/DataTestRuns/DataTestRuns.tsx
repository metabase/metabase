import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import { useLocation, useNavigate } from "metabase/router";
import { useSetting } from "metabase/settings";
import { TimezoneIndicator } from "metabase/transforms/components/TimezoneIndicator";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import { getRunDurationMs } from "metabase/transforms/utils";
import { type TestRunRow, TestRuns } from "metabase/ui";
import * as Urls from "metabase/urls";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import { formatDurationLong } from "metabase/utils/formatting";
import {
  dataTestRunApi,
  useListDataTestRunsQuery,
} from "metabase-enterprise/api";
import type {
  DataTestId,
  DataTestRunWithUser,
  DataTestType,
  ListDataTestRunsRequest,
} from "metabase-types/api";

import { PAGE_SIZE } from "../../constants";
import { useDataTestWithPolling } from "../../hooks/use-data-test-with-polling";
import { useTestLink } from "../../hooks/use-test-link";
import { getDataTestTypeDefinition } from "../../test-types";
import {
  formatDataTestRunStatus,
  formatDataTestRunTime,
  getRunDataTestCacheKey,
  isFailedDataTestRunStatus,
} from "../../utils";
import { DataTestRunButton } from "../DataTestRunButton";

import { getRunFilters } from "./filters";
import { getParsedParams } from "./utils";

type DataTestRunsProps<K extends DataTestType> = {
  testType: K;
  testId: DataTestId;
};

export function DataTestRuns<K extends DataTestType>({
  testType,
  testId,
}: DataTestRunsProps<K>) {
  const definition = getDataTestTypeDefinition(testType);
  const {
    test,
    readOnly,
    isLoading,
    error: testError,
  } = useDataTestWithPolling(definition, testId);
  const { getTestUrl, getTestRunsUrl } = definition.useTestUrls();
  const [, { isLoading: isRunning }] = definition.useRunTestMutation({
    fixedCacheKey: getRunDataTestCacheKey(testType, testId),
  });
  const systemTimezone = useSetting("system-timezone");
  const getLink = useTestLink();
  const location = useLocation();
  const navigate = useNavigate();
  const params = getParsedParams(location);
  const { page = 0 } = params;
  const {
    currentData: data,
    isFetching,
    error,
  } = useRunHistory(
    {
      "test-type": testType,
      "test-id": testId,
      offset: page * PAGE_SIZE,
      limit: PAGE_SIZE,
      statuses: params.statuses,
      "start-time": params.startTime,
      "end-time": params.endTime,
    },
    isRunning,
  );

  if (test === undefined || isLoading || testError != null) {
    return <LoadingAndErrorWrapper loading={isLoading} error={testError} />;
  }

  const hasFilters =
    params.statuses != null ||
    params.startTime != null ||
    params.endTime != null;
  const runs = data?.data ?? [];
  const setParams = (params: Urls.DataTestRunListParams) =>
    navigate(getTestRunsUrl(test, params), { replace: true });
  const testUrl = getTestUrl(test);
  const rows = runs.map((run) =>
    getRunRow(run, systemTimezone, getLink(Urls.dataTestRun(testUrl, run.id))),
  );

  return (
    <TestRuns
      rows={rows}
      labels={{
        startedAt: t`Started at`,
        endedAt: t`Ended at`,
        duration: t`Duration`,
        status: t`Status`,
        runBy: t`Run by`,
        table: t`Test runs`,
        empty: hasFilters ? t`No runs found` : t`No runs yet`,
        addFilter: t`Add filter`,
        updateFilter: t`Update filter`,
        clearFilter: t`Clear filter`,
      }}
      timezone={<TimezoneIndicator />}
      filters={getRunFilters(params, setParams)}
      runAction={{
        button: (
          <DataTestRunButton
            testType={testType}
            test={test}
            readOnly={readOnly}
            triggeredFrom="test_runs"
          />
        ),
      }}
      pending={
        data == null || error != null ? (
          <LoadingAndErrorWrapper loading={isFetching} error={error} />
        ) : undefined
      }
      pagination={
        data && data.total > PAGE_SIZE ? (
          <PaginationControls
            page={page}
            pageSize={PAGE_SIZE}
            itemsLength={runs.length}
            total={data.total}
            showTotal
            onPreviousPage={() => setParams({ ...params, page: page - 1 })}
            onNextPage={() => setParams({ ...params, page: page + 1 })}
          />
        ) : undefined
      }
    />
  );
}

function useRunHistory(request: ListDataTestRunsRequest, isRunning: boolean) {
  const { currentData } =
    dataTestRunApi.endpoints.listDataTestRuns.useQueryState(request);
  const shouldPoll =
    isRunning || currentData?.data.some((run) => run.status === "started");
  return useListDataTestRunsQuery(request, {
    pollingInterval: shouldPoll ? POLLING_INTERVAL : undefined,
  });
}

function getRunRow(
  run: DataTestRunWithUser,
  systemTimezone: string | undefined,
  link: Pick<TestRunRow, "href" | "onNavigate">,
): TestRunRow {
  const durationMs = getRunDurationMs(run);
  return {
    id: run.id,
    startedAt: formatDataTestRunTime(run.start_time, systemTimezone),
    startedAtMs: Date.parse(run.start_time),
    endedAt: run.end_time
      ? formatDataTestRunTime(run.end_time, systemTimezone)
      : EMPTY_CELL_PLACEHOLDER,
    endedAtMs: run.end_time ? Date.parse(run.end_time) : null,
    durationMs,
    duration:
      durationMs != null
        ? formatDurationLong(durationMs)
        : EMPTY_CELL_PLACEHOLDER,
    status: formatDataTestRunStatus(run.status),
    failed: isFailedDataTestRunStatus(run.status),
    runBy: run.initiated_by_user?.common_name ?? EMPTY_CELL_PLACEHOLDER,
    ...link,
  };
}
