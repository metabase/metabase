import type { CollectionId } from "metabase-types/api";

import type { CollectionTreeSelection, NavbarCollection } from "../types";

function isCollectionOnSelectedPath(
  collection: NavbarCollection,
  treeSelection: CollectionTreeSelection,
): boolean {
  return (
    collection.id === treeSelection.selectedId ||
    treeSelection.ancestorIds.includes(collection.id) ||
    (collection.children ?? []).some((child) =>
      isCollectionOnSelectedPath(child, treeSelection),
    )
  );
}

export function getSelectedPathIds(
  collections: NavbarCollection[],
  treeSelection: CollectionTreeSelection,
): CollectionId[] {
  const literalPathIds = collections.flatMap((collection) => [
    ...(isCollectionOnSelectedPath(collection, treeSelection)
      ? [collection.id]
      : []),
    ...getSelectedPathIds(collection.children ?? [], treeSelection),
  ]);
  return treeSelection.selectedId != null
    ? [
        treeSelection.selectedId,
        ...treeSelection.ancestorIds,
        ...literalPathIds,
      ]
    : [...treeSelection.ancestorIds, ...literalPathIds];
}
