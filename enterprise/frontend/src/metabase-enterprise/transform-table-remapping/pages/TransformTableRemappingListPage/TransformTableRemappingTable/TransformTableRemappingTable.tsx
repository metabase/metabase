import { useMemo } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { TreeTable, useTreeTableInstance } from "metabase/ui";
import type { Database, TransformTableRemapping } from "metabase-types/api";

import { getColumns, getRows } from "./utils";

type TransformTableRemappingTableProps = {
  remappings: TransformTableRemapping[];
  databases: Database[];
  searchQuery: string;
  onDelete: (remapping: TransformTableRemapping) => void;
};

export function TransformTableRemappingTable({
  remappings,
  databases,
  searchQuery,
  onDelete,
}: TransformTableRemappingTableProps) {
  const rows = useMemo(
    () => getRows(remappings, databases),
    [remappings, databases],
  );
  const columns = useMemo(() => getColumns(onDelete), [onDelete]);

  const treeTableInstance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (row) => String(row.id),
    enableSorting: true,
    globalFilter: searchQuery,
  });

  return (
    <TreeTable
      instance={treeTableInstance}
      emptyState={<ListEmptyState label={t`No table remappings found`} />}
    />
  );
}
