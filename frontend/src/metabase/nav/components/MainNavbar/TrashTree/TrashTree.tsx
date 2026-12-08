import { useMemo } from "react";

import { skipToken, useGetCollectionQuery } from "metabase/api";
import { getUserCanWriteToCollections } from "metabase/current-user";
import { SidebarSection } from "metabase/nav/components/Sidebar";
import type { NavbarCollection } from "metabase/nav/types";
import { useSelector } from "metabase/redux";

import { CollectionTree } from "../CollectionTree";

export function TrashTree() {
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const { data: trashCollection } = useGetCollectionQuery(
    canWriteToCollections ? { id: "trash" } : skipToken,
  );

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
      <CollectionTree collections={collections} />
    </SidebarSection>
  );
}
