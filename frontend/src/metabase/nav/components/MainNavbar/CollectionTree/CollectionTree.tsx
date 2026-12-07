import type { NavbarCollection } from "metabase/nav/types";

import { CollectionTreeNodeList } from "./CollectionTreeNodeList";
import {
  useCollectionTreeExpansion,
  useCollectionTreeSelection,
} from "./hooks";

type CollectionTreeProps = {
  collections: NavbarCollection[];
  "aria-label"?: string;
};

export function CollectionTree({
  collections,
  "aria-label": ariaLabel,
}: CollectionTreeProps) {
  const selection = useCollectionTreeSelection();
  const expansion = useCollectionTreeExpansion(collections, selection);

  if (collections.length === 0) {
    return null;
  }

  return (
    <CollectionTreeNodeList
      collections={collections}
      depth={0}
      selection={selection}
      expansion={expansion}
      role="tree"
      aria-label={ariaLabel}
    />
  );
}
