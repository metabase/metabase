import { t } from "ttag";

import { useSetting } from "metabase/settings";
import { SidebarInfoRow } from "metabase/transforms/components/SidebarInfoRow";
import { Card } from "metabase/ui";
import type { DataTestRunWithUser } from "metabase-types/api";

import { getRunInfo } from "../run-info";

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
      {getRunInfo(run, systemTimezone).map(({ label, value }) => (
        <SidebarInfoRow key={label} label={label}>
          {value}
        </SidebarInfoRow>
      ))}
    </Card>
  );
}
