import { useMemo } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { TreeTable, useTreeTableInstance } from "metabase/ui";
import type { RemoteSyncTableRemapping } from "metabase-types/api";

import { getColumns, getRows } from "./utils";

type TableRemappingTableProps = {
  remappings: RemoteSyncTableRemapping[];
  searchQuery: string;
};

export function TableRemappingTable({
  remappings,
  searchQuery,
}: TableRemappingTableProps) {
  const rows = useMemo(() => getRows(remappings), [remappings]);
  const columns = useMemo(() => getColumns(), []);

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
      emptyState={<ListEmptyState label={t`No worktree tables found`} />}
    />
  );
}
