import { t } from "ttag";

import {
  OFFICIAL_COLLECTION,
  REGULAR_COLLECTION,
} from "metabase/common/collections/constants";
import { isRootCollection } from "metabase/common/collections/utils";
import { EntityNameCell, type TreeTableColumnDef } from "metabase/ui";
import type {
  Collection,
  CollectionEssentials,
  CollectionId,
} from "metabase-types/api";

import { OfficialCollectionMenu } from "./OfficialCollectionMenu";
import type { OfficialCollectionsTableRow } from "./types";

function getCollectionPath(collection: Collection): CollectionEssentials[] {
  const ancestors = collection.effective_ancestors ?? [];
  return [
    ...ancestors.filter((ancestor) => !isRootCollection(ancestor)),
    collection,
  ];
}

function createRow(
  collection: CollectionEssentials,
  officialIds: Set<CollectionId>,
): OfficialCollectionsTableRow {
  return {
    id: collection.id,
    name: collection.name,
    isOfficial: officialIds.has(collection.id),
    children: [],
  };
}

export function getRows(
  collections: Collection[],
): OfficialCollectionsTableRow[] {
  const officialIds = new Set(collections.map((collection) => collection.id));
  const rowsById = new Map<CollectionId, OfficialCollectionsTableRow>();
  const rows: OfficialCollectionsTableRow[] = [];

  collections.forEach((collection) => {
    getCollectionPath(collection).reduce((siblings, pathCollection) => {
      const existingRow = rowsById.get(pathCollection.id);
      if (existingRow != null) {
        return existingRow.children;
      }
      const row = createRow(pathCollection, officialIds);
      rowsById.set(row.id, row);
      siblings.push(row);
      return row.children;
    }, rows);
  });

  return rows;
}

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

function getMenuColumn(): TreeTableColumnDef<OfficialCollectionsTableRow> {
  return {
    id: "menu",
    header: "",
    width: 48,
    cell: ({ row }) => <OfficialCollectionMenu row={row.original} />,
  };
}

export function getColumns(): TreeTableColumnDef<OfficialCollectionsTableRow>[] {
  return [getNameColumn(), getMenuColumn()];
}

export function getRowId(row: OfficialCollectionsTableRow): string {
  return String(row.id);
}

export function getSubRows(
  row: OfficialCollectionsTableRow,
): OfficialCollectionsTableRow[] {
  return row.children;
}
