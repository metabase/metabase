import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Ellipsified,
  EntityNameCell,
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import type { SearchResult } from "metabase-types/api";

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

function getColumns(): TreeTableColumnDef<SearchResult>[] {
  return [
    {
      id: "name",
      header: t`Name`,
      width: "auto",
      minWidth: 120,
      maxAutoWidth: 520,
      enableSorting: true,
      accessorFn: (result) => result.name,
      cell: ({ getValue }) => (
        <EntityNameCell icon="bolt" name={String(getValue())} />
      ),
    },
    {
      id: "model",
      header: t`Model`,
      width: "auto",
      minWidth: 100,
      maxAutoWidth: 520,
      enableSorting: true,
      accessorFn: (result) => result.model_name ?? "",
      cell: ({ getValue }) => (
        <Ellipsified tooltipProps={{ openDelay: 300 }}>
          {String(getValue())}
        </Ellipsified>
      ),
    },
    {
      id: "collection",
      header: t`Collection`,
      width: "auto",
      minWidth: 100,
      maxAutoWidth: 520,
      enableSorting: true,
      accessorFn: (result) => result.collection.name ?? ROOT_COLLECTION.name,
      cell: ({ getValue }) => (
        <Ellipsified tooltipProps={{ openDelay: 300 }}>
          {String(getValue())}
        </Ellipsified>
      ),
    },
  ];
}
