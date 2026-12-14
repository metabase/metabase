import { useMemo } from "react";

import type { Collection } from "metabase-types/api";

import type { NavbarCollection } from "../types";
import { SidebarSection } from "../../SidebarSection";
import {
  CollectionTree,
  type CollectionTreeSelection,
} from "../CollectionTree";
import type { NavbarCollection } from "../types";

type TrashTreeProps = {
  trashCollection: Collection | undefined;
  treeSelection: CollectionTreeSelection;
};

export function TrashTree({ trashCollection, treeSelection }: TrashTreeProps) {
  const collections = useMemo<NavbarCollection[]>(
    () =>
      trashCollection
        ? [{ ...trashCollection, id: "trash", children: [] }]
        : [],
    [trashCollection],
  );

  if (collections.length === 0) {
    return null;
  }

  return (
    <SidebarSection>
      <CollectionTree collections={collections} treeSelection={treeSelection} />
    </SidebarSection>
  );
}
