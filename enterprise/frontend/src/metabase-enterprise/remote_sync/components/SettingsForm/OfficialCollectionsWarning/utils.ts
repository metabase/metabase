import { isRootCollection } from "metabase/common/collections/utils";
import type { Collection, CollectionId } from "metabase-types/api";

import type { SettingsFormValues } from "../../../types";
import { canChangeSyncedCollections } from "../utils";

function getTopLevelCollectionId(collection: Collection): CollectionId {
  const topLevelAncestor = collection.effective_ancestors?.find(
    (ancestor) => !isRootCollection(ancestor),
  );
  return topLevelAncestor?.id ?? collection.id;
}

function isSyncedInForm(
  collection: Collection,
  values: SettingsFormValues,
): boolean {
  const topLevelCollectionId = getTopLevelCollectionId(collection);
  return (
    typeof topLevelCollectionId === "number" &&
    values.collections[topLevelCollectionId] === true
  );
}

export function getUnsyncedCollections(
  collections: Collection[],
  values: SettingsFormValues,
): Collection[] {
  return canChangeSyncedCollections(values)
    ? collections.filter((collection) => !isSyncedInForm(collection, values))
    : collections.filter((collection) => !collection.is_remote_synced);
}
