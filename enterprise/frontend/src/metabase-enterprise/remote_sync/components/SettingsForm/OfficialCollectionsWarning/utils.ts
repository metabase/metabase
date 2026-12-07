import { isRootCollection } from "metabase/common/collections/utils";
import type {
  Collection,
  CollectionId,
  RegularCollectionId,
} from "metabase-types/api";

function getTopLevelCollectionId(collection: Collection): CollectionId {
  const topLevelAncestor = collection.effective_ancestors?.find(
    (ancestor) => !isRootCollection(ancestor),
  );
  return topLevelAncestor?.id ?? collection.id;
}

export function getUnsyncedCollections(
  collections: Collection[],
  syncedCollections: Record<RegularCollectionId, boolean>,
): Collection[] {
  return collections.filter((collection) => {
    const topLevelCollectionId = getTopLevelCollectionId(collection);
    return (
      typeof topLevelCollectionId !== "number" ||
      !syncedCollections[topLevelCollectionId]
    );
  });
}
