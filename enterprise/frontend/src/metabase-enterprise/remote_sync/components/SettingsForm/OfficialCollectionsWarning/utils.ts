import { match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import { isRootCollection } from "metabase/common/collections/utils";
import type {
  Collection,
  CollectionEssentials,
  CollectionId,
  RegularCollectionId,
} from "metabase-types/api";

import type { SettingsFormValues } from "../../../types";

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

function getRows(collections: Collection[]): OfficialCollectionsTableRow[] {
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

function getSyncSwitchValue(
  row: OfficialCollectionsTableRow,
  syncedCollections: Record<RegularCollectionId, boolean>,
): boolean | undefined {
  return typeof row.id === "number" ? syncedCollections[row.id] : undefined;
}

export function getUnsyncedRows(
  collections: Collection[],
  syncedCollections: Record<RegularCollectionId, boolean>,
): OfficialCollectionsTableRow[] {
  return getRows(collections).filter(
    (row) => getSyncSwitchValue(row, syncedCollections) !== true,
  );
}

function getFirstStepSentence(values: SettingsFormValues): string | null {
  return match({ type: values.type, isProtected: values.protectMainBranch })
    .with(
      { type: "read-only", isProtected: true },
      () =>
        t`First, choose "Use git-backed version control" and turn off "Protect the main branch".`,
    )
    .with(
      { type: "read-only", isProtected: false },
      () => t`First, choose "Use git-backed version control".`,
    )
    .with(
      { type: "read-write", isProtected: true },
      () => t`First, turn off "Protect the main branch".`,
    )
    .with({ type: "read-write", isProtected: false }, () => null)
    .exhaustive();
}

export function getTurnOnMessage(
  rows: OfficialCollectionsTableRow[],
  values: SettingsFormValues,
): string | null {
  const count = rows.filter(
    (row) => getSyncSwitchValue(row, values.collections) === false,
  ).length;
  if (count === 0) {
    return null;
  }
  const turnOnSentence = ngettext(
    msgid`To keep these collections where they are, turn on sync for their top-level collection in the Advanced section.`,
    `To keep these collections where they are, turn on sync for their ${count} top-level collections in the Advanced section.`,
    count,
  );
  const firstStepSentence = getFirstStepSentence(values);
  return firstStepSentence == null
    ? turnOnSentence
    : `${turnOnSentence} ${firstStepSentence}`;
}
