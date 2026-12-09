import { type ReactNode, useMemo } from "react";
import { t } from "ttag";

import { useGetAdhocQueryQuery } from "metabase/api";
import { DateTime } from "metabase/common/components/DateTime";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import { useScrollToTop, useSortingStateChange } from "metabase/common/hooks";
import { MonitorEmptyState } from "metabase/monitor/components/MonitorEmptyState";
import { MonitorTableCard } from "metabase/monitor/components/MonitorTableCard";
import { PAGE_SIZE } from "metabase/monitor/constants";
import {
  Box,
  Ellipsified,
  Flex,
  LoadingOverlay,
  Stack,
  TreeTable,
  type TreeTableColumnDef,
  type TreeTableInstance,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import { formatNumber } from "metabase/utils/formatting";
import { useListDataAppsQuery } from "metabase-enterprise/api";
import {
  type AuditTable,
  DATA_APP_LOG_COLUMNS,
  DEFAULT_SORTING,
  type DataAppLogColumn,
  type DataAppLogColumnOpts,
  type DataAppLogFilters,
  buildDataAppLogRowsQuery,
  dataAppLogColumnKeys,
  dataAppLogFieldKeys,
  getDataAppEntityType,
} from "metabase-enterprise/monitor/ai-auditing/data-apps-analytics/query-utils";
import * as Lib from "metabase-lib";
import type { RowValue, SortingOptions } from "metabase-types/api";

import { getEntityTypeLabel } from "./EntityTypeFilterSelect";
import { type LogRow, getEffectiveSorting, getLogRows } from "./utils";

/** Installed data apps' display names, by slug. */
type DataAppNames = ReadonlyMap<string, string>;

type CellContext = { row: LogRow; dataAppNames: DataAppNames };

type LogColumn = {
  id: string;
  key: DataAppLogColumn;
  title: string;
  /** Defaults to sortable. */
  isSortable?: boolean;
  align?: "right";
  grow?: boolean;
  render?: (value: RowValue, context: CellContext) => ReactNode;
};

const isBlank = (value: RowValue) => value === null || value === "";

const renderDateTime = (value: RowValue) =>
  value === null ? EMPTY_CELL_PLACEHOLDER : <DateTime value={String(value)} />;

const renderNumber = (value: RowValue) =>
  value === null ? EMPTY_CELL_PLACEHOLDER : formatNumber(Number(value));

const renderLongText = (value: RowValue) =>
  isBlank(value) ? (
    EMPTY_CELL_PLACEHOLDER
  ) : (
    <Ellipsified>{String(value)}</Ellipsified>
  );

// These ids come back remapped to a name, which is what the cell shows. Sorting would still
// order by the id, so it's off.
const getNamedReferenceMeta = (title: string) => ({ title, isSortable: false });

const COLUMN_META: Record<
  DataAppLogColumn,
  () => Omit<LogColumn, "id" | "key">
> = {
  started_at: () => ({ title: t`Started at`, render: renderDateTime }),
  running_time_seconds: () => ({
    title: t`Running time (s)`,
    align: "right",
    render: renderNumber,
  }),
  result_rows: () => ({
    title: t`Result rows`,
    align: "right",
    render: renderNumber,
  }),
  error: () => ({ title: t`Error`, grow: true, render: renderLongText }),
  user_id: () => getNamedReferenceMeta(t`User`),
  tenant_id: () => getNamedReferenceMeta(t`Tenant`),
  // Sorting would order by the action id, which groups the types only incidentally.
  action_id: () => ({
    title: t`Entity type`,
    isSortable: false,
    render: (_value, { row }) => {
      const entityType = getDataAppEntityType(row);
      return entityType === undefined
        ? EMPTY_CELL_PLACEHOLDER
        : getEntityTypeLabel(entityType);
    },
  }),
  card_qualified_id: () => getNamedReferenceMeta(t`Question`),
  database_qualified_id: () => getNamedReferenceMeta(t`Database`),
  action_qualified_id: () => getNamedReferenceMeta(t`Action`),
  query: () => ({ title: t`Query`, grow: true, render: renderLongText }),
  embedding_client_identifier: () => ({ title: t`Identifier` }),
  // eslint-disable-next-line metabase/no-literal-metabase-strings -- This string only shows for admins.
  metabase_version: () => ({ title: t`Metabase version` }),
  user_agent: () => ({ title: t`User agent`, render: renderLongText }),
  sanitized_user_agent: () => ({ title: t`Sanitized user agent` }),
  ip_address: () => ({ title: t`IP address` }),
};

const getDataAppNameColumn = (): LogColumn => ({
  id: "data_app_name",
  key: "embedding_client_identifier",
  title: t`Name`,
  // Sorting would order by the identifier, not the name shown.
  isSortable: false,
  render: (value, { dataAppNames }) =>
    (value === null ? undefined : dataAppNames.get(String(value))) ??
    EMPTY_CELL_PLACEHOLDER,
});

function getLogColumns(opts: DataAppLogColumnOpts): LogColumn[] {
  return dataAppLogColumnKeys(opts).flatMap((key) => {
    const column = { id: key, key, ...COLUMN_META[key]() };
    return key === "embedding_client_identifier"
      ? [column, getDataAppNameColumn()]
      : [column];
  });
}

const isSortable = (column: LogColumn) => column.isSortable !== false;

function renderCell(column: LogColumn, context: CellContext): ReactNode {
  const value = context.row[column.key] ?? null;
  if (column.render) {
    return column.render(value, context);
  }
  return isBlank(value) ? EMPTY_CELL_PLACEHOLDER : String(value);
}

function useDataAppNames(): DataAppNames {
  const { data: dataApps } = useListDataAppsQuery();

  return useMemo(
    () =>
      new Map((dataApps ?? []).map((dataApp) => [dataApp.slug, dataApp.name])),
    [dataApps],
  );
}

type DataAppLogTableProps = {
  provider: Lib.MetadataProvider | null;
  table: AuditTable | null;
  groupMembersTable: AuditTable | null;
  filters: DataAppLogFilters;
  hasPii: boolean;
  hasTenants: boolean;
  page: number;
  total: number;
  onPageChange: (page: number) => void;
  sortingOptions: SortingOptions<DataAppLogColumn>;
  onSortingOptionsChange: (
    sortingOptions: SortingOptions<DataAppLogColumn>,
  ) => void;
};

type DataAppLogTableInnerProps = DataAppLogTableProps & {
  provider: Lib.MetadataProvider;
  table: AuditTable;
  groupMembersTable: AuditTable;
};

export function DataAppLogTable({
  provider,
  table,
  groupMembersTable,
  ...rest
}: DataAppLogTableProps) {
  if (!provider || !table || !groupMembersTable) {
    return null;
  }
  return (
    <DataAppLogTableInner
      provider={provider}
      table={table}
      groupMembersTable={groupMembersTable}
      {...rest}
    />
  );
}

function DataAppLogTableInner({
  provider,
  table,
  groupMembersTable,
  filters,
  hasPii,
  hasTenants,
  page,
  total,
  onPageChange,
  sortingOptions,
  onSortingOptionsChange,
}: DataAppLogTableInnerProps) {
  const dataAppNames = useDataAppNames();
  const columns = useMemo(
    () => getLogColumns({ hasPii, hasTenants }),
    [hasPii, hasTenants],
  );

  const effectiveSorting = useMemo(
    () =>
      getEffectiveSorting(
        sortingOptions,
        columns.filter(isSortable).map((column) => column.key),
      ),
    [columns, sortingOptions],
  );

  const jsQuery = useMemo(() => {
    const query = buildDataAppLogRowsQuery({
      provider,
      table,
      groupMembersTable,
      ...filters,
      sorting: effectiveSorting,
      hasPii,
      hasTenants,
    });
    return Lib.toJsQuery(
      Lib.withPage(query, 0, { page: page + 1, items: PAGE_SIZE }),
    );
  }, [
    provider,
    table,
    groupMembersTable,
    filters,
    effectiveSorting,
    hasPii,
    hasTenants,
    page,
  ]);

  const { data, isFetching, error } = useGetAdhocQueryQuery(jsQuery);

  const rows = useMemo(
    () =>
      data?.data
        ? getLogRows(
            data.data,
            dataAppLogFieldKeys({ hasPii, hasTenants }),
            page,
          )
        : [],
    [data, hasPii, hasTenants, page],
  );

  const treeColumns = useMemo<TreeTableColumnDef<LogRow>[]>(
    () =>
      columns.map((column) => ({
        id: column.id,
        header: column.title,
        ...(column.grow
          ? { minWidth: 120 }
          : { width: "auto" as const, minWidth: 120, maxAutoWidth: 320 }),
        enableSorting: isSortable(column),
        sortDescFirst: column.key === DEFAULT_SORTING.sort_column,
        accessorFn: (row) => row[column.key],
        cell: ({ row }) => {
          const node = renderCell(column, { row: row.original, dataAppNames });
          return column.align === "right" ? (
            <Box ta="right" w="100%">
              {node}
            </Box>
          ) : (
            node
          );
        },
      })),
    [columns, dataAppNames],
  );

  const { sortingState, onSortingChange } = useSortingStateChange({
    sortingOptions: effectiveSorting,
    columns: DATA_APP_LOG_COLUMNS,
    defaultSorting: DEFAULT_SORTING,
    onSortingOptionsChange,
  });

  const treeTableInstance = useTreeTableInstance<LogRow>({
    data: rows,
    columns: treeColumns,
    sorting: sortingState,
    manualSorting: true,
    getNodeId: (row) => row.id,
    onSortingChange,
  });

  useScrollToTop({
    ref: treeTableInstance.containerRef,
    keys: [page, effectiveSorting],
    skip: isFetching,
  });

  const skeletonColumnWidths = columns.map(() => 1 / columns.length);

  return (
    <Stack gap="lg" flex={1} mih={0}>
      <MonitorTableCard aria-busy={isFetching} data-testid="data-app-log-table">
        <DataAppLogTableContent
          error={error}
          isLoaded={data !== undefined}
          isFetching={isFetching}
          instance={treeTableInstance}
          skeletonColumnWidths={skeletonColumnWidths}
        />
      </MonitorTableCard>

      {data && !error && (
        <Flex justify="flex-end">
          <PaginationControls
            page={page}
            pageSize={PAGE_SIZE}
            itemsLength={rows.length}
            total={total}
            showTotal
            onPreviousPage={() => onPageChange(page - 1)}
            onNextPage={() => onPageChange(page + 1)}
          />
        </Flex>
      )}
    </Stack>
  );
}

type DataAppLogTableContentProps = {
  error: unknown;
  isLoaded: boolean;
  isFetching: boolean;
  instance: TreeTableInstance<LogRow>;
  skeletonColumnWidths: number[];
};

function DataAppLogTableContent({
  error,
  isLoaded,
  isFetching,
  instance,
  skeletonColumnWidths,
}: DataAppLogTableContentProps) {
  if (error !== undefined && error !== null) {
    return (
      <Flex mih="60vh" align="center" justify="center">
        <LoadingAndErrorWrapper loading={false} error={error} />
      </Flex>
    );
  }

  if (!isLoaded) {
    return <TreeTableSkeleton columnWidths={skeletonColumnWidths} />;
  }

  return (
    <>
      <LoadingOverlay visible={isFetching} />
      <TreeTable
        instance={instance}
        static
        hierarchical={false}
        ariaLabel={t`Data app activity`}
        emptyState={<MonitorEmptyState label={t`No activity found`} />}
        getRowProps={() => ({ "data-testid": "data-app-log-row" })}
      />
    </>
  );
}
