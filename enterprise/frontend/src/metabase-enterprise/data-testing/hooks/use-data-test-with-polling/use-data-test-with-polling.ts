import { POLLING_INTERVAL } from "metabase/transforms/constants";
import type { DataTestId } from "metabase-types/api";

import type { DataTest, DataTestTypeDefinition } from "../../types";

export function useDataTestWithPolling<T extends DataTest>(
  definition: DataTestTypeDefinition<T>,
  testId: DataTestId,
) {
  const { data: test } = definition.useGetTestQuery(testId);
  const isRunInProgress = test?.last_run?.status === "started";

  return definition.useGetTestQuery(testId, {
    pollingInterval: isRunInProgress ? POLLING_INTERVAL : undefined,
  });
}
