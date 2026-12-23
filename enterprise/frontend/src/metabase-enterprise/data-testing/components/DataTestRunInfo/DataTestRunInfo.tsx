import { t } from "ttag";

import { useSetting } from "metabase/settings";
import { SidebarInfoRow } from "metabase/transforms/components/SidebarInfoRow";
import { Box, Card } from "metabase/ui";
import type { DataTestRunWithUser } from "metabase-types/api";

import {
  formatDataTestRunStatus,
  formatDataTestRunTime,
  isFailedDataTestRunStatus,
} from "../../utils";

type DataTestRunInfoProps = {
  run: Pick<
    DataTestRunWithUser,
    "start_time" | "end_time" | "status" | "initiated_by_user"
  >;
};

export function DataTestRunInfo({ run }: DataTestRunInfoProps) {
  const systemTimezone = useSetting("system-timezone");

  return (
    <Card
      p={0}
      flex="none"
      shadow="none"
      withBorder
      role="region"
      aria-label={t`Info`}
    >
      <SidebarInfoRow label={t`Started at`}>
        {formatDataTestRunTime(run.start_time, systemTimezone)}
      </SidebarInfoRow>
      {run.end_time !== null && (
        <SidebarInfoRow label={t`Ended at`}>
          {formatDataTestRunTime(run.end_time, systemTimezone)}
        </SidebarInfoRow>
      )}
      <SidebarInfoRow label={t`Status`}>
        <Box
          c={
            isFailedDataTestRunStatus(run.status)
              ? "feedback-negative"
              : undefined
          }
        >
          {formatDataTestRunStatus(run.status)}
        </Box>
      </SidebarInfoRow>
      {run.initiated_by_user !== null && (
        <SidebarInfoRow label={t`Run by`}>
          {run.initiated_by_user.common_name}
        </SidebarInfoRow>
      )}
    </Card>
  );
}
