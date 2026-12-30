import { useCallback } from "react";

import { useSkeletonMemory } from "metabase/common/components/Skeletons";
import type { SkeletonMemoryStore } from "metabase/utils/skeleton-memory";
import type {
  Collection,
  CollectionId,
  CollectionItem,
} from "metabase-types/api";

import {
  COLLECTION_HEADER_SKETCH_SCHEMA,
  COLLECTION_ITEM_SKETCHES_SCHEMA,
} from "./schemas";
import type { CollectionHeaderSketch, CollectionItemSketch } from "./types";
import { toCollectionHeaderSketch, toCollectionItemSketches } from "./utils";

const MAX_REMEMBERED_COLLECTIONS = 50;

const COLLECTION_HEADER_MEMORY: SkeletonMemoryStore<CollectionHeaderSketch> = {
  name: "collection-headers",
  maxEntries: MAX_REMEMBERED_COLLECTIONS,
  schema: COLLECTION_HEADER_SKETCH_SCHEMA,
};

const COLLECTION_ITEMS_MEMORY: SkeletonMemoryStore<CollectionItemSketch[]> = {
  name: "collection-items",
  maxEntries: MAX_REMEMBERED_COLLECTIONS,
  schema: COLLECTION_ITEM_SKETCHES_SCHEMA,
};

const COLLECTION_PINNED_MEMORY: SkeletonMemoryStore<CollectionItemSketch[]> = {
  name: "collection-pinned-items",
  maxEntries: MAX_REMEMBERED_COLLECTIONS,
  schema: COLLECTION_ITEM_SKETCHES_SCHEMA,
};

type UseCollectionHeaderSketchResult = {
  /** The header as this user last saw it, if they have seen it. */
  headerSketch: CollectionHeaderSketch | undefined;
  /** Remembers the header for the next visit. Only its layout is kept. */
  rememberHeader: (collection: Collection, isEditable: boolean) => void;
};

/**
 * Lets the collection page's skeleton draw the collection's header as it last
 * looked.
 */
export function useCollectionHeaderSketch(
  collectionId: CollectionId | undefined,
): UseCollectionHeaderSketchResult {
  const { remembered, remember } = useSkeletonMemory(
    COLLECTION_HEADER_MEMORY,
    collectionId,
  );

  const rememberHeader = useCallback(
    (collection: Collection, isEditable: boolean) =>
      remember(toCollectionHeaderSketch(collection, isEditable)),
    [remember],
  );

  return { headerSketch: remembered, rememberHeader };
}

type UseCollectionItemSketchesResult = {
  /** The collection's first page of items as this user last saw it, if they have. */
  itemSketches: CollectionItemSketch[] | undefined;
  /** Remembers the items for the next visit. Only their layout is kept. */
  rememberItems: (items: CollectionItem[]) => void;
};

/**
 * Lets a skeleton of the collection's items draw the rows as they last
 * looked.
 */
export function useCollectionItemSketches(
  collectionId: CollectionId | undefined,
): UseCollectionItemSketchesResult {
  const { remembered, remember } = useSkeletonMemory(
    COLLECTION_ITEMS_MEMORY,
    collectionId,
  );

  const rememberItems = useCallback(
    (items: CollectionItem[]) => remember(toCollectionItemSketches(items)),
    [remember],
  );

  return { itemSketches: remembered, rememberItems };
}

type UsePinnedItemSketchesResult = {
  /** The collection's pinned items as this user last saw them, if they have. */
  pinnedSketches: CollectionItemSketch[] | undefined;
  /** Remembers the pinned items for the next visit. Only their layout is kept. */
  rememberPinned: (items: CollectionItem[]) => void;
};

/**
 * Lets a skeleton of the collection's pinned items draw the cards as they last
 * looked.
 */
export function usePinnedItemSketches(
  collectionId: CollectionId | undefined,
): UsePinnedItemSketchesResult {
  const { remembered, remember } = useSkeletonMemory(
    COLLECTION_PINNED_MEMORY,
    collectionId,
  );

  const rememberPinned = useCallback(
    (items: CollectionItem[]) => remember(toCollectionItemSketches(items)),
    [remember],
  );

  return { pinnedSketches: remembered, rememberPinned };
}
