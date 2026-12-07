import type { NavbarCollection } from "metabase/nav/types";
import type { CollectionId } from "metabase-types/api";

export function hasChildCollections(collection: NavbarCollection): boolean {
  return collection.here?.includes("collection") ?? false;
}

export function getAncestorIds(
  effectiveLocation: string | undefined,
): CollectionId[] {
  return (effectiveLocation ?? "").split("/").filter(Boolean).map(Number);
}
