import { t } from "ttag";

import {
  OFFICIAL_COLLECTION,
  REGULAR_COLLECTION,
} from "metabase/common/collections/constants";
import { isRootCollection } from "metabase/common/collections/utils";
import { EntityNameCell, type TreeTableColumnDef } from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  Collection,
  CollectionEssentials,
  CollectionId,
} from "metabase-types/api";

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
