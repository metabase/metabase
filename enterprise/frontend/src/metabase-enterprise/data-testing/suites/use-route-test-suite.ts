import { t } from "ttag";

import { skipToken } from "metabase/api";
import { useParams } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import {
  useGetTestSuiteQuery,
  useGetTestSuiteRunQuery,
} from "metabase-enterprise/api";
import type { GetTestSuiteRunRequest } from "metabase-types/api";

import { isRunInProgress } from "./utils";

export function parseRouteId(param: string | undefined) {
  const id = Number(param);
  return Number.isInteger(id) && id > 0 ? id : undefined;
}

export function useRouteTestSuite() {
  const { suiteId } = useParams<{ suiteId: string }>();
  const id = parseRouteId(suiteId);
  const { data: cachedSuite } = useGetTestSuiteQuery(id ?? skipToken);
  const { data, isLoading, error } = useGetTestSuiteQuery(id ?? skipToken, {
    pollingInterval: isRunInProgress(cachedSuite?.last_run)
      ? POLLING_INTERVAL
      : undefined,
  });
  return {
    suite: data,
    isLoading,
    error: id === undefined ? t`Not found.` : error,
  };
}

export function useTestSuiteRunWithPolling(
  request: GetTestSuiteRunRequest | typeof skipToken,
) {
  const { data: cachedRun } = useGetTestSuiteRunQuery(request);
  return useGetTestSuiteRunQuery(request, {
    pollingInterval: isRunInProgress(cachedRun) ? POLLING_INTERVAL : undefined,
  });
}
