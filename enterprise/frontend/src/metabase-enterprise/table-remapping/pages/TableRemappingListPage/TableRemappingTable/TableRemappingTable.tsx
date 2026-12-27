import { useMemo } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { useSelector } from "metabase/redux";
import { TreeTable, useTreeTableInstance } from "metabase/ui";
import type { Database, TableRemapping } from "metabase-types/api";

import { canDeleteTableRemappings } from "../../../selectors";

import { getColumns, getRows } from "./utils";

type TableRemappingTableProps = {
  remappings: TableRemapping[];
  databases: Database[];
  searchQuery: string;
  onDelete: (remapping: TableRemapping) => void;
};

export function TableRemappingTable({
  remappings,
  databases,
  searchQuery,
  onDelete,
}: TableRemappingTableProps) {
  const canDelete = useSelector(canDeleteTableRemappings);
  const rows = useMemo(
    () => getRows(remappings, databases),
    [remappings, databases],
  );
  const columns = useMemo(
    () => getColumns({ canDelete, onDelete }),
    [canDelete, onDelete],
  );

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
