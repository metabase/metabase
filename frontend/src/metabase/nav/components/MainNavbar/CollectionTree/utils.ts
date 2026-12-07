import { isLibraryCollection } from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";
import type { CollectionId, CollectionItemModel } from "metabase-types/api";

function hasContentModel(models: CollectionItemModel[] = []): boolean {
  return models.some((model) => model !== "collection");
}

export function isVisibleCollection(collection: NavbarCollection): boolean {
  return (
    !isLibraryCollection(collection) ||
    hasContentModel(collection.here) ||
    hasContentModel(collection.below)
  );
}

export function hasChildCollections(collection: NavbarCollection): boolean {
  return isLibraryCollection(collection)
    ? hasContentModel(collection.below)
    : (collection.here?.includes("collection") ?? false);
}

export function getAncestorIds(
  effectiveLocation: string | undefined,
): CollectionId[] {
  return (effectiveLocation ?? "").split("/").filter(Boolean).map(Number);
}
