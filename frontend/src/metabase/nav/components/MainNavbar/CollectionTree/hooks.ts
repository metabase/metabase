import { useMemo } from "react";

import { skipToken, useGetCollectionQuery } from "metabase/api";

import { useSelectedItems } from "../hooks";

import type { CollectionTreeSelection } from "./types";
import { getAncestorIds } from "./utils";

export function useCollectionTreeSelection(): CollectionTreeSelection {
  const selectedItems = useSelectedItems();
  const selectedId = selectedItems.collection?.id;
  const { effectiveLocation } = useGetCollectionQuery(
    typeof selectedId === "number" ? { id: selectedId } : skipToken,
    {
      selectFromResult: ({ currentData }) => ({
        effectiveLocation: currentData?.effective_location,
      }),
    },
  );

  return useMemo(
    () => ({ selectedId, ancestorIds: getAncestorIds(effectiveLocation) }),
    [selectedId, effectiveLocation],
  );
}
