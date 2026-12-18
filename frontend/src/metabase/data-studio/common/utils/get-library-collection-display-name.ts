import { t } from "ttag";

import { isLibraryRootOrSubCollection } from "metabase/common/collections/utils";
import type { Collection } from "metabase-types/api";

export function getLibraryCollectionDisplayName(
  collection: Pick<Collection, "name" | "type">,
): string {
  return isLibraryRootOrSubCollection(collection) &&
    collection.type === "library"
    ? t`Semantic layer`
    : collection.name;
}
