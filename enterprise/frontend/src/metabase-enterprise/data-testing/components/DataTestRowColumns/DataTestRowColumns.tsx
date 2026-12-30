import type { TreeNodeData, TreeTableColumnDef } from "metabase/ui";
import { Ellipsified } from "metabase/ui";
import type { DataTestRow } from "metabase-types/api";

import { formatValue } from "../../utils";

import S from "./DataTestRowColumns.module.css";

type DataTestRowColumn = {
  readonly name: string;
};

type DataTestRowEntry = TreeNodeData & {
  readonly row: DataTestRow;
};

export function getDataTestRowColumns<TEntry extends DataTestRowEntry>(
  columns: readonly DataTestRowColumn[],
): TreeTableColumnDef<TEntry>[] {
  return columns.map((column, index) => ({
    id: `column-${index}`,
    header: column.name,
    accessorFn: (entry) => formatValue(entry.row[column.name]),
    minWidth: 80,
    cell: ({ getValue }) => (
      <Ellipsified className={S.cell}>{String(getValue())}</Ellipsified>
    ),
  }));
}
