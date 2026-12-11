import { useCallback, useMemo, useState } from "react";
import { useDeepCompareEffect } from "react-use";

import { skipToken, useGetCollectionQuery } from "metabase/api";
import type { NavbarCollection } from "metabase/nav/types";
import type { CollectionId } from "metabase-types/api";

import { useSelectedItems } from "../hooks";

import type { CollectionTreeExpansion, CollectionTreeSelection } from "./types";
import { getAncestorIds, getSelectedPathIds } from "./utils";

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

export function useCollectionTreeExpansion(
  collections: NavbarCollection[],
  selection: CollectionTreeSelection,
): CollectionTreeExpansion {
  const selectedPathIds = getSelectedPathIds(collections, selection);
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
