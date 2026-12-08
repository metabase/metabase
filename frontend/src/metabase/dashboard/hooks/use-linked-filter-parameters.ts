import { useMemo } from "react";

import { useDashboardStableContext } from "metabase/dashboard/context";
import { getValuePopulatedParameters } from "metabase-lib/v1/parameters/utils/parameter-values";

export function useLinkedFilterParameters() {
  const { parameters, parameterValues } = useDashboardStableContext();

  return useMemo(
    () => getValuePopulatedParameters({ parameters, values: parameterValues }),
    [parameters, parameterValues],
  );
}
