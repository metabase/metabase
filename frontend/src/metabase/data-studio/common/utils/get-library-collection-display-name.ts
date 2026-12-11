import { t } from "ttag";

import { PLUGIN_LIBRARY } from "metabase/plugins";
import type { Collection } from "metabase-types/api";

export function getLibraryCollectionDisplayName(
  collection: Pick<Collection, "name" | "type">,
): string {
  return PLUGIN_LIBRARY.isLibraryCollectionType(collection.type) &&
    collection.type === "library"
    ? t`Semantic layer`
    : collection.name;
}
