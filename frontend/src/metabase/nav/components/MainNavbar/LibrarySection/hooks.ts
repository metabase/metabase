import { useMemo } from "react";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import {
  isLibraryRootOrSubCollection,
  isLibrarySubCollection,
} from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";

import { isVisibleCollection } from "../CollectionTree";
import { ROOT_COLLECTIONS_REQUEST } from "../constants";
import { getChildCollectionsRequest } from "../utils";

import { getLibraryTree } from "./utils";

export function useLibraryTree(): NavbarCollection[] {
  const { data: rootItems } = useListCollectionItemsQuery(
    ROOT_COLLECTIONS_REQUEST,
  );
  const rootLibraryCollections = useMemo(
    () =>
      (rootItems?.data ?? []).filter((collection) =>
        isLibraryRootOrSubCollection(collection),
      ),
    [rootItems],
  );
  const libraryCollection = rootLibraryCollections.find(
    (collection) => !isLibrarySubCollection(collection),
  );
  const { data: libraryItems } = useListCollectionItemsQuery(
    libraryCollection != null && isVisibleCollection(libraryCollection)
      ? getChildCollectionsRequest(libraryCollection)
      : skipToken,
  );

  return useMemo(
    () =>
      getLibraryTree(
        libraryCollection != null
          ? (libraryItems?.data ?? [])
          : rootLibraryCollections,
      ),
    [libraryCollection, libraryItems, rootLibraryCollections],
  );
}
