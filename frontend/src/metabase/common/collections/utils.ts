import { t } from "ttag";

import {
  canPlaceEntityInCollection as canPlaceEntityInCollectionImpl,
  canPlaceEntityInCollectionOrDescendants as canPlaceEntityInCollectionOrDescendantsImpl,
} from "metabase/common/data-studio/collection-utils";
import { getUserPersonalCollectionId } from "metabase/current-user";
import {
  PLUGIN_AUDIT,
  PLUGIN_LIBRARY,
  PLUGIN_OFFICIAL_COLLECTIONS,
  PLUGIN_REMOTE_SYNC,
} from "metabase/plugins";
import type {
  CollectionTypeInfo,
  LibrarySubCollectionType,
} from "metabase/plugins/oss/library";
import type { State } from "metabase/redux/store";
import type { OfficialContentOpts, RemoteSyncOpts } from "metabase/settings";
import type { IconProps } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import {
  type Bookmark,
  type BookmarkType,
  type CardType,
  type Collection,
  type CollectionAuthorityLevel,
  type CollectionContentModel,
  type CollectionEssentials,
  type CollectionId,
  type CollectionItem,
  type CollectionItemModel,
  type CollectionType,
  type IconName,
  type User,
  isBaseEntityID,
} from "metabase-types/api";

import {
  CUSTOM_INSTANCE_ANALYTICS_COLLECTION_ENTITY_ID,
  DATABASES_COLLECTION,
  INSTANCE_ANALYTICS_COLLECTION,
  OFFICIAL_COLLECTION,
  PERSONAL_COLLECTIONS,
  REGULAR_COLLECTION,
  ROOT_COLLECTION,
} from "./constants";
import type {
  CollectionAuthorityLevelConfig,
  CollectionInstanceAnaltyicsConfig,
} from "./types";

export type EntityType = CollectionItemModel;

export function getEntityTypeFromCardType(cardType: CardType): EntityType {
  switch (cardType) {
    case "question":
      return "card";
    case "model":
      return "dataset";
    case "metric":
      return "metric";
  }
}

export function nonPersonalOrArchivedCollection(
  collection: Collection,
): boolean {
  // @TODO - should this be an API thing?
  return !isRootPersonalCollection(collection) && !collection.archived;
}

export function isRootPersonalCollection(
  collection: Pick<Collection, "personal_owner_id">,
): boolean {
  return typeof collection.personal_owner_id === "number";
}

export function isDedicatedTenantCollectionRoot(
  collection: Partial<Collection> | CollectionItem,
): boolean {
  return collection.type === "tenant-specific-root-collection";
}

export function isDedicatedTenantCollectionOfUser({
  user,
  collection,
}: {
  user: User | null;
  collection: Collection;
}): boolean {
  return (
    user != null &&
    user.tenant_collection_id !== null &&
    user.tenant_collection_id === collection.id
  );
}

export function isPersonalCollection(
  collection: Pick<Collection, "is_personal">,
) {
  return collection.is_personal;
}

export function isRootTrashCollection(
  collection?: Pick<Collection, "type"> | Pick<CollectionItem, "type">,
): boolean {
  return collection?.type === "trash";
}

export function isTrashedCollection(
  collection: Pick<Collection, "type" | "archived">,
): boolean {
  return isRootTrashCollection(collection) || !!collection.archived;
}

export function isPublicCollection(
  collection: Pick<Collection, "is_personal">,
) {
  return !isPersonalCollection(collection);
}

export function isEditableCollection(
  collection: Collection,
  { currentUser }: { currentUser: User | null },
) {
  return (
    collection.can_write &&
    !isRootCollection(collection) &&
    !isRootPersonalCollection(collection) &&
    !isTrashedCollection(collection) &&
    !isLibraryRootOrSubCollection(collection) &&
    !isDedicatedTenantCollectionOfUser({ user: currentUser, collection })
  );
}

export function isInstanceAnalyticsCollection(
  collection?: { type?: CollectionItem["type"] } | null,
): boolean {
  return (
    PLUGIN_AUDIT.isEnabled &&
    collection?.type === INSTANCE_ANALYTICS_COLLECTION.type
  );
}

export function isInstanceAnalyticsCustomCollection(
  collection: Collection,
): boolean {
  return (
    PLUGIN_AUDIT.isEnabled &&
    collection.entity_id === CUSTOM_INSTANCE_ANALYTICS_COLLECTION_ENTITY_ID
  );
}

export function filterOutItemsFromInstanceAnalytics<
  Item extends { collection: CollectionEssentials },
>(items: Item[]): Item[] {
  return items.filter(({ collection }) => {
    const path = getCollectionPath(collection);
    return !path.some(isInstanceAnalyticsCollection);
  });
}

