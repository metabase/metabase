import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo } from "react";

import {
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import type { WritebackAction } from "metabase-types/api";

import { getColumns } from "./utils";

const COLUMN_WIDTHS = [0.3, 0.3, 0.4];

type ActionTableProps = {
  actions: WritebackAction[];
  isLoading?: boolean;
  onSelect: (action: WritebackAction) => void;
};

export function ActionTable({
  actions,
  isLoading = false,
  onSelect,
}: ActionTableProps) {
  const columns = useMemo(() => getColumns(), []);

  const handleRowActivate = useCallback(
    (row: Row<WritebackAction>) => onSelect(row.original),
    [onSelect],
  );

  const treeTableInstance = useTreeTableInstance<WritebackAction>({
    data: actions,
    columns,
    getNodeId: (action) => String(action.id),
    onRowActivate: handleRowActivate,
  });

  return isLoading ? (
    <TreeTableSkeleton columnWidths={COLUMN_WIDTHS} />
  ) : (
    <TreeTable instance={treeTableInstance} onRowClick={handleRowActivate} />
  );
}
