import { isLibraryRootOrSubCollection } from "metabase/common/collections/utils";

import type { NavbarCollection } from "../../types";
import { hasContentModel } from "../../utils";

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
