import type { OnChangeFn, Row } from "@tanstack/react-table";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  type TreeNodeData,
  TreeTable,
  type TreeTableColumnDef,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";

type HttpListTableProps<TData extends TreeNodeData> = {
  rows: TData[];
  columns: TreeTableColumnDef<TData>[];
  isLoading: boolean;
  /** Shown in place of the table. Leave it out where the page shows it. */
  error?: unknown;
  searchQuery: string;
  emptyMessage: string;
  notFoundMessage: string;
  /** The columns' widths while loading, as fractions of the table's; even by default. */
  skeletonColumnWidths?: number[];
  onSearchQueryChange: OnChangeFn<string>;
  onRowActivate?: (row: Row<TData>) => void;
};

/** A searchable list of HTTP actions, secrets or variables, with its loading, error and empty states. */
export function HttpListTable<TData extends TreeNodeData>({
  rows,
  columns,
  isLoading,
  error,
  searchQuery,
  emptyMessage,
  notFoundMessage,
  skeletonColumnWidths = columns.map(() => 1 / columns.length),
  onSearchQueryChange,
  onRowActivate,
}: HttpListTableProps<TData>) {
  const treeTableInstance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (row) => String(row.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: onSearchQueryChange,
    onRowActivate,
  });

  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  if (isLoading) {
    return <TreeTableSkeleton columnWidths={skeletonColumnWidths} />;
  }

  return (
    <TreeTable
      instance={treeTableInstance}
      emptyState={
        <ListEmptyState label={searchQuery ? notFoundMessage : emptyMessage} />
      }
      onRowClick={onRowActivate}
    />
  );
}
