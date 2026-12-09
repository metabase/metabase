import { useDebouncedCallback } from "@mantine/hooks";
import { useCallback, useMemo, useState } from "react";
import { useDeepCompareEffect } from "react-use";

import { collectionApi } from "metabase/api";
import type { NavbarCollection } from "metabase/nav/types";
import type { CollectionId } from "metabase-types/api";

import { getChildCollectionsRequest } from "../utils";

import { PREFETCH_DELAY_MS, PREFETCH_MAX_AGE_SECONDS } from "./constants";
import type { CollectionTreeExpansion, CollectionTreeSelection } from "./types";
import { getSelectedPathIds } from "./utils";

export function useCollectionTreeExpansion(
  collections: NavbarCollection[],
  treeSelection: CollectionTreeSelection,
): CollectionTreeExpansion {
  const selectedPathIds = getSelectedPathIds(collections, treeSelection);
  const [expandedIds, setExpandedIds] = useState<ReadonlySet<CollectionId>>(
    () => new Set(selectedPathIds),
  );

  useDeepCompareEffect(() => {
    setExpandedIds((ids) =>
      selectedPathIds.every((id) => ids.has(id))
        ? ids
        : new Set([...ids, ...selectedPathIds]),
    );
  }, [selectedPathIds]);

  const handleToggleExpand = useCallback((id: CollectionId) => {
    setExpandedIds((ids) => {
      const nextIds = new Set(ids);
      if (nextIds.has(id)) {
        nextIds.delete(id);
      } else {
        nextIds.add(id);
      }
      return nextIds;
    });
  }, []);

  return useMemo(
    () => ({ expandedIds, onToggleExpand: handleToggleExpand }),
    [expandedIds, handleToggleExpand],
  );
}

type UseChildCollectionsPrefetchOpts = {
  collection: NavbarCollection;
  isEnabled: boolean;
};

type UseChildCollectionsPrefetchResult = {
  handlePointerEnter: () => void;
  handlePointerLeave: () => void;
};

export function useChildCollectionsPrefetch({
  collection,
  isEnabled,
}: UseChildCollectionsPrefetchOpts): UseChildCollectionsPrefetchResult {
  const prefetch = collectionApi.usePrefetch("listCollectionItems", {
    ifOlderThan: PREFETCH_MAX_AGE_SECONDS,
  });
  const debouncedPrefetch = useDebouncedCallback(prefetch, PREFETCH_DELAY_MS);

  const handlePointerEnter = useCallback(() => {
    if (isEnabled) {
      debouncedPrefetch(getChildCollectionsRequest(collection));
    }
  }, [collection, isEnabled, debouncedPrefetch]);

  const handlePointerLeave = useCallback(() => {
    debouncedPrefetch.cancel();
  }, [debouncedPrefetch]);

  return { handlePointerEnter, handlePointerLeave };
}
