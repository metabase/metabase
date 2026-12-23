import { Box } from "metabase/ui";
import type { DataTestRunStatus as RunStatus } from "metabase-types/api";

import {
  formatDataTestRunStatus,
  isFailedDataTestRunStatus,
} from "../../utils";

export function DataTestRunStatus({ status }: { status: RunStatus }) {
  return (
    <Box
      c={isFailedDataTestRunStatus(status) ? "feedback-negative" : undefined}
    >
      {formatDataTestRunStatus(status)}
    </Box>
  );
}
