import type { Collection, CollectionType } from "metabase-types/api";

/** PROTOTYPE: where something is in the "Add" side panel: a collection, or the top of its section */
export type FolderKey = number | "root";

export const ROOT_FOLDER = "root";

export type Folder = { id: number; name: string };

type TreeCollection = Pick<Collection, "id" | "name" | "location" | "type">;

export type CollectionTree<Item> = {
  getItems: (key: FolderKey) => Item[];
  /** The collections right under `key` that have an item somewhere inside them */
  getFolders: (key: FolderKey) => Folder[];
  /** The collections from the top of the section down to `key`, which is the last one */
  getPath: (key: FolderKey) => Folder[];
  hasFolder: (key: FolderKey) => boolean;
};

const byName = (a: { name: string }, b: { name: string }) =>
  a.name.localeCompare(b.name);

const getLocationIds = (location: string | null | undefined) =>
  (location ?? "").split("/").filter(Boolean).map(Number);

/**
 * PROTOTYPE: the items of one section of the "Add" side panel, by collection, with only the
 * collections that lead to an item. A collection of `liftedType` isn't a folder: what is in it
 * is at the top of the section, the way the library's "Metrics" collection is the "Metrics"
 * section. An item in a collection that isn't listed is at the top too.
 */
export function buildCollectionTree<Item extends { name: string }>({
  items,
  collections,
  getCollectionId,
  liftedType,
}: {
  items: Item[];
  collections: TreeCollection[];
  getCollectionId: (item: Item) => Collection["id"] | null | undefined;
  liftedType?: CollectionType;
}): CollectionTree<Item> {
  const collectionsById = new Map<number, TreeCollection>();
  collections.forEach((collection) => {
    if (typeof collection.id === "number") {
      collectionsById.set(collection.id, collection);
    }
  });

  const toKey = (id: Collection["id"] | null | undefined): FolderKey => {
    const collection = typeof id === "number" ? collectionsById.get(id) : null;
    const isFolder =
      collection != null &&
      (liftedType == null || collection.type !== liftedType);
    return isFolder && typeof id === "number" ? id : ROOT_FOLDER;
  };

  const getParentKey = (collection: TreeCollection): FolderKey => {
    // the nearest collection above it that is listed: one may be hidden from the user
    const parentId = getLocationIds(collection.location)
      .reverse()
      .find((id) => collectionsById.has(id));
    return toKey(parentId);
  };

  const itemsByKey = new Map<FolderKey, Item[]>();
  items.forEach((item) => {
    const key = toKey(getCollectionId(item));
    itemsByKey.set(key, [...(itemsByKey.get(key) ?? []), item]);
  });

  const parentKeys = new Map<number, FolderKey>();
  collectionsById.forEach((collection, id) => {
    if (toKey(id) !== ROOT_FOLDER) {
      parentKeys.set(id, getParentKey(collection));
    }
  });

  const getPathIds = (key: FolderKey): number[] => {
    const path: number[] = [];
    let current = key;
    while (current !== ROOT_FOLDER && !path.includes(current)) {
      path.unshift(current);
      current = parentKeys.get(current) ?? ROOT_FOLDER;
    }
    return path;
  };

  const usedIds = new Set(
    [...itemsByKey.keys()].flatMap((key) => getPathIds(key)),
  );
  const toFolder = (id: number): Folder => ({
    id,
    name: collectionsById.get(id)?.name ?? "",
  });
  const foldersByKey = new Map<FolderKey, Folder[]>();
  usedIds.forEach((id) => {
    const parentKey = parentKeys.get(id) ?? ROOT_FOLDER;
    foldersByKey.set(parentKey, [
      ...(foldersByKey.get(parentKey) ?? []),
      toFolder(id),
    ]);
  });

  return {
    getItems: (key) => [...(itemsByKey.get(key) ?? [])].sort(byName),
    getFolders: (key) => [...(foldersByKey.get(key) ?? [])].sort(byName),
    getPath: (key) => getPathIds(key).map(toFolder),
    hasFolder: (key) => key === ROOT_FOLDER || usedIds.has(key),
  };
}
