import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import {
  DetailsRow,
  DetailsTable,
  SidebarSection,
} from "metabase/common/components/DetailSidebar";
import { Flex, Loader, Stack, Text } from "metabase/ui";

import { useMockRunHistoryLoading } from "../../hooks/use-mock-run-history-loading";
import type { QualityCheck, QualityCheckRun } from "../../types";
import { QualityCheckStatusBadge } from "../QualityCheckStatusBadge";

const MAX_RECENT_RUNS = 10;

type QualityCheckRunHistoryProps = {
  check: QualityCheck;
};

export function QualityCheckRunHistory({ check }: QualityCheckRunHistoryProps) {
  const isLoading = useMockRunHistoryLoading(check.id);

  return (
    <SidebarSection title={t`Recent runs`}>
      <DetailsTable>
        <RunHistoryRows
          runs={check.runs.slice(0, MAX_RECENT_RUNS)}
          isLoading={isLoading}
        />
      </DetailsTable>
    </SidebarSection>
  );
}

type RunHistoryRowsProps = {
  runs: QualityCheckRun[];
  isLoading: boolean;
};

function RunHistoryRows({ runs, isLoading }: RunHistoryRowsProps) {
  if (isLoading) {
    return (
      <Flex align="center" justify="center" py="xl">
        <Loader size="sm" />
      </Flex>
    );
  }

  if (runs.length === 0) {
    return <DetailsRow label={t`No runs yet`} spanLabel />;
  }

  return (
    <>
      {runs.map((run) => (
        <Flex
          key={run.started_at}
          align="center"
          justify="space-between"
          px="lg"
          py="sm"
          gap="sm"
        >
          <Stack gap="xxs" miw={0}>
            <Text size="md" c="text-primary">
              <DateTime value={run.started_at} />
            </Text>
            {run.message !== null && (
              <Text size="sm" c="text-secondary">
                {run.message}
              </Text>
            )}
          </Stack>
          <QualityCheckStatusBadge status={run.result} />
        </Flex>
      ))}
    </>
  );
}
