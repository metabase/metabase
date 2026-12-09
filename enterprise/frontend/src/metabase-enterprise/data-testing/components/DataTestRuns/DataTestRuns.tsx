import { useState } from "react";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import { useLocation, useNavigate } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import { Group, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useListDataTestRunsQuery } from "metabase-enterprise/api";
import type { DataTestId, DataTestRunWithUser } from "metabase-types/api";

import { PAGE_SIZE } from "../../constants";
import { useDataTestWithPolling } from "../../hooks/use-data-test-with-polling";
import { getDataTestTypeDefinition } from "../../test-types";
import type { RoutedDataTestType } from "../../types";
import { getRunDataTestCacheKey } from "../../utils";
import { DataTestRunButton } from "../DataTestRunButton";

import { DataTestRunFilterBar } from "./DataTestRunFilterBar";
import { DataTestRunTable } from "./DataTestRunTable";
import S from "./DataTestRuns.module.css";
import { getParsedParams } from "./utils";

const EMPTY_RUNS: DataTestRunWithUser[] = [];

type DataTestRunsProps<K extends RoutedDataTestType> = {
  testType: K;
  testId: DataTestId;
};

/**
 * The run history of one test: filters and a paginated table of runs, each
 * opening the page of its run.
 */
export function DataTestRuns<K extends RoutedDataTestType>({
  testType,
  testId,
}: DataTestRunsProps<K>) {
  const definition = getDataTestTypeDefinition(testType);
  const {
    data: test,
    isLoading: isLoadingTest,
    error: testError,
  } = useDataTestWithPolling(definition, testId);
  const {
    readOnly,
    isLoading: isLoadingReadOnly,
    error: readOnlyError,
  } = definition.useReadOnly({
    subjectId: test !== undefined ? definition.getSubjectId(test) : skipToken,
    tests: test !== undefined ? [test] : [],
  });
  const { getTestUrl, getTestRunsUrl } = definition.useTestUrls();
  const [, { isLoading: isRunning }] = definition.useRunTestMutation({
    fixedCacheKey: getRunDataTestCacheKey(testType, testId),
  });
  const location = useLocation();
  const navigate = useNavigate();
  const params = getParsedParams(location);
  const { page = 0 } = params;
  const [isPolling, setIsPolling] = useState(false);

  const { data, isLoading, error } = useListDataTestRunsQuery(
    {
      "test-type": testType,
      "test-id": testId,
      offset: page * PAGE_SIZE,
      limit: PAGE_SIZE,
      statuses: params.statuses,
      "start-time": params.startTime,
      "end-time": params.endTime,
    },
    { pollingInterval: isPolling ? POLLING_INTERVAL : undefined },
  );
  const runs = data?.data ?? EMPTY_RUNS;
  const hasFilters =
    params.statuses != null ||
    params.startTime != null ||
    params.endTime != null;

  const shouldPoll = isRunning || runs.some((run) => run.status === "started");
  if (isPolling !== shouldPoll) {
    setIsPolling(shouldPoll);
  }

  const isLoadingPage = isLoadingTest || isLoadingReadOnly;
  const isReady = test !== undefined && !isLoadingPage && readOnlyError == null;

  if (!isReady) {
    return (
      <LoadingAndErrorWrapper
        loading={isLoadingPage}
        error={testError ?? readOnlyError}
      />
    );
  }

  const handleFilterOptionsChange = (
    filterOptions: Omit<Urls.DataTestRunListParams, "page">,
  ) => {
    navigate(getTestRunsUrl(test, filterOptions), {
      replace: true,
    });
  };

  const handlePageChange = (page: number) => {
    navigate(getTestRunsUrl(test, { ...params, page }), {
      replace: true,
    });
  };

  return (
    <Stack
      className={S.main}
      flex={1}
      mih={0}
      gap="lg"
      data-testid="data-test-runs"
    >
      <Group justify="space-between" align="center" wrap="nowrap">
        <DataTestRunFilterBar
          filterOptions={{
            statuses: params.statuses,
            startTime: params.startTime,
            endTime: params.endTime,
          }}
          onFilterOptionsChange={handleFilterOptionsChange}
        />
        <DataTestRunButton
          testType={testType}
          test={test}
          readOnly={readOnly}
          triggeredFrom="test_runs"
        />
      </Group>
      {data == null || isLoading || error != null ? (
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      ) : (
        <>
          <DataTestRunTable
            runs={runs}
            hasFilters={hasFilters}
            getRunUrl={(runId) => Urls.dataTestRun(getTestUrl(test), runId)}
          />
          {data.total > PAGE_SIZE && (
            <Group justify="end">
              <PaginationControls
                page={page}
                pageSize={PAGE_SIZE}
                itemsLength={runs.length}
                total={data.total}
                showTotal
                onPreviousPage={() => handlePageChange(page - 1)}
                onNextPage={() => handlePageChange(page + 1)}
              />
            </Group>
          )}
        </>
      )}
    </Stack>
  );
}
