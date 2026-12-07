import { isRootCollection } from "metabase/common/collections/utils";
import type {
  Collection,
  CollectionId,
  RegularCollectionId,
  RemoteSyncType,
} from "metabase-types/api";

import { canChangeSyncedCollections } from "../utils";

type GetUnsyncedCollectionsOpts = {
  syncType: RemoteSyncType;
  protectMainBranch: boolean;
  syncedCollections: Record<RegularCollectionId, boolean>;
};

function getTopLevelCollectionId(collection: Collection): CollectionId {
  const topLevelAncestor = collection.effective_ancestors?.find(
    (ancestor) => !isRootCollection(ancestor),
  );
  return topLevelAncestor?.id ?? collection.id;
}

function isSyncedInForm(
  collection: Collection,
  syncedCollections: Record<RegularCollectionId, boolean>,
): boolean {
  const topLevelCollectionId = getTopLevelCollectionId(collection);
  return (
    typeof topLevelCollectionId === "number" &&
    syncedCollections[topLevelCollectionId] === true
  );
}

export function getUnsyncedCollections(
  collections: Collection[],
  {
    syncType,
    protectMainBranch,
    syncedCollections,
  }: GetUnsyncedCollectionsOpts,
): Collection[] {
  return canChangeSyncedCollections(syncType, protectMainBranch)
    ? collections.filter(
        (collection) => !isSyncedInForm(collection, syncedCollections),
      )
    : collections.filter((collection) => !collection.is_remote_synced);
}
