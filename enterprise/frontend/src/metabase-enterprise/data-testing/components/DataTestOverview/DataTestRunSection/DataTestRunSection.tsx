import type { ReactNode } from "react";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { RunStatus } from "metabase/transforms/components/RunStatus";
import { Anchor, Group } from "metabase/ui";
import type { DataTestRun } from "metabase-types/api";

import { getRunStatusInfo } from "../../../utils";

type DataTestRunSectionProps = {
  lastRun: Pick<DataTestRun, "status" | "end_time"> | null;
  label?: string;
  description: string;
  neverRunMessage?: string;
  runsUrl: string;
  runButton: ReactNode;
};

export function DataTestRunSection({
  lastRun,
  label = t`Run this test`,
  description,
  neverRunMessage = t`This test hasn't been run before.`,
  runsUrl,
  runButton,
}: DataTestRunSectionProps) {
  return (
    <TitleSection label={label} description={description}>
      <Group p="xl" justify="space-between">
        <RunStatus
          run={getRunStatusInfo(lastRun)}
          neverRunMessage={neverRunMessage}
          runInfo={
            <Anchor component={Link} to={runsUrl} lh="inherit">
              {t`See all runs`}
            </Anchor>
          }
        />
        {runButton}
      </Group>
    </TitleSection>
  );
}
