import type { Row, SortingState } from "@tanstack/react-table";
import { useMemo, useState } from "react";

import {
  Card,
  Stack,
  Text,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import { openInBlankWindow } from "metabase/utils/dom";
import type { Collection } from "metabase-types/api";

import type { OfficialCollectionsTableRow } from "./types";
import { getColumns, getRowId, getRowUrl, getRows, getSubRows } from "./utils";

const DEFAULT_SORTING: SortingState = [{ id: "name", desc: false }];

function openRow(row: Row<OfficialCollectionsTableRow>) {
  openInBlankWindow(getRowUrl(row.original));
}

type OfficialCollectionsTableProps = {
  title: string;
  collections: Collection[];
};

export function OfficialCollectionsTable({
  title,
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
    <Stack gap="sm">
      <Text fw="bold">{title}</Text>
      <Card p={0} shadow="none" withBorder>
        <TreeTable
          instance={treeTableInstance}
          ariaLabel={title}
          onRowClick={openRow}
        />
      </Card>
    </Stack>
  );
}
