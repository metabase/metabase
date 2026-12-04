import type { OnChangeFn } from "@tanstack/react-table";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  TreeTable,
  type TreeTableColumnDef,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";

import type { HttpRequestValueRow } from "./types";

type HttpRequestValueTableProps<Stored> = {
  rows: HttpRequestValueRow<Stored>[];
  columns: TreeTableColumnDef<HttpRequestValueRow<Stored>>[];
  isLoading: boolean;
  error: unknown;
  searchQuery: string;
  emptyMessage: string;
  notFoundMessage: string;
  onSearchQueryChange: OnChangeFn<string>;
};

export function HttpRequestValueTable<Stored>({
  rows,
  columns,
  isLoading,
  error,
  searchQuery,
  emptyMessage,
  notFoundMessage,
  onSearchQueryChange,
}: HttpRequestValueTableProps<Stored>) {
  const treeTableInstance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (row) => row.id,
    globalFilter: searchQuery,
    onGlobalFilterChange: onSearchQueryChange,
  });

  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  if (isLoading) {
    return (
      <TreeTableSkeleton columnWidths={columns.map(() => 1 / columns.length)} />
    );
  }

  return (
    <TreeTable
      instance={treeTableInstance}
      emptyState={
        <ListEmptyState label={searchQuery ? notFoundMessage : emptyMessage} />
      }
    />
  );
}
