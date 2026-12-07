import { useState } from "react";

import { POLLING_INTERVAL } from "metabase/transforms/constants";
import type { DataTestId } from "metabase-types/api";

import type { DataTest, DataTestTypeDefinition } from "../../types";

export function useDataTestWithPolling<T extends DataTest>(
  definition: DataTestTypeDefinition<T>,
  testId: DataTestId,
) {
  const [isPolling, setIsPolling] = useState(false);
  const result = definition.useGetTestQuery(testId, {
    pollingInterval: isPolling ? POLLING_INTERVAL : undefined,
  });

  const shouldPoll = result.data?.last_run?.status === "started";
  if (isPolling !== shouldPoll) {
    setIsPolling(shouldPoll);
  }

  return result;
}
