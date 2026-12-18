import type {
  OnChangeFn,
  Row,
  RowSelectionState,
  SortingState,
  Updater,
} from "@tanstack/react-table";
import { type ReactNode, useCallback, useEffect, useMemo } from "react";
import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useRomansVersion } from "metabase/common/components/PrototypeBar/use-romans-version";
import { useTableCardProps } from "metabase/common/components/PrototypeBar/use-table-card-props";
import { PrototypeSkeletonCrossfade } from "metabase/common/components/PrototypeSkeletonCrossfade";
import { useScrollToTop } from "metabase/common/hooks";
import { MonitorEmptyState } from "metabase/monitor/components/MonitorEmptyState";
import { MonitorTableCard } from "metabase/monitor/components/MonitorTableCard";
import { NotificationSummary } from "metabase/monitor/tools/notifications/NotificationSummary";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Card,
  Ellipsified,
  Flex,
  Icon,
  LoadingOverlay,
  Tooltip,
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";

import { WebhookStatusBadge } from "../WebhookStatusBadge";
import type { Webhook, WebhookId } from "../types";

type WebhooksTableProps = {
  webhooks: Webhook[];
  error: unknown;
  isFetching: boolean;
  isLoading: boolean;
  page: number;
  rowSelection: RowSelectionState;
  shownWebhookId: WebhookId | undefined;
  sorting: SortingState;
  emptyLabel: string;
  onSortingChange: (sorting: SortingState) => void;
  onRowSelectionChange: OnChangeFn<RowSelectionState>;
  onRowClick: (id: WebhookId) => void;
  /** PROTOTYPE: rendered inside the card, under the table. */
  footer?: ReactNode;
};

const SKELETON_COLUMN_WIDTHS = [0.26, 0.3, 0.16, 0.1, 0.18];

const getNodeId = (webhook: Webhook) => String(webhook.id);

export const WebhooksTable = ({
  webhooks,
  error,
  isFetching,
  isLoading,
  page,
  rowSelection,
  shownWebhookId,
  sorting,
  emptyLabel,
  onSortingChange,
  onRowSelectionChange,
  onRowClick,
  footer,
}: WebhooksTableProps) => {
  const selectedRowId =
    shownWebhookId !== undefined ? String(shownWebhookId) : null;

  const handleSortingChange = useCallback(
    (updater: Updater<SortingState>) => {
      const next = typeof updater === "function" ? updater(sorting) : updater;
      onSortingChange(next);
    },
    [sorting, onSortingChange],
  );

  const columns = useMemo<TreeTableColumnDef<Webhook>[]>(
    () => [
      {
        id: "name",
        header: t`Name`,
        minWidth: 220,
        enableSorting: true,
        accessorFn: (webhook) => webhook.name,
        cell: ({ row }) => (
          <Ellipsified tooltip={row.original.name}>
            {row.original.name}
          </Ellipsified>
        ),
      },
      {
        id: "url",
        header: t`URL`,
        width: 320,
        enableSorting: true,
        accessorFn: (webhook) => webhook.url,
        cell: ({ row }) => (
          <Ellipsified tooltip={row.original.url}>
            {row.original.url}
          </Ellipsified>
        ),
      },
      {
        id: "creator_name",
        header: t`Created by`,
        width: 200,
        enableSorting: true,
        accessorFn: (webhook) => webhook.creator.common_name,
        cell: ({ row }) => {
          const { common_name: name, is_active: isActive } =
            row.original.creator;
          return (
            <Flex gap="xxs" align="center" miw={0}>
              <Ellipsified tooltip={name}>{name}</Ellipsified>
              {!isActive && (
                <Tooltip label={t`Deactivated account`}>
                  <Icon name="ghost" size={16} c="text-secondary" />
                </Tooltip>
              )}
            </Flex>
          );
        },
      },
      {
        id: "status",
        header: t`Status`,
        width: 110,
        enableSorting: false,
        accessorFn: (webhook) => webhook.active,
        cell: ({ row }) => (
          <WebhookStatusBadge isActive={row.original.active} />
        ),
      },
      {
        id: "last_delivery",
        header: t`Last delivery`,
        width: 190,
        enableSorting: true,
        sortDescFirst: true,
        accessorFn: (webhook) => webhook.last_delivery?.at ?? "",
        cell: ({ row }) => (
          <NotificationSummary run={row.original.last_delivery} isCompact />
        ),
      },
    ],
    [],
  );

  const handleRowActivate = useCallback(
    (row: Row<Webhook>) => onRowClick(row.original.id),
    [onRowClick],
  );

  const instance = useTreeTableInstance<Webhook>({
    data: webhooks,
    columns,
    getNodeId,
    sorting,
    manualSorting: true,
    enableRowSelection: true,
    rowSelection,
    onRowSelectionChange,
    onRowActivate: handleRowActivate,
    onSortingChange: handleSortingChange,
    selectedRowId,
  });

  const { setActiveRowId } = instance;
  useEffect(() => {
    setActiveRowId(selectedRowId);
  }, [selectedRowId, setActiveRowId]);

  const [isRomansVersion] = useRomansVersion();
  const tableCardProps = useTableCardProps();

  useScrollToTop({
    ref: instance.containerRef,
    keys: [page, sorting],
    skip: isFetching,
  });

  if (error !== undefined) {
    return (
      <Card
        flex="0 1 auto"
        mih={0}
        {...tableCardProps}
        p="xl"
        data-testid="webhooks-table"
      >
        <LoadingAndErrorWrapper error={error} />
      </Card>
    );
  }

  return (
    <MonitorTableCard
      aria-busy={isFetching}
      data-testid="webhooks-table"
      cardProps={tableCardProps}
    >
      <PrototypeSkeletonCrossfade
        isLoading={isLoading}
        skeleton={
          <TreeTableSkeleton
            showCheckboxes
            columnWidths={SKELETON_COLUMN_WIDTHS}
            variant={isRomansVersion ? "spacious" : "default"}
          />
        }
      >
        <LoadingOverlay visible={isFetching} />
        <TreeTable
          instance={instance}
          hierarchical={false}
          showCheckboxes
          onHeaderCheckboxClick={() => instance.table.toggleAllRowsSelected()}
          headerCheckboxAriaLabel={t`Select all`}
          ariaLabel={t`Webhooks`}
          withScrollArea={isRomansVersion}
          headerVariant={isRomansVersion ? "subtle" : "pill"}
          rowVariant={isRomansVersion ? "spacious" : "default"}
          onRowClick={handleRowActivate}
          emptyState={<MonitorEmptyState label={emptyLabel} />}
        />
      </PrototypeSkeletonCrossfade>
      {footer}
    </MonitorTableCard>
  );
};
