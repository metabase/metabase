import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import type { TreeTableColumnDef } from "metabase/ui";
import { Ellipsified } from "metabase/ui";
import { getUserName } from "metabase/utils/user";
import type { Database, TransformTableRemapping } from "metabase-types/api";

import { getTableLabel } from "../utils";

import { TransformTableRemappingRowMenu } from "./TransformTableRemappingRowMenu";

const ACTIONS_COLUMN_WIDTH = 48;

type TransformTableRemappingRow = TransformTableRemapping & {
  databaseName: string;
  originalTable: string;
  replacementTable: string;
  createdBy: string;
};

export function getRows(
  remappings: TransformTableRemapping[],
  databases: Database[],
): TransformTableRemappingRow[] {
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

function getDatabaseColumn(): TreeTableColumnDef<TransformTableRemappingRow> {
  return {
    id: "database",
    accessorKey: "databaseName",
    header: t`Database`,
    enableSorting: true,
    minWidth: 120,
    cell: ({ row }) => <Ellipsified>{row.original.databaseName}</Ellipsified>,
  };
}

function getOriginalTableColumn(): TreeTableColumnDef<TransformTableRemappingRow> {
  return {
    id: "original-table",
    accessorKey: "originalTable",
    header: t`Original table`,
    enableSorting: true,
    minWidth: 160,
    cell: ({ row }) => <Ellipsified>{row.original.originalTable}</Ellipsified>,
  };
}

function getReplacementTableColumn(): TreeTableColumnDef<TransformTableRemappingRow> {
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

function getCreatedByColumn(): TreeTableColumnDef<TransformTableRemappingRow> {
  return {
    id: "created-by",
    accessorKey: "createdBy",
    header: t`Created by`,
    enableSorting: true,
    minWidth: 120,
    cell: ({ row }) => <Ellipsified>{row.original.createdBy}</Ellipsified>,
  };
}

function getCreatedAtColumn(): TreeTableColumnDef<TransformTableRemappingRow> {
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

function getActionsColumn(
  onDelete: (remapping: TransformTableRemapping) => void,
): TreeTableColumnDef<TransformTableRemappingRow> {
  return {
    id: "actions",
    header: "",
    width: ACTIONS_COLUMN_WIDTH,
    cell: ({ row }) => (
      <TransformTableRemappingRowMenu onDelete={() => onDelete(row.original)} />
    ),
  };
}

export function getColumns(
  onDelete: (remapping: TransformTableRemapping) => void,
): TreeTableColumnDef<TransformTableRemappingRow>[] {
  return [
    getDatabaseColumn(),
    getOriginalTableColumn(),
    getReplacementTableColumn(),
    getCreatedByColumn(),
    getCreatedAtColumn(),
    getActionsColumn(onDelete),
  ];
}
