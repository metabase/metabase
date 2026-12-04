import { useMemo } from "react";

import { skipToken, useGetCollectionQuery } from "metabase/api";
import type { CollectionTreeItem } from "metabase/common/collections/utils";
import { getCollectionIcon } from "metabase/common/collections/utils";
import { Tree } from "metabase/common/components/tree";
import {
  getIsTenantUser,
  getUserCanWriteToCollections,
} from "metabase/current-user";
import { SidebarSection } from "metabase/nav/components/Sidebar";
import { SidebarCollectionLink } from "metabase/nav/components/SidebarItems";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";
import { useSelector } from "metabase/redux";

import { useSelectedItems } from "../hooks";

export function TrashTree() {
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const isTenantUser = useSelector(getIsTenantUser);
  const selectedItems = useSelectedItems();
  const handleItemSelect = useCloseNavbarOnSmallScreen();
  const { data: trashCollection } = useGetCollectionQuery(
    canWriteToCollections ? { id: "trash" } : skipToken,
  );

  const trashTree = useMemo<CollectionTreeItem[]>(
    () =>
      trashCollection
        ? [
            {
              ...trashCollection,
              id: "trash",
              icon: getCollectionIcon(trashCollection, { isTenantUser }),
              children: [],
            },
          ]
        : [],
    [trashCollection, isTenantUser],
  );

  if (trashTree.length === 0) {
    return null;
  }

  return (
    <SidebarSection>
      <Tree
        data={trashTree}
        selectedId={selectedItems.collection?.id}
        onSelect={handleItemSelect}
        TreeNode={SidebarCollectionLink}
        role="tree"
      />
    </SidebarSection>
  );
}
