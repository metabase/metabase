import { isLibraryRootOrSubCollection } from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";
import type { CollectionId } from "metabase-types/api";

import { hasContentModel } from "../utils";

import type { CollectionTreeSelection } from "./types";

export function isVisibleCollection(collection: NavbarCollection): boolean {
  return (
    !isLibraryRootOrSubCollection(collection) ||
    hasContentModel(collection.here) ||
    hasContentModel(collection.below)
  );
}

export function hasChildCollections(collection: NavbarCollection): boolean {
  return isLibraryRootOrSubCollection(collection)
    ? hasContentModel(collection.below)
    : (collection.here?.includes("collection") ?? false);
}

export function isCollectionOnSelectedPath(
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

export function getAncestorIds(
  effectiveLocation: string | undefined,
): CollectionId[] {
  return (effectiveLocation ?? "").split("/").filter(Boolean).map(Number);
}
