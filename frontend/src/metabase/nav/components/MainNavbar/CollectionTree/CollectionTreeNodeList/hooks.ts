import { useDebouncedCallback } from "@mantine/hooks";
import { useCallback } from "react";

import { collectionApi } from "metabase/api";

import type { NavbarCollection } from "../../types";
import { getChildCollectionsRequest } from "../../utils";

const PREFETCH_DELAY_MS = 100;
const PREFETCH_MAX_AGE_SECONDS = 60;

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
