import type { Row, SortingState } from "@tanstack/react-table";
import { useMemo, useState } from "react";
import { t } from "ttag";

import { Card, TreeTable, useTreeTableInstance } from "metabase/ui";
import { openInBlankWindow } from "metabase/utils/dom";
import type { Collection } from "metabase-types/api";

import type { OfficialCollectionsTableRow } from "./types";
import { getColumns, getRowId, getRowUrl, getRows, getSubRows } from "./utils";

const DEFAULT_SORTING: SortingState = [{ id: "name", desc: false }];

function openRow(row: Row<OfficialCollectionsTableRow>) {
  openInBlankWindow(getRowUrl(row.original));
}

type OfficialCollectionsTableProps = {
  collections: Collection[];
};

export function OfficialCollectionsTable({
  collections,
}: OfficialCollectionsTableProps) {
  const rows = useMemo(() => getRows(collections), [collections]);
  const columns = useMemo(() => getColumns(), []);
  const [sorting, setSorting] = useState<SortingState>(DEFAULT_SORTING);

  const treeTableInstance = useTreeTableInstance<OfficialCollectionsTableRow>({
    data: rows,
    columns,
    getNodeId: getRowId,
    getSubRows,
    sorting,
    onSortingChange: setSorting,
    defaultExpanded: true,
    onRowActivate: openRow,
  });

  return (
    <Card p={0} shadow="none" withBorder>
      <TreeTable
        instance={treeTableInstance}
        ariaLabel={t`Official collections to move to git`}
        onRowClick={openRow}
      />
    </Card>
  );
}
