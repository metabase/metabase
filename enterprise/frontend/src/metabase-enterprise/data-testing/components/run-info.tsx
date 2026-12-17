import { t } from "ttag";

import { getRunDurationMs } from "metabase/transforms/utils";
import type { TestRunDetailProps } from "metabase/ui";
import { formatDurationLong } from "metabase/utils/formatting";
import type { DataTestRunWithUser } from "metabase-types/api";

import { formatDataTestRunTime } from "../utils";

import { DataTestRunStatus } from "./DataTestRunStatus";

export function getRunInfo(
  run: Pick<
    DataTestRunWithUser,
    "start_time" | "end_time" | "status" | "initiated_by_user"
  >,
  systemTimezone: string | undefined,
): TestRunDetailProps["info"] {
  const durationMs = getRunDurationMs(run);
  return [
    {
      label: t`Started at`,
      value: formatDataTestRunTime(run.start_time, systemTimezone),
    },
    ...(run.end_time !== null
      ? [
          {
            label: t`Ended at`,
            value: formatDataTestRunTime(run.end_time, systemTimezone),
          },
        ]
      : []),
    ...(durationMs !== null
      ? [{ label: t`Duration`, value: formatDurationLong(durationMs) }]
      : []),
    { label: t`Status`, value: <DataTestRunStatus status={run.status} /> },
    ...(run.initiated_by_user !== null
      ? [{ label: t`Run by`, value: run.initiated_by_user.common_name }]
      : []),
  ];
}
