import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { useNavigate } from "metabase/router";
import { useSetting } from "metabase/settings";
import { TimezoneIndicator } from "metabase/transforms/components/TimezoneIndicator";
import { getRunDurationMs } from "metabase/transforms/utils";
import type { RenderRowLink, TreeTableColumnDef } from "metabase/ui";
import {
  Box,
  Card,
  Ellipsified,
  Group,
  SortableHeaderPill,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import { formatDurationLong } from "metabase/utils/formatting";
import type { DataTestRunId, DataTestRunWithUser } from "metabase-types/api";

import {
  formatDataTestRunStatus,
  formatDataTestRunTime,
  isFailedDataTestRunStatus,
} from "../../../utils";

type DataTestRunRow = Pick<
  DataTestRunWithUser,
  "id" | "start_time" | "end_time" | "status" | "initiated_by_user"
>;

type DataTestRunTableProps<R extends DataTestRunRow> = {
  runs: R[];
  hasFilters: boolean;
  getRunUrl: (runId: DataTestRunId) => string;
  extraColumns?: TreeTableColumnDef<R>[];
  ariaLabel?: string;
};

export function DataTestRunTable<R extends DataTestRunRow>({
  runs,
  hasFilters,
  getRunUrl,
  extraColumns = [],
  ariaLabel = t`Test runs`,
}: DataTestRunTableProps<R>) {
  const systemTimezone = useSetting("system-timezone");
  const navigate = useNavigate();

  const renderRowLink: RenderRowLink<R> = (row, props) => (
    <Link to={getRunUrl(row.original.id)} {...props} />
  );

  const instance = useTreeTableInstance({
    data: runs,
    columns: getColumns<R>(systemTimezone, extraColumns),
    getNodeId: (run) => String(run.id),
    onRowActivate: (row) => navigate(getRunUrl(row.original.id)),
  });

  return (
    <Card withBorder p={0}>
      <TreeTable
        instance={instance}
        emptyState={
          <ListEmptyState
            label={hasFilters ? t`No runs found` : t`No runs yet`}
          />
        }
        ariaLabel={ariaLabel}
        renderRowLink={renderRowLink}
      />
    </Card>
  );
}

function getColumns<R extends DataTestRunRow>(
  systemTimezone: string | undefined,
  extraColumns: TreeTableColumnDef<R>[],
): TreeTableColumnDef<R>[] {
  const formatTime = (time: string | null) =>
    time != null
      ? formatDataTestRunTime(time, systemTimezone)
      : EMPTY_CELL_PLACEHOLDER;

  return [
    {
      id: "start-time",
      header: () => <TimeHeader name={t`Started at`} />,
      width: "auto",
      accessorFn: (run) => formatTime(run.start_time),
      cell: ({ getValue }) => <Ellipsified>{String(getValue())}</Ellipsified>,
    },
    {
      id: "end-time",
      header: () => <TimeHeader name={t`Ended at`} />,
      width: "auto",
      accessorFn: (run) => formatTime(run.end_time),
      cell: ({ getValue }) => <Ellipsified>{String(getValue())}</Ellipsified>,
    },
    {
      id: "duration",
      header: t`Duration`,
      width: 120,
      accessorFn: (run) => getRunDurationMs(run),
      cell: ({ getValue }) => {
        const durationMs = getValue<number | null>();
        return durationMs != null
          ? formatDurationLong(durationMs)
          : EMPTY_CELL_PLACEHOLDER;
      },
    },
    {
      id: "status",
      header: t`Status`,
      width: 120,
      accessorFn: (run) => formatDataTestRunStatus(run.status),
      cell: ({ row }) => (
        <Box
          c={
            isFailedDataTestRunStatus(row.original.status)
              ? "feedback-negative"
              : undefined
          }
        >
          {formatDataTestRunStatus(row.original.status)}
        </Box>
      ),
    },
    ...extraColumns,
    {
      id: "run-by",
      header: t`Run by`,
      width: "auto",
      accessorFn: (run) =>
        run.initiated_by_user?.common_name ?? EMPTY_CELL_PLACEHOLDER,
      cell: ({ getValue }) => <Ellipsified>{String(getValue())}</Ellipsified>,
    },
  ];
}

function TimeHeader({ name }: { name: string }) {
  return (
    <Group gap="xxs" wrap="nowrap">
      <SortableHeaderPill name={name} />
      <TimezoneIndicator />
    </Group>
  );
}
