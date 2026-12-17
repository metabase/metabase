import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import { useNavigate } from "metabase/router";
import { useSetting } from "metabase/settings";
import { TimezoneIndicator } from "metabase/transforms/components/TimezoneIndicator";
import { getRunDurationMs } from "metabase/transforms/utils";
import type { RenderRowLink, TreeTableColumnDef } from "metabase/ui";
import {
  Card,
  Ellipsified,
  Group,
  SortableHeaderPill,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import { formatDurationLong } from "metabase/utils/formatting";
import type { DataTestRunWithUser } from "metabase-types/api";

import { PAGE_SIZE } from "../../../constants";
import { formatDataTestRunStatus, formatDataTestRunTime } from "../../../utils";
import { DataTestRunStatus } from "../../DataTestRunStatus";

type DataTestRunRow = Pick<
  DataTestRunWithUser,
  "id" | "start_time" | "end_time" | "status" | "initiated_by_user"
>;

type DataTestRunTableProps<R extends DataTestRunRow> = {
  runs: R[];
  total: number;
  page: number;
  onPageChange: (page: number) => void;
  hasFilters: boolean;
  getRunUrl: (runId: R["id"]) => string;
  extraColumns?: TreeTableColumnDef<R>[];
  ariaLabel?: string;
};

export function DataTestRunTable<R extends DataTestRunRow>({
  runs,
  total,
  page,
  onPageChange,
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
    <>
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
      {total > PAGE_SIZE && (
        <Group justify="end">
          <PaginationControls
            page={page}
            pageSize={PAGE_SIZE}
            itemsLength={runs.length}
            total={total}
            showTotal
            onPreviousPage={() => onPageChange(page - 1)}
            onNextPage={() => onPageChange(page + 1)}
          />
        </Group>
      )}
    </>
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
      accessorFn: (run) => Date.parse(run.start_time),
      cell: ({ row }) => (
        <Ellipsified>{formatTime(row.original.start_time)}</Ellipsified>
      ),
    },
    {
      id: "end-time",
      header: () => <TimeHeader name={t`Ended at`} />,
      width: "auto",
      accessorFn: (run) =>
        run.end_time ? Date.parse(run.end_time) : undefined,
      sortUndefined: "last",
      cell: ({ row }) => (
        <Ellipsified>{formatTime(row.original.end_time)}</Ellipsified>
      ),
    },
    {
      id: "duration",
      header: t`Duration`,
      width: 120,
      accessorFn: (run) => getRunDurationMs(run) ?? undefined,
      sortUndefined: "last",
      cell: ({ getValue }) => {
        const durationMs = getValue<number | undefined>();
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
      cell: ({ row }) => <DataTestRunStatus status={row.original.status} />,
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
