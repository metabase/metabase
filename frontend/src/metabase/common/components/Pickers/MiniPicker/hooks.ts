import { match } from "ts-pattern";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import { PLUGIN_LIBRARY } from "metabase/plugins";
import type { CollectionItem, LibraryCollection } from "metabase-types/api";

export type UseGetResolvedLibraryCollectionResult = {
  data: LibraryCollection | CollectionItem | undefined;
  isLoading: boolean;
};

export function useGetResolvedLibraryCollection(): UseGetResolvedLibraryCollectionResult {
  const { data: libraryCollection, isLoading: isLoadingCollection } =
    PLUGIN_LIBRARY.useGetLibraryQuery({ skip: !PLUGIN_LIBRARY.isEnabled });

  const hasStuff = Boolean(
    libraryCollection &&
    (libraryCollection?.below?.length || libraryCollection?.here?.length),
  );
  const { data: libraryItems, isLoading: isLoadingItems } =
    useListCollectionItemsQuery(
      libraryCollection && hasStuff ? { id: libraryCollection.id } : skipToken,
    );

  const subcollectionsWithStuff =
    libraryItems?.data.filter(
      (item) =>
        item.model === "collection" &&
        item.type !== "library-dashboards" &&
        (item.here?.length || item.below?.length),
    ) ?? [];

  const showableLibrary = match({ subcollectionsWithStuff, hasStuff })
    .when(
      ({ subcollectionsWithStuff }) => subcollectionsWithStuff?.length === 1,
      () => subcollectionsWithStuff[0],
    )
    .when(
      ({ subcollectionsWithStuff }) => subcollectionsWithStuff.length > 1,
      () => libraryCollection,
    )
    .otherwise(() => undefined);

  return {
    isLoading: isLoadingCollection || isLoadingItems,
    data: showableLibrary,
  };
}
