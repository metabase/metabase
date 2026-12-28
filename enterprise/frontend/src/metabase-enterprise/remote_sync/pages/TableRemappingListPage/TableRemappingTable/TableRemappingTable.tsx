import { useMemo } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { TreeTable, useTreeTableInstance } from "metabase/ui";
import type {
  Database,
  RemoteSyncTableRemapping,
  RemoteSyncTableRemappingId,
} from "metabase-types/api";

import { getColumns, getRows } from "./utils";

type TableRemappingTableProps = {
  remappings: RemoteSyncTableRemapping[];
  databases: Database[];
  searchQuery: string;
  onDelete: (remappingId: RemoteSyncTableRemappingId) => void;
};

export function TableRemappingTable({
  remappings,
  databases,
  searchQuery,
  onDelete,
}: TableRemappingTableProps) {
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
