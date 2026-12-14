import { useCallback, useMemo } from "react";

import {
  actionApi,
  skipToken,
  snippetApi,
  transformApi,
  useGetCollectionQuery,
  useListCollectionItemsQuery,
} from "metabase/api";
import { listTag } from "metabase/api/tags";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { getUser, getUserPersonalCollectionId } from "metabase/current-user";
import { PLUGIN_AUDIT, PLUGIN_LIBRARY } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import type { Location } from "metabase/router";
import * as Urls from "metabase/urls/collections";
import type {
  Collection,
  CollectionId,
  CollectionItem,
  CollectionType,
} from "metabase-types/api";

import { canonicalCollectionId, isRootTrashCollection } from "./utils";

export type UseInitialCollectionIdProps = {
  collectionId?: Collection["id"] | null;
  location?: Location;
  params?: { collectionId?: Collection["id"]; slug?: string };
  /**
   * When `true`, skips every lookup and returns `null`. Callers that already
   * know the target collection (e.g. the SDK's `targetCollection` prop) use
   * this to avoid an unused `GET /api/collection/root` — a request tenant users
   * get a 403 for (EMB-2107).
   */
  disabled?: boolean;
};

const collectionIdParam = (id: Collection["id"] | undefined | null) =>
  id != null ? { id } : skipToken;

// Picks the collection ID a "create new X" form should default to, given a set of route/prop hints.
export function useInitialCollectionId({
  collectionId,
  location,
  params,
  disabled = false,
}: UseInitialCollectionIdProps = {}): CollectionId | null {
  const { data: fromCollectionId } = useGetCollectionQuery(
    disabled ? skipToken : collectionIdParam(collectionId),
  );
  const { data: fromNavParam } = useGetCollectionQuery(
    disabled ? skipToken : collectionIdParam(params?.collectionId),
  );

  const idFromSlug =
    params?.slug && location && Urls.isCollectionPath(location.pathname)
      ? Urls.extractCollectionId(params.slug)
      : undefined;
  const { data: fromSlug } = useGetCollectionQuery(
    disabled ? skipToken : collectionIdParam(idFromSlug),
  );

  const idFromQuery = Urls.extractCollectionId(
    new URLSearchParams(location?.search).get("collectionId") ?? undefined,
  );
  const { data: fromQuery } = useGetCollectionQuery(
    disabled ? skipToken : collectionIdParam(idFromQuery),
  );

  const personalCollectionId = useSelector(getUserPersonalCollectionId);
  const isAuthenticated = useSelector(getUser) != null;
  const { data: rootCollection } = useGetCollectionQuery(
    !disabled && isAuthenticated ? { id: ROOT_COLLECTION.id } : skipToken,
  );

  return useMemo(() => {
    if (disabled) {
      return null;
    }

    const candidates = [
      fromCollectionId,
      fromNavParam,
      fromSlug,
      fromQuery,
      rootCollection,
    ];

    for (const collection of candidates) {
      if (collection == null || isRootTrashCollection(collection)) {
        continue;
      }
      if (collection.can_write) {
        return canonicalCollectionId(collection.id);
      }
    }
    return canonicalCollectionId(personalCollectionId);
  }, [
    disabled,
    fromCollectionId,
    fromNavParam,
    fromSlug,
    fromQuery,
    rootCollection,
    personalCollectionId,
  ]);
}

export type GetDefaultCollectionIdOptions = {
  /** When `true`, skips the lookup and returns `null`. Defaults to `false`. */
  disabled?: boolean;
};

export const useOSSGetDefaultCollectionId = (
  sourceCollectionId?: CollectionId | null,
  { disabled = false }: GetDefaultCollectionIdOptions = {},
): CollectionId | null => {
  return useInitialCollectionId({
    collectionId: sourceCollectionId ?? undefined,
    disabled,
  });
};

export const useGetDefaultCollectionId = (
  sourceCollectionId?: CollectionId | null,
  options: GetDefaultCollectionIdOptions = {},
): CollectionId | null => {
  if (PLUGIN_AUDIT.useGetDefaultCollectionId) {
    // eslint-disable-next-line react-hooks/rules-of-hooks -- this won't change at runtime, so it's safe
    return PLUGIN_AUDIT.useGetDefaultCollectionId(sourceCollectionId, options);
  }
  // eslint-disable-next-line react-hooks/rules-of-hooks -- this won't change at runtime, so it's safe
  return useOSSGetDefaultCollectionId(sourceCollectionId, options);
};

export function useInvalidateCollectionItems() {
  const dispatch = useDispatch();

  return useCallback(
    (collection: Pick<Collection, "namespace">) => {
      if (collection.namespace === "snippets") {
        dispatch(snippetApi.util.invalidateTags([listTag("snippet")]));
      } else if (collection.namespace === "transforms") {
        dispatch(transformApi.util.invalidateTags([listTag("transform")]));
      } else if (collection.namespace === "data-actions") {
        dispatch(actionApi.util.invalidateTags([listTag("action")]));
      }
    },
    [dispatch],
  );
}

export type UseGetLibraryChildCollectionByTypeOptions = {
  type: CollectionType;
  skip?: boolean;
};

export type UseGetLibraryChildCollectionByTypeResult = {
  data: CollectionItem | undefined;
  isLoading: boolean;
  error: unknown;
};

export function useGetLibraryChildCollectionByType({
  type,
  skip = false,
}: UseGetLibraryChildCollectionByTypeOptions): UseGetLibraryChildCollectionByTypeResult {
  const {
    data: libraryCollection,
    isLoading: isLoadingLibrary,
    error: libraryError,
  } = PLUGIN_LIBRARY.useGetLibraryQuery({
    skip: skip || !PLUGIN_LIBRARY.isEnabled,
  });
  const {
    data: libraryItems,
    isLoading: isLoadingItems,
    error: itemsError,
  } = useListCollectionItemsQuery(
    libraryCollection != null ? { id: libraryCollection.id } : skipToken,
  );
  const data = useMemo(
    () => libraryItems?.data.find((collection) => collection.type === type),
    [libraryItems, type],
  );

  return {
    data,
    isLoading:
      isLoadingLibrary || (libraryCollection != null && isLoadingItems),
    error: libraryError ?? itemsError,
  };
}
