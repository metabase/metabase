import { useMemo } from "react";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import type { NavbarCollection } from "metabase/nav/types";
import { PLUGIN_LIBRARY } from "metabase/plugins";

import { isVisibleCollection } from "../CollectionTree";
import { getChildCollectionsRequest } from "../utils";

import { getLibraryTree } from "./utils";

export function useLibraryTree(): NavbarCollection[] {
  const { data: libraryCollection } = PLUGIN_LIBRARY.useGetLibraryCollection();
  const { data } = useListCollectionItemsQuery(
    libraryCollection != null && isVisibleCollection(libraryCollection)
      ? getChildCollectionsRequest(libraryCollection)
      : skipToken,
  );

  return useMemo(() => getLibraryTree(data?.data ?? []), [data]);
}
