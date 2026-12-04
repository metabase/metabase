import { useCallback } from "react";

import type {
  CollectionAuthorityLevelConfig,
  CollectionInstanceAnaltyicsConfig,
} from "metabase/common/collections/types";
import type { IconData, ObjectWithModel } from "metabase/common/utils/icon";
import { useGetIconBase } from "metabase/hooks/use-icon";
import {
  type ItemWithCollection,
  PLUGIN_LIBRARY,
  type RemoteSyncOpts,
} from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsRemoteSyncEnabled } from "metabase/settings";
import type {
  Bookmark,
  Collection,
  CollectionId,
  CollectionItem,
} from "metabase-types/api";

import {
  COLLECTION_TYPES,
  INSTANCE_ANALYTICS_COLLECTION,
  OFFICIAL_COLLECTION,
  REGULAR_COLLECTION,
  REMOTE_SYNC_COLLECTION,
} from "./constants";

function getAuthorityLevel(
  authorityLevel: Bookmark["authority_level"] | Collection["authority_level"],
  { isRemoteSyncEnabled }: RemoteSyncOpts,
) {
  return isRemoteSyncEnabled ? undefined : authorityLevel;
}

export function isRegularCollection(
  { authority_level, type }: Bookmark | Partial<Collection>,
  opts: RemoteSyncOpts,
) {
  const authorityLevel = getAuthorityLevel(authority_level, opts);
  // Root, personal collections don't have `authority_level`
  return (
    (!authorityLevel || authorityLevel === REGULAR_COLLECTION.type) &&
    type !== INSTANCE_ANALYTICS_COLLECTION.type
  );
}

export function getCollectionType(
  {
    authority_level,
    type,
  }: Pick<Collection, "authority_level"> & {
    type?: CollectionItem["type"];
  },
  opts: RemoteSyncOpts,
): CollectionAuthorityLevelConfig | CollectionInstanceAnaltyicsConfig {
  return (
    COLLECTION_TYPES[
      String(type || getAuthorityLevel(authority_level, opts))
    ] ?? REGULAR_COLLECTION
  );
}

export function isInstanceAnalyticsCollection(
  collection?: Pick<Collection, "type"> | null,
): boolean {
  return collection?.type === INSTANCE_ANALYTICS_COLLECTION.type;
}

export function isSyncedCollection(
  collection: Pick<Collection, "is_remote_synced">,
): boolean {
  return collection.is_remote_synced === true;
}

export const useGetIcon = () => {
  const getIconBase = useGetIconBase();
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);

  return useCallback(
    (
      item: ObjectWithModel,
      { isTenantUser = false }: { isTenantUser?: boolean } = {},
    ): IconData => {
      if (
        (item.type || item.collection_type) ===
        INSTANCE_ANALYTICS_COLLECTION.type
      ) {
        return {
          name: INSTANCE_ANALYTICS_COLLECTION.icon,
        };
      }

      if (item.model === "collection") {
        // Library collections keep their special icon regardless of sync status
        if (PLUGIN_LIBRARY.isLibraryCollectionType(item.type)) {
          return getIconBase(item);
        }

        // tenant users see the normal icon, they don't know what a synced collection is
        if (item.is_remote_synced && !isTenantUser) {
          return {
            name: REMOTE_SYNC_COLLECTION.icon,
          };
        }

        if (
          !isRemoteSyncEnabled &&
          (item.authority_level === "official" ||
            item.collection_authority_level === "official")
        ) {
          return {
            name: OFFICIAL_COLLECTION.icon,
            color: OFFICIAL_COLLECTION.color,
            tooltip: OFFICIAL_COLLECTION.tooltips?.default,
          };
        }
      }

      if (
        !isRemoteSyncEnabled &&
        item.model === "dataset" &&
        item.moderated_status === "verified"
      ) {
        return { name: "model_with_badge" };
      }

      return getIconBase(item);
    },
    [getIconBase, isRemoteSyncEnabled],
  );
};

/** Removes items from the array that belong to the instance analytics collection or one of its children */
export const filterOutItemsFromInstanceAnalytics = <
  Item extends ItemWithCollection,
>(
  items: Item[],
) => {
  /** Cache of ids of instance analytics collections */
  const cache = new Set<CollectionId>();

  return items.filter((item) => {
    if (cache.has(item.collection.id)) {
      return false;
    }
    const ancestors = item.collection.effective_ancestors || [];
    const path = [item.collection, ...ancestors];
    if (path.some(isInstanceAnalyticsCollection)) {
      path.map((c) => c.id).forEach((id) => cache.add(id));
      return false;
    }
    return true;
  });
};
