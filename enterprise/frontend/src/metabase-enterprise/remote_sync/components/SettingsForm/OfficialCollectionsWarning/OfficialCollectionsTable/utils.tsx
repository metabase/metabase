import { t } from "ttag";

import {
  OFFICIAL_COLLECTION,
  REGULAR_COLLECTION,
} from "metabase/common/collections/constants";
import { EntityNameCell, type TreeTableColumnDef } from "metabase/ui";
import * as Urls from "metabase/urls";

import type { OfficialCollectionsTableRow } from "../types";

function getNameColumn(): TreeTableColumnDef<OfficialCollectionsTableRow> {
  return {
    id: "name",
    header: t`Name`,
    enableSorting: true,
    accessorFn: (row) => row.name,
    cell: ({ row }) => {
      const authorityLevel = row.original.isOfficial
        ? OFFICIAL_COLLECTION
        : REGULAR_COLLECTION;
      return (
        <EntityNameCell
          icon={authorityLevel.icon}
          iconColor={authorityLevel.color}
          name={row.original.name}
        />
      );
    },
  };
}

export function getColumns(): TreeTableColumnDef<OfficialCollectionsTableRow>[] {
  return [getNameColumn()];
}

export function getRowId(row: OfficialCollectionsTableRow): string {
  return String(row.id);
}

export function getRowUrl(row: OfficialCollectionsTableRow): string {
  return Urls.collection(row);
}

export function getSubRows(
  row: OfficialCollectionsTableRow,
): OfficialCollectionsTableRow[] {
  return row.children;
}