export function isOfficialCollection(
  { authority_level }: { authority_level?: CollectionAuthorityLevel },
  { isSyncedContentOfficial }: OfficialContentOpts,
): boolean {
  return (
    PLUGIN_OFFICIAL_COLLECTIONS.isEnabled &&
    !isSyncedContentOfficial &&
    authority_level === OFFICIAL_COLLECTION.type
  );
}

export function isRegularCollection(
  collection: {
    authority_level?: CollectionAuthorityLevel;
    type?: CollectionItem["type"];
  },
  opts: OfficialContentOpts,
): boolean {
  return (
    !isOfficialCollection(collection, opts) &&
    !isInstanceAnalyticsCollection(collection)
  );
}

export function getCollectionTypeConfig(
  collection: {
    authority_level?: CollectionAuthorityLevel;
    type?: CollectionItem["type"];
  },
  opts: OfficialContentOpts,
): CollectionAuthorityLevelConfig | CollectionInstanceAnaltyicsConfig {
  if (isInstanceAnalyticsCollection(collection)) {
    return INSTANCE_ANALYTICS_COLLECTION;
  }
  if (isOfficialCollection(collection, opts)) {
    return OFFICIAL_COLLECTION;
  }
  return REGULAR_COLLECTION;
}

export function isDataAppCollection(
  collection: Pick<Collection, "namespace">,
): boolean {
  return collection.namespace === "data-apps";
}

export function isTransformsCollection(
  collection: Pick<Collection, "namespace">,
): boolean {
  return collection.namespace === "transforms";
}

export function isSyncedCollection(
  collection: Pick<Collection, "is_remote_synced">,
  { isRemoteSyncEnabled }: RemoteSyncOpts,
): boolean {
  return (
    PLUGIN_REMOTE_SYNC.isEnabled &&
    isRemoteSyncEnabled &&
    collection.is_remote_synced === true
  );
}

export function isLibraryRootOrSubCollection(
  collection: CollectionTypeInfo,
): boolean {
  return (
    PLUGIN_LIBRARY.isEnabled &&
    (collection.type === "library" ||
      collection.type === "library-data" ||
      collection.type === "library-metrics" ||
      collection.type === "library-dashboards")
  );
}

export function isLibrarySubCollection(
  collection: CollectionTypeInfo,
): collection is { type: LibrarySubCollectionType } {
  return (
    PLUGIN_LIBRARY.isEnabled &&
    (collection.type === "library-data" ||
      collection.type === "library-metrics" ||
      collection.type === "library-dashboards")
  );
}

export function isLibraryDataCollection(
  collection: CollectionTypeInfo,
): boolean {
  return PLUGIN_LIBRARY.isEnabled && collection.type === "library-data";
}

export function isExamplesCollection(
  collection: Pick<Collection, "is_sample" | "name">,
): boolean {
  return !!collection.is_sample && collection.name === "Examples";
}

// Replace the name for the current user's collection
// @Question - should we just update the API to do this?
function preparePersonalCollection(c: Collection): Collection {
  return {
    ...c,
    name: t`Your personal collection`,
    originalName: c.name,
  };
}

// get the top level collection that matches the current user ID
export function currentUserPersonalCollections(
  collectionList: Collection[],
  userID: number,
): Collection[] {
  return collectionList
    .filter((l) => l.personal_owner_id === userID)
    .map(preparePersonalCollection);
}

function getNonRootParentId(collection: Collection) {
  if (Array.isArray(collection.effective_ancestors)) {
    const [, nonRootParent] = collection.effective_ancestors;
    return nonRootParent ? nonRootParent.id : undefined;
  }
  // location is a string like "/1/4" where numbers are parent collection IDs
  const nonRootParentId = collection.location?.split("/")?.[1];
  return canonicalCollectionId(nonRootParentId);
}

export function isPersonalCollectionChild(
  collection: Collection,
  collectionList: Collection[],
): boolean {
  const nonRootParentId = getNonRootParentId(collection);
  if (!nonRootParentId) {
    return false;
  }
  const parentCollection = collectionList.find((c) => c.id === nonRootParentId);
  return Boolean(parentCollection && !!parentCollection.personal_owner_id);
}

export function isRootCollection(
  collection: Pick<Collection, "id"> | null | undefined,
): boolean {
  return canonicalCollectionId(collection?.id) === null;
}

export function canMoveCollection(collection: Collection): boolean {
  return (
    !isRootCollection(collection) &&
    !isRootPersonalCollection(collection) &&
    !isDedicatedTenantCollectionRoot(collection) &&
    collection.can_write &&
    !isInstanceAnalyticsCustomCollection(collection)
  );
}

export function normalizedCollection<
  CollectionType extends Pick<Collection, "id"> = Collection,
>(collection: CollectionType | null | undefined) {
  return !collection || isRootCollection(collection)
    ? ROOT_COLLECTION
    : collection;
}

