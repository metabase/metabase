import { useMemo } from "react";

import { SidebarSection } from "metabase/nav/components/Sidebar";
import type { NavbarCollection } from "metabase/nav/types";
import type { Collection } from "metabase-types/api";

import {
  CollectionTree,
  type CollectionTreeSelection,
} from "../CollectionTree";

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
