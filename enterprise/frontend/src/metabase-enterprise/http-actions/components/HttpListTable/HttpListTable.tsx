import type { Row } from "@tanstack/react-table";
import { type ReactNode, useState } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  Card,
  Flex,
  Icon,
  Stack,
  TextInput,
  type TreeNodeData,
  TreeTable,
  type TreeTableColumnDef,
  type TreeTableInstance,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";

type HttpListTableProps<TData extends TreeNodeData> = {
  rows: TData[];
  columns: TreeTableColumnDef<TData>[];
  isLoading: boolean;
  /** Shown in place of the table. */
  error?: unknown;
  emptyMessage: string;
  notFoundMessage: string;
  /** The columns' widths while loading, as fractions of the table's; even by default. */
  skeletonColumnWidths?: number[];
  /** Above the search input, such as the remote sync banner. */
  banner?: ReactNode;
  /** Next to the search input, such as a New button. */
  toolbar?: ReactNode;
  /** Between the search input and the table, such as an alert. */
  notice?: ReactNode;
  onRowActivate?: (row: Row<TData>) => void;
};

/** A searchable list of HTTP actions, secrets or variables, with its loading, error and empty states. */
export function HttpListTable<TData extends TreeNodeData>({
  rows,
  columns,
  isLoading,
  error,
  emptyMessage,
  notFoundMessage,
  skeletonColumnWidths = columns.map(() => 1 / columns.length),
  banner,
  toolbar,
  notice,
  onRowActivate,
}: HttpListTableProps<TData>) {
  const [searchQuery, setSearchQuery] = useState("");
  const instance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (row) => String(row.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    onRowActivate,
  });

  return (
    <Stack style={{ overflow: "hidden" }}>
      {banner}
      <Flex gap="sm">
        <TextInput
          placeholder={t`Search...`}
          leftSection={<Icon name="search" />}
          bdrs="sm"
          flex="1"
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
        />
        {toolbar}
      </Flex>
      {notice}
      <Card withBorder p={0}>
        <HttpListTableBody
          instance={instance}
          isLoading={isLoading}
          error={error}
          skeletonColumnWidths={skeletonColumnWidths}
          emptyMessage={searchQuery ? notFoundMessage : emptyMessage}
          onRowActivate={onRowActivate}
        />
      </Card>
    </Stack>
  );
}

type HttpListTableBodyProps<TData extends TreeNodeData> = {
  instance: TreeTableInstance<TData>;
  isLoading: boolean;
  error: unknown;
  skeletonColumnWidths: number[];
  emptyMessage: string;
  onRowActivate?: (row: Row<TData>) => void;
};

function HttpListTableBody<TData extends TreeNodeData>({
  instance,
  isLoading,
  error,
  skeletonColumnWidths,
  emptyMessage,
  onRowActivate,
}: HttpListTableBodyProps<TData>) {
  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }
  if (isLoading) {
    return <TreeTableSkeleton columnWidths={skeletonColumnWidths} />;
  }
  return (
    <TreeTable
      instance={instance}
      emptyState={<ListEmptyState label={emptyMessage} />}
      onRowClick={onRowActivate}
    />
  );
}
