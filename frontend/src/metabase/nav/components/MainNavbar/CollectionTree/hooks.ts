import { useCallback, useMemo, useState } from "react";
import { useDeepCompareEffect } from "react-use";

import type { CollectionId } from "metabase-types/api";

import type { CollectionTreeSelection, NavbarCollection } from "../types";

import type { CollectionTreeExpansion } from "./types";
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
