import { useInterval } from "react-use";

import { useSetting } from "metabase/settings";
import { parseTimestampWithTimezone } from "metabase/transforms/utils";
import type { TestDestination, TestOverviewRunState } from "metabase/ui";
import { useForceUpdate } from "metabase/utils/use-force-update";
import type { DataTestRun } from "metabase-types/api";

const LAST_RUN_REFRESH_MS = 60_000;

export function useTestOverviewRun(
  run:
    | Pick<DataTestRun, "status" | "start_time" | "end_time">
    | null
    | undefined,
  runLink?: TestDestination,
): TestOverviewRunState | null {
  const systemTimezone = useSetting("system-timezone");
  const forceUpdate = useForceUpdate();
  const completed = run != null && run.status !== "started";
  useInterval(forceUpdate, completed ? LAST_RUN_REFRESH_MS : null);

  if (run == null) {
    return null;
  }
  return {
    status: run.status,
    relativeTime: parseTimestampWithTimezone(
      run.end_time ?? run.start_time,
      systemTimezone,
    ).fromNow(),
    runLink,
  };
}
