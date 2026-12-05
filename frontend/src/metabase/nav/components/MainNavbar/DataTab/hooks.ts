import { useMemo } from "react";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import type { NavbarCollection } from "metabase/nav/types";

import { useLibraryCollectionId } from "../hooks";
import { getChildCollectionsRequest } from "../utils";

import { getLibraryTree } from "./utils";

export function useLibraryTree(): NavbarCollection[] {
  const libraryCollectionId = useLibraryCollectionId();
  const { data } = useListCollectionItemsQuery(
    libraryCollectionId != null
      ? getChildCollectionsRequest(libraryCollectionId)
      : skipToken,
  );

  return useMemo(() => getLibraryTree(data?.data ?? []), [data]);
}
