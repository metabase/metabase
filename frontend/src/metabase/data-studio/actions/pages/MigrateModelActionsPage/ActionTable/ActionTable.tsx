import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo } from "react";

import {
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import type { SearchResult } from "metabase-types/api";

import { getColumns } from "./utils";

const COLUMN_WIDTHS = [0.3, 0.3, 0.4];

type ActionTableProps = {
  searchResults: SearchResult[];
  isLoading?: boolean;
  onSelect: (result: SearchResult) => void;
};

export function ActionTable({
  searchResults,
  isLoading = false,
  onSelect,
}: ActionTableProps) {
  const columns = useMemo(() => getColumns(), []);

  const handleRowActivate = useCallback(
    (row: Row<SearchResult>) => onSelect(row.original),
    [onSelect],
  );

  const treeTableInstance = useTreeTableInstance<SearchResult>({
    data: searchResults,
    columns,
    getNodeId: (result) => String(result.id),
    onRowActivate: handleRowActivate,
  });

  return isLoading ? (
    <TreeTableSkeleton columnWidths={COLUMN_WIDTHS} />
  ) : (
    <TreeTable instance={treeTableInstance} onRowClick={handleRowActivate} />
  );
}
