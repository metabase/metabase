import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { TreeTableSkeletonSwap } from "metabase/common/components/TreeTableSkeletonSwap";
import { useScrollToTop } from "metabase/common/hooks";
import { useSortingStateChange } from "metabase/common/hooks/use-sorting-state-change";
import { renderMetabotProfileLabel } from "metabase/metabot/constants";
import { MonitorEmptyState } from "metabase/monitor/components/MonitorEmptyState";
import { MonitorTableCard } from "metabase/monitor/components/MonitorTableCard";
import { useNavigate } from "metabase/router";
import {
  Badge,
  type BadgeCategoryColor,
  Card,
  Center,
  Ellipsified,
  LoadingOverlay,
  type RenderRowLink,
  SortableHeaderPill,
  Tooltip,
  TreeTable,
  type TreeTableColumnDef,
  getBadgeCategoryColors,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import { formatNumber } from "metabase/utils/formatting";
import { getUserName } from "metabase/utils/user";
import type { SortingOptions } from "metabase-types/api";

import {
  CONVERSATION_SORT_COLUMNS,
  type ConversationSortColumn,
  type ConversationSummary,
} from "../../types";

const SKELETON_COLUMN_WIDTHS = [
  0.14, 0.14, 0.11, 0.12, 0.08, 0.09, 0.1, 0.08, 0.08, 0.06,
];

const DEFAULT_SORTING: SortingOptions<ConversationSortColumn> = {
  sort_column: "created_at",
  sort_direction: "desc",
};

type ConversationRow = ConversationSummary & { id: string };

type Props = {
  conversations: ConversationSummary[];
  isLoading: boolean;
  isFetching: boolean;
  error: unknown;
  page: number;
  sortingOptions: SortingOptions<ConversationSortColumn>;
  onSortingOptionsChange: (
    options: SortingOptions<ConversationSortColumn>,
  ) => void;
};

export function ConversationsTable({
  conversations,
  isLoading,
  isFetching,
  error,
  page,
  sortingOptions,
  onSortingOptionsChange,
}: Props) {
  const navigate = useNavigate();

  const rows: ConversationRow[] = useMemo(
    () =>
      conversations.map((convo) => ({ ...convo, id: convo.conversation_id })),
    [conversations],
  );
  const profileColors = useMemo(
    () =>
      getBadgeCategoryColors(
        conversations.flatMap((convo) => convo.profile_id ?? []),
      ),
    [conversations],
  );
  const columns = useMemo(() => getColumns(profileColors), [profileColors]);

  const { sortingState, onSortingChange } = useSortingStateChange({
    sortingOptions,
    columns: CONVERSATION_SORT_COLUMNS,
    defaultSorting: DEFAULT_SORTING,
    onSortingOptionsChange,
  });

  const getRowHref = useCallback(
    (row: Row<ConversationRow>) =>
      Urls.monitorAiAuditingConversationDetail(row.original.conversation_id),
    [],
  );

  const renderRowLink = useCallback<RenderRowLink<ConversationRow>>(
    (row, props) => <Link to={getRowHref(row)} {...props} />,
    [getRowHref],
  );

  // This only covers keyboard activation (Enter on a keyboard-focused row).
  const handleRowActivate = useCallback(
    (row: Row<ConversationRow>) => {
      navigate(getRowHref(row));
    },
    [getRowHref, navigate],
  );

  const treeTableInstance = useTreeTableInstance<ConversationRow>({
    data: rows,
    columns,
    sorting: sortingState,
    manualSorting: true,
    getNodeId: (convo) => convo.id,
    onRowActivate: handleRowActivate,
    onSortingChange,
  });

  useScrollToTop({
    ref: treeTableInstance.containerRef,
    keys: [page, sortingOptions],
    skip: isFetching,
  });

  if (error) {
    return (
      <Card
        flex="0 1 auto"
        mih={0}
        p={0}
        withBorder
        data-testid="conversations-table"
      >
        <Center p="xxl">
          <LoadingAndErrorWrapper loading={false} error={error} />
        </Center>
      </Card>
    );
  }

  return (
    <MonitorTableCard aria-busy={isFetching} data-testid="conversations-table">
      <TreeTableSkeletonSwap
        loading={isLoading}
        rowCount={treeTableInstance.rows.length}
        columnWidths={SKELETON_COLUMN_WIDTHS}
      >
        <LoadingOverlay visible={isFetching} data-testid="loading-overlay" />
        <TreeTable
          instance={treeTableInstance}
          hierarchical={false}
          ariaLabel={t`Conversations`}
          emptyState={<MonitorEmptyState label={t`No conversations found`} />}
          getRowProps={() => ({ "data-testid": "conversation" })}
          renderRowLink={renderRowLink}
        />
      </TreeTableSkeletonSwap>
    </MonitorTableCard>
  );
}

function getColumns(
  profileColors: Map<string, BadgeCategoryColor>,
): TreeTableColumnDef<ConversationRow>[] {
  return [
    {
      id: "title",
      header: t`Title`,
      width: "auto",
      minWidth: 160,
      maxAutoWidth: 280,
      enableSorting: true,
      sortDescFirst: false,
      accessorFn: (convo) => convo.title ?? "",
      cell: ({ row }) => (
        <Ellipsified style={{ maxWidth: 280 }}>
          {row.original.title ?? t`Untitled`}
        </Ellipsified>
      ),
    },
    {
      id: "user",
      header: t`User`,
      width: "auto",
      minWidth: 120,
      maxAutoWidth: 240,
      enableSorting: true,
      sortDescFirst: false,
      accessorFn: (convo) =>
        convo.user ? getUserName(convo.user) : t`Unknown`,
      cell: ({ row }) =>
        row.original.user ? getUserName(row.original.user) : t`Unknown`,
    },
    {
      id: "profile_id",
      header: t`Profile`,
      width: "auto",
      minWidth: 100,
      maxAutoWidth: 200,
      enableSorting: true,
      sortDescFirst: false,
      accessorFn: (convo) => convo.profile_id ?? "",
      cell: ({ row }) =>
        row.original.profile_id ? (
          <Badge color={profileColors.get(row.original.profile_id)} size="md">
            {renderMetabotProfileLabel(row.original.profile_id)}
          </Badge>
        ) : (
          EMPTY_CELL_PLACEHOLDER
        ),
    },
    {
      id: "created_at",
      header: t`Date`,
      width: "auto",
      minWidth: 120,
      enableSorting: true,
      sortDescFirst: true,
      accessorFn: (convo) => convo.created_at,
      cell: ({ row }) => (
        <Ellipsified style={{ maxWidth: 180 }}>
          <DateTime value={row.original.created_at} unit="day" />
        </Ellipsified>
      ),
    },
    {
      id: "message_count",
      header: t`Messages`,
      width: "auto",
      minWidth: 80,
      enableSorting: true,
      sortDescFirst: false,
      accessorFn: (convo) => convo.message_count,
      cell: ({ row }) => formatNumber(row.original.message_count),
    },
    {
      id: "uncached_tokens",
      header: ({ column }) => (
        <Tooltip
          label={t`Sum of input tokens and output tokens, without cached tokens.`}
        >
          <SortableHeaderPill
            name={t`Tokens`}
            sort={column.getIsSorted() || undefined}
          />
        </Tooltip>
      ),
      width: "auto",
      minWidth: 100,
      enableSorting: true,
      sortDescFirst: false,
      accessorFn: (convo) => convo.uncached_tokens,
      cell: ({ row }) => formatNumber(row.original.uncached_tokens),
    },
    {
      id: "cache_read_tokens",
      header: ({ column }) => (
        <Tooltip label={t`Cached input tokens. Not part of Tokens.`}>
          <SortableHeaderPill
            name={t`Cached tokens`}
            sort={column.getIsSorted() || undefined}
          />
        </Tooltip>
      ),
      minWidth: 130,
      width: "auto",
      enableSorting: true,
      sortDescFirst: false,
      accessorFn: (convo) => convo.cache_read_tokens,
      cell: ({ row }) => formatNumber(row.original.cache_read_tokens),
    },
    {
      id: "query_count",
      header: t`Queries`,
      width: "auto",
      minWidth: 80,
      enableSorting: false,
      accessorFn: (convo) => convo.query_count,
      cell: ({ row }) => formatNumber(row.original.query_count),
    },
    {
      id: "search_count",
      header: t`Searches`,
      width: "auto",
      minWidth: 80,
      enableSorting: false,
      accessorFn: (convo) => convo.search_count,
      cell: ({ row }) => formatNumber(row.original.search_count),
    },
    {
      id: "ip_address",
      header: t`IP`,
      width: "auto",
      minWidth: 100,
      enableSorting: true,
      sortDescFirst: false,
      accessorFn: (convo) => convo.ip_address ?? "",
      cell: ({ row }) => row.original.ip_address ?? EMPTY_CELL_PLACEHOLDER,
    },
  ];
}
