import { isLibraryRootOrSubCollection } from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";
import type { CollectionId, CollectionItemModel } from "metabase-types/api";

import type { CollectionTreeSelection } from "./types";

function hasContentModel(models: CollectionItemModel[] = []): boolean {
  return models.some((model) => model !== "collection");
}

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
  selection: CollectionTreeSelection,
): boolean {
  return (
    collection.id === selection.selectedId ||
    selection.ancestorIds.includes(collection.id) ||
    (collection.children ?? []).some((child) =>
      isCollectionOnSelectedPath(child, selection),
    )
  );
}

export function getSelectedPathIds(
  collections: NavbarCollection[],
  selection: CollectionTreeSelection,
): CollectionId[] {
  const literalPathIds = collections.flatMap((collection) => [
    ...(isCollectionOnSelectedPath(collection, selection)
      ? [collection.id]
      : []),
    ...getSelectedPathIds(collection.children ?? [], selection),
  ]);
  return selection.selectedId != null
    ? [selection.selectedId, ...selection.ancestorIds, ...literalPathIds]
    : [...selection.ancestorIds, ...literalPathIds];
}

export function getAncestorIds(
  effectiveLocation: string | undefined,
): CollectionId[] {
  return (effectiveLocation ?? "").split("/").filter(Boolean).map(Number);
}
