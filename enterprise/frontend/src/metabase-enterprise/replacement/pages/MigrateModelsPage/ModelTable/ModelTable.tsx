import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo } from "react";

import {
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import type { Card } from "metabase-types/api";

import { getColumnWidths, getColumns } from "./utils";

type ModelTableProps = {
  models: Card[];
  isLoading?: boolean;
  onSelect: (model: Card) => void;
};

export function ModelTable({
  models,
  isLoading = false,
  onSelect,
}: ModelTableProps) {
  const columns = useMemo(() => getColumns(), []);

  const handleRowActivate = useCallback(
    (row: Row<Card>) => onSelect(row.original),
    [onSelect],
  );

  const treeTableInstance = useTreeTableInstance<Card>({
    data: models,
    columns,
    getNodeId: (model) => String(model.id),
    onRowActivate: handleRowActivate,
  });

  return isLoading ? (
    <TreeTableSkeleton columnWidths={getColumnWidths()} />
  ) : (
    <TreeTable instance={treeTableInstance} onRowClick={handleRowActivate} />
  );
}
