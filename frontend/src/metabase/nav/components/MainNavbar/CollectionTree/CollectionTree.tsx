import type { NavbarCollection } from "metabase/nav/types";

import { CollectionTreeNodeList } from "./CollectionTreeNodeList";
import { useCollectionTreeSelection } from "./hooks";

type CollectionTreeProps = {
  collections: NavbarCollection[];
  "aria-label"?: string;
};

export function CollectionTree({
  collections,
  "aria-label": ariaLabel,
}: CollectionTreeProps) {
  const selection = useCollectionTreeSelection();

  if (collections.length === 0) {
    return null;
  }

  return (
    <CollectionTreeNodeList
      collections={collections}
      depth={0}
      selection={selection}
      role="tree"
      aria-label={ariaLabel}
    />
  );
}
