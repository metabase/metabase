import type { Collection } from "metabase-types/api";

export function getUnsyncedCollections(
  collections: Collection[],
): Collection[] {
  return collections.filter((collection) => !collection.is_remote_synced);
}