export type ItemWithCollection<CollectionType = Collection> = {
  collection?: CollectionType;
};

export function getCollection<
  CollectionType extends Pick<Collection, "id"> = Collection,
>(item: ItemWithCollection<CollectionType> | null | undefined) {
  return normalizedCollection(item?.collection);
}

export function isItemPinned(item: CollectionItem) {
  return item.collection_position != null;
}

export function isItemQuestion(item: CollectionItem) {
  return item.model === "card";
}

export function isItemModel(item: CollectionItem) {
  return item.model === "dataset";
}

export function isItemMetric(item: CollectionItem) {
  return item.model === "metric";
}

export function isItemCollection(item: Pick<CollectionItem, "model">) {
  return item.model === "collection";
}

export function isReadOnlyCollection(collection: CollectionItem) {
  return isItemCollection(collection) && !collection.can_write;
}

/**
 * If item.model is `dataset` or `metric`, that is, a Model or a Metric in a
 * product sense, call it "card" because they are treated the same in the
 * back-end bookmark API.
 */
export function getItemBookmarkType(
  item: CollectionItem,
): BookmarkType | undefined {
  switch (item.model) {
    case "dataset":
    case "metric":
      return "card";
    case "action":
      return undefined;
    default:
      return item.model;
  }
}

export function isItemBookmarked(item: CollectionItem, bookmarks: Bookmark[]) {
  const bookmarkType = getItemBookmarkType(item);

  return bookmarks.some(
    (bookmark) =>
      bookmark.type === bookmarkType && bookmark.item_id === item.id,
  );
}

export function canBookmarkItem({ model, type, archived }: CollectionItem) {
  if (archived) {
    return false;
  }

  if (type === "question" || type === "model" || type === "metric") {
    return true;
  }

  switch (model) {
    case "table":
    case "action":
      return false;
    case "collection":
      return !isLibraryRootOrSubCollection({ type });
    default:
      return true;
  }
}

export function canArchiveItem(item: CollectionItem, collection?: Collection) {
  return (
    collection?.can_write &&
    !isReadOnlyCollection(item) &&
    !(
      isItemCollection(item) &&
      (isRootPersonalCollection(item) || isDedicatedTenantCollectionRoot(item))
    ) &&
    // Unjustified type cast. FIXME
    !isLibraryRootOrSubCollection(item as Pick<Collection, "type">) &&
    item.model !== "table" &&
    !item.archived
  );
}

export type CopyableItem = CollectionItem & { model: "dashboard" | "document" };

export function canCopyItem(item: CollectionItem): item is CopyableItem {
  return (
    (item.model === "dashboard" || item.model === "document") && !item.archived
  );
}

export function canPlaceEntityInCollection(
  entityType: EntityType,
  collectionType: CollectionType | null | undefined,
): boolean {
  return canPlaceEntityInCollectionImpl(entityType, collectionType);
}

export function canPlaceEntityInCollectionOrDescendants(
  entityType: EntityType,
  collectionType: CollectionType | null | undefined,
): boolean {
  return canPlaceEntityInCollectionOrDescendantsImpl(
    entityType,
    collectionType,
  );
}

export function coerceCollectionId(
  collectionId: CollectionId | null | undefined,
): CollectionId {
  return collectionId == null ? "root" : collectionId;
}

// API requires items in "root" collection be persisted with a "null" collection ID
// Also ensure it's parsed as a number
export function canonicalCollectionId(
  collectionId: string | number | null | undefined,
): number | null {
  if (
    collectionId === "root" ||
    collectionId === "tenant" ||
    collectionId === null ||
    collectionId === undefined
  ) {
    return null;
  } else if (typeof collectionId === "number") {
    return collectionId;
  } else {
    return parseInt(collectionId, 10);
  }
}

export function canonicalCollectionIdOrEntityId(
  collectionId: string | number | null | undefined,
): number | string | null {
  if (isBaseEntityID(collectionId)) {
    return collectionId;
  }

  return canonicalCollectionId(collectionId);
}

export function isValidCollectionId(
  collectionId: unknown,
): collectionId is CollectionId {
  if (
    typeof collectionId !== "string" &&
    typeof collectionId !== "number" &&
    collectionId !== null &&
    collectionId !== undefined
  ) {
    return false;
  }
  const id = canonicalCollectionId(collectionId);
  return id === null || typeof id === "number";
}

export const getCollectionName = (
  collection: Pick<Collection, "id" | "name"> | null | undefined,
) => {
  if (isRootCollection(collection)) {
    return t`Our analytics`;
  }
  return collection?.name || t`Untitled collection`;
};

type CollectionWithAncestors = CollectionEssentials &
  Partial<Pick<Collection, "effective_ancestors">>;

export const getCollectionPath = (collection: CollectionWithAncestors) => {
  const ancestors: CollectionEssentials[] =
    collection.effective_ancestors || [];
  const collections = ancestors.concat(collection);
  return collections;
};

