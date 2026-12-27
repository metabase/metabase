import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import type { TreeTableColumnDef } from "metabase/ui";
import { Ellipsified } from "metabase/ui";
import { getUserName } from "metabase/utils/user";
import type { Database, TableRemapping } from "metabase-types/api";

import { getTableLabel } from "../utils";

import { TableRemappingRowMenu } from "./TableRemappingRowMenu";

const ACTIONS_COLUMN_WIDTH = 48;

type TableRemappingRow = TableRemapping & {
  databaseName: string;
  originalTable: string;
  replacementTable: string;
  createdBy: string;
};

export function getRows(
  remappings: TableRemapping[],
  databases: Database[],
): TableRemappingRow[] {
  const databaseNames = new Map(databases.map(({ id, name }) => [id, name]));

  return remappings.map((remapping) => ({
    ...remapping,
    databaseName: databaseNames.get(remapping.database_id) ?? "",
    originalTable: getTableLabel(
      remapping.from_schema,
      remapping.from_table_name,
    ),
    replacementTable: getTableLabel(
      remapping.to_schema,
      remapping.to_table_name,
    ),
    createdBy: getUserName(remapping.creator ?? undefined) ?? "",
  }));
}

function getDatabaseColumn(): TreeTableColumnDef<TableRemappingRow> {
  return {
    id: "database",
    accessorKey: "databaseName",
    header: t`Database`,
    enableSorting: true,
    minWidth: 120,
    cell: ({ row }) => <Ellipsified>{row.original.databaseName}</Ellipsified>,
  };
}

function getOriginalTableColumn(): TreeTableColumnDef<TableRemappingRow> {
  return {
    id: "original-table",
    accessorKey: "originalTable",
    header: t`Original table`,
    enableSorting: true,
    minWidth: 160,
    cell: ({ row }) => <Ellipsified>{row.original.originalTable}</Ellipsified>,
  };
}

function getReplacementTableColumn(): TreeTableColumnDef<TableRemappingRow> {
  return {
    id: "replacement-table",
    accessorKey: "replacementTable",
    header: t`Replacement table`,
    enableSorting: true,
    minWidth: 160,
    cell: ({ row }) => (
      <Ellipsified>{row.original.replacementTable}</Ellipsified>
    ),
  };
}

function getCreatedByColumn(): TreeTableColumnDef<TableRemappingRow> {
  return {
    id: "created-by",
    accessorKey: "createdBy",
    header: t`Created by`,
    enableSorting: true,
    minWidth: 120,
    cell: ({ row }) => <Ellipsified>{row.original.createdBy}</Ellipsified>,
  };
}

function getCreatedAtColumn(): TreeTableColumnDef<TableRemappingRow> {
  return {
    id: "created-at",
    accessorKey: "created_at",
    header: t`Created at`,
    enableSorting: true,
    enableGlobalFilter: false,
    minWidth: 150,
    cell: ({ row }) => <DateTime value={row.original.created_at} unit="day" />,
  };
}

type GetColumnsOpts = {
  canDelete: boolean;
  onDelete: (remapping: TableRemapping) => void;
};

function getActionsColumn(
  onDelete: GetColumnsOpts["onDelete"],
): TreeTableColumnDef<TableRemappingRow> {
  return {
    id: "actions",
    header: "",
    width: ACTIONS_COLUMN_WIDTH,
    cell: ({ row }) => (
      <TableRemappingRowMenu onDelete={() => onDelete(row.original)} />
    ),
  };
}

export function getColumns({
  canDelete,
  onDelete,
}: GetColumnsOpts): TreeTableColumnDef<TableRemappingRow>[] {
  return [
    getDatabaseColumn(),
    getOriginalTableColumn(),
    getReplacementTableColumn(),
    getCreatedByColumn(),
    getCreatedAtColumn(),
    ...(canDelete ? [getActionsColumn(onDelete)] : []),
  ];
}
