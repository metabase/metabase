import { POLLING_INTERVAL } from "metabase/transforms/constants";
import type { DataTestId } from "metabase-types/api";

import type { DataTest, DataTestTypeDefinition } from "../../types";

export function useDataTestWithPolling<T extends DataTest>(
  definition: DataTestTypeDefinition<T>,
  testId: DataTestId,
) {
  const { currentData: cachedTest } = definition.useGetTestQuery(testId);
  const isRunInProgress = cachedTest?.last_run?.status === "started";

  const {
    currentData: test,
    isFetching,
    error,
  } = definition.useGetTestQuery(testId, {
    pollingInterval: isRunInProgress ? POLLING_INTERVAL : undefined,
  });

  return {
    test,
    isLoading: isFetching && test === undefined,
    error,
  };
}
