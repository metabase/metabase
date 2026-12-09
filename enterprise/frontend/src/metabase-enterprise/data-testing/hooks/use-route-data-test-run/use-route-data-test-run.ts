import { t } from "ttag";

import { skipToken } from "metabase/api";
import { getErrorStatus } from "metabase/api/client/errors";
import { useParams } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import * as Urls from "metabase/urls";
import {
  dataTestRunApi,
  useGetDataTestRunQuery,
} from "metabase-enterprise/api";
import type { DataTestId, DataTestRun } from "metabase-types/api";

import type { RoutedDataTestType } from "../../types";

type DataTestRunRouteParams = {
  runId: string;
};

export function useRouteDataTestRun(
  testType: RoutedDataTestType,
  testId: DataTestId | undefined,
) {
  const params = useParams<DataTestRunRouteParams>();
  const runId = Urls.extractEntityId(params.runId);
  const { currentData: cachedRun, error: cachedError } =
    dataTestRunApi.endpoints.getDataTestRun.useQueryState(runId ?? skipToken);
  const isCachedRunInProgress =
    cachedRun?.status === "started" &&
    !isRunOfAnotherTest(cachedRun, testType, testId) &&
    !isClientError(cachedError);
  const {
    currentData: run,
    isFetching,
    error,
  } = useGetDataTestRunQuery(runId ?? skipToken, {
    pollingInterval: isCachedRunInProgress ? POLLING_INTERVAL : undefined,
    refetchOnMountOrArgChange: true,
  });

  const isLoading = isFetching && run === undefined;
  const isMissing =
    runId === undefined || isRunOfAnotherTest(run, testType, testId);
  const notFoundError = !isLoading && isMissing ? t`Not found.` : undefined;
  const runError = error ?? notFoundError;

  return {
    run: runError === undefined ? run : undefined,
    isLoading,
    error: runError,
  };
}

function isClientError(error: unknown) {
  const status = getErrorStatus(error);
  return status !== undefined && status >= 400 && status < 500;
}

function isRunOfAnotherTest(
  run: DataTestRun | undefined,
  testType: RoutedDataTestType,
  testId: DataTestId | undefined,
) {
  return (
    run !== undefined &&
    testId !== undefined &&
    (run.test_type !== testType || run.test_id !== testId)
  );
}