export const getCollectionPathAsString = (
  collection: CollectionWithAncestors,
) => {
  const collections = getCollectionPath(collection);
  return collections
    .map((coll) => getCollectionName(coll))
    .join(` ${collectionPathSeparator} `);
};

export const collectionPathSeparator = "/";

export const getCollectionPathAsArray = (collection: Collection): string[] => {
  const parentIds = (collection.location ?? "").split("/").filter(Boolean);
  return [...parentIds, String(collection.id)];
};

type CollectionIconSource = Pick<
  Collection,
  | "authority_level"
  | "personal_owner_id"
  | "is_remote_synced"
  | "is_library_root"
> & {
  id?: CollectionId;
  type?: CollectionItem["type"];
  is_personal?: Collection["is_personal"];
  location?: Collection["location"];
};

function isRootPersonalCollectionIconSource(
  collection: CollectionIconSource,
): boolean {
  return (
    isRootPersonalCollection(collection) ||
    (collection.is_personal === true && collection.location === "/")
  );
}

type GetCollectionIconOpts = {
  tooltip?: "default" | "belonging";
  isTenantUser?: boolean;
  isRemoteSyncEnabled: boolean;
  isRemoteSyncMarkOfficial: boolean;
};

export function getCollectionIcon(
  collection: CollectionIconSource,
  {
    tooltip = "default",
    isTenantUser = false,
    isRemoteSyncEnabled,
    isRemoteSyncMarkOfficial,
  }: GetCollectionIconOpts,
): {
  name: IconName;
  color?: ColorName;
  tooltip?: string;
} {
  if (collection.id === PERSONAL_COLLECTIONS.id) {
    return { name: "group" };
  }

  if (collection.id === DATABASES_COLLECTION.id) {
    return { name: "database" };
  }

  if (collection.type === "trash") {
    return { name: "trash" };
  }

  if (isRootPersonalCollectionIconSource(collection)) {
    return { name: "person" };
  }

  if (
    isSyncedCollection(collection, { isRemoteSyncEnabled }) &&
    !isTenantUser
  ) {
    // tenant users see the normal icon, they don't know what a synced collection is
    return { name: "synced_collection" };
  }

  if (collection.is_library_root && isLibraryRootOrSubCollection(collection)) {
    switch (collection.type) {
      case "library":
        return { name: "repository" };
      case "library-data":
        return { name: "table" };
      case "library-metrics":
        return { name: "metric" };
      case "library-dashboards":
        return { name: "dashboard" };
    }
  }

  const type = getCollectionTypeConfig(collection, {
    isSyncedContentOfficial: isRemoteSyncEnabled && isRemoteSyncMarkOfficial,
  });
  return {
    name: type.icon,
    color: type.color,
    tooltip: type.tooltips?.[tooltip],
  };
}

export function getCollectionType(
  collectionId: Collection["id"] | undefined | null,
  state: State,
) {
  if (collectionId === null || collectionId === "root") {
    return "root";
  }
  if (collectionId === getUserPersonalCollectionId(state)) {
    return "personal";
  }
  return collectionId !== undefined ? "other" : null;
}

export interface CollectionTreeItem extends Collection {
  icon: IconName | IconProps;
  children: CollectionTreeItem[];
  schemaName?: string;
  nonNavigable?: boolean;
}

export function buildCollectionTree(
  collections: Collection[] = [],
  {
    modelFilter,
    isTenantUser = false,
    isRemoteSyncEnabled,
    isRemoteSyncMarkOfficial,
  }: {
    modelFilter?: (model: CollectionContentModel) => boolean;
    isTenantUser?: boolean;
    isRemoteSyncEnabled: boolean;
    isRemoteSyncMarkOfficial: boolean;
  },
): CollectionTreeItem[] {
  return collections.flatMap((collection) => {
    const isPersonalRoot = collection.id === PERSONAL_COLLECTIONS.id;

    const isMatchedByFilter =
      !modelFilter ||
      collection.here?.some(modelFilter) ||
      collection.below?.some(modelFilter);

    if (!isPersonalRoot && !isMatchedByFilter) {
      return [];
    }

    const children = !isRootTrashCollection(collection)
      ? buildCollectionTree(
          collection.children?.filter((child) => !child.archived) || [],
          {
            modelFilter,
            isTenantUser,
            isRemoteSyncEnabled,
            isRemoteSyncMarkOfficial,
          },
        )
      : [];

    if (isPersonalRoot && children.length === 0) {
      return [];
    }

    return {
      ...collection,
      schemaName: collection.originalName || collection.name,
      icon: getCollectionIcon(collection, {
        isTenantUser,
        isRemoteSyncEnabled,
        isRemoteSyncMarkOfficial,
      }),
      children,
    };
  });
}
