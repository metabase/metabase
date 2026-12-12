import type { NavbarCollection } from "metabase/nav/types";

import { CollectionTreeNodeList } from "./CollectionTreeNodeList";
import { useCollectionTreeExpansion } from "./hooks";
import type { CollectionTreeSelection } from "./types";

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
