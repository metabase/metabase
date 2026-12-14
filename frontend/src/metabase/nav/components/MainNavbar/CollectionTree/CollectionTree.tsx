import type { CollectionTreeSelection, NavbarCollection } from "../types";

import { CollectionTreeNodeList } from "./CollectionTreeNodeList";
import { useCollectionTreeExpansion } from "./hooks";

type CollectionTreeProps = {
  collections: NavbarCollection[];
  treeSelection: CollectionTreeSelection;
  "aria-label"?: string;
};

export function CollectionTree({
  collections,
  treeSelection,
  "aria-label": ariaLabel,
}: CollectionTreeProps) {
  const expansion = useCollectionTreeExpansion(collections, treeSelection);

  if (collections.length === 0) {
    return null;
  }

  return (
    <CollectionTreeNodeList
      collections={collections}
      depth={0}
      treeSelection={treeSelection}
      expansion={expansion}
      role="tree"
      aria-label={ariaLabel}
    />
  );
}
