import { useEffect, useMemo } from "react";

import {
  skipToken,
  useGetCardQuery,
  useGetCollectionQuery,
  useListCollectionItemsQuery,
  useListDatabasesQuery,
} from "metabase/api";
import { isLibraryCollection } from "metabase/common/collections/utils";
import {
  canAccessSettings,
  getIsTenantUser,
  getUserCanWriteToCollections,
  getUserIsAdmin,
} from "metabase/current-user";
import { getCanUploadToDatabase } from "metabase/nav/components/AddDataModal";
import { PLUGIN_TENANTS } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import { closeNavbar, openNavbar } from "metabase/redux/app";
import { useLocation, useParams } from "metabase/router";
import { useSetting } from "metabase/settings";
import { isWithinIframe } from "metabase/utils/iframe";
import type { CollectionId, CollectionItem } from "metabase-types/api";

import {
  ROOT_COLLECTIONS_REQUEST,
  SHARED_TENANT_ROOT_COLLECTIONS_REQUEST,
} from "./constants";
import {
  getCurrentDashboardCollectionId,
  getCurrentDashboardId,
  getHasModelEntityType,
  getHasTableEntityType,
  getIsCurrentDashboardArchived,
} from "./selectors";
import type { DataLinks, SelectedEntity, SelectedItems } from "./types";
import { getSelectedEntityIds, getSelectedItems } from "./utils";

export function useNavbarShortcut(isOpen: boolean) {
  const dispatch = useDispatch();

  useEffect(() => {
    const handleKeyDown = (event: KeyboardEvent) => {
      const isShortcut = event.key === "." && (event.ctrlKey || event.metaKey);
      if (isShortcut) {
        dispatch(isOpen ? closeNavbar() : openNavbar());
      }
    };

    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [isOpen, dispatch]);
}

export function useNavbarLoadingState() {
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const isTenantsActive = useIsTenantsActive();
  const databases = useListDatabasesQuery(undefined, {
    selectFromResult: ({ isLoading, isError }) => ({ isLoading, isError }),
  });
  const trash = useGetCollectionQuery(
    canWriteToCollections ? { id: "trash" } : skipToken,
    { selectFromResult: ({ isLoading, isError }) => ({ isLoading, isError }) },
  );
  const rootCollections = useListCollectionItemsQuery(
    ROOT_COLLECTIONS_REQUEST,
    { selectFromResult: ({ isLoading, isError }) => ({ isLoading, isError }) },
  );
  const sharedTenantCollections = useListCollectionItemsQuery(
    isTenantsActive ? SHARED_TENANT_ROOT_COLLECTIONS_REQUEST : skipToken,
    { selectFromResult: ({ isLoading, isError }) => ({ isLoading, isError }) },
  );

  return {
    isLoading:
      databases.isLoading ||
      trash.isLoading ||
      rootCollections.isLoading ||
      sharedTenantCollections.isLoading,
    isError:
      databases.isError ||
      trash.isError ||
      rootCollections.isError ||
      sharedTenantCollections.isError,
  };
}

export function useSelectedItems(): SelectedItems {
  const { pathname } = useLocation();
  const { slug, cardId: cardIdParam } = useParams();
  const params = useMemo(
    () => ({ slug, cardId: cardIdParam }),
    [slug, cardIdParam],
  );
  const { cardId, collectionId } = getSelectedEntityIds(pathname, params);
  const card = useSelectedCard(cardId);
  const dashboard = useSelectedDashboard();
  const { isCollectionArchived } = useGetCollectionQuery(
    collectionId != null ? { id: collectionId } : skipToken,
    {
      selectFromResult: ({ currentData }) => ({
        isCollectionArchived: currentData?.archived ?? false,
      }),
    },
  );

  return useMemo(
    () =>
      getSelectedItems({
        pathname,
        params,
        card,
        dashboard,
        isCollectionArchived,
      }),
    [pathname, params, card, dashboard, isCollectionArchived],
  );
}

function useSelectedCard(
  cardId: number | undefined,
): SelectedEntity | undefined {
  const { isLoaded, collectionId, isArchived } = useGetCardQuery(
    cardId != null ? { id: cardId } : skipToken,
    {
      selectFromResult: ({ currentData }) => ({
        isLoaded: currentData != null,
        collectionId: currentData?.collection_id,
        isArchived: currentData?.archived ?? false,
      }),
    },
  );

  return useMemo(
    () =>
      cardId != null && isLoaded
        ? { id: cardId, collectionId, isArchived }
        : undefined,
    [cardId, isLoaded, collectionId, isArchived],
  );
}

function useSelectedDashboard(): SelectedEntity | undefined {
  const id = useSelector(getCurrentDashboardId);
  const collectionId = useSelector(getCurrentDashboardCollectionId);
  const isArchived = useSelector(getIsCurrentDashboardArchived);

  return useMemo(
    () => (id != null ? { id, collectionId, isArchived } : undefined),
    [id, collectionId, isArchived],
  );
}

export function useLibraryCollectionId(): CollectionId | undefined {
  const { libraryCollectionId } = useListCollectionItemsQuery(
    ROOT_COLLECTIONS_REQUEST,
    {
      selectFromResult: ({ data }) => ({
        libraryCollectionId: data?.data.find((collection) =>
          isLibraryCollection(collection),
        )?.id,
      }),
    },
  );
  return libraryCollectionId;
}

export function useCanAddData(): boolean {
  const canManageUploads = useSelector(canAccessSettings);
  const { canUploadToDatabase } = useListDatabasesQuery(undefined, {
    selectFromResult: ({ data }) => ({
      canUploadToDatabase: getCanUploadToDatabase(data?.data),
    }),
  });

  return canUploadToDatabase || canManageUploads;
}

export function useDataLinks(): DataLinks {
  const canAddData = useCanAddData();
  const hasTableEntityType = useSelector(getHasTableEntityType);
  const hasModelEntityType = useSelector(getHasModelEntityType);
  const { hasDataAccess } = useListDatabasesQuery(undefined, {
    selectFromResult: ({ data }) => ({
      hasDataAccess: (data?.data.length ?? 0) > 0,
    }),
  });
  const isEmbeddingIframe = isWithinIframe();

  return {
    hasDatabasesLink:
      hasDataAccess && (!isEmbeddingIframe || hasTableEntityType),
    hasModelsLink: !isEmbeddingIframe || hasModelEntityType,
    hasMetricsLink: !isEmbeddingIframe,
    hasAddDataButton: canAddData && !isEmbeddingIframe,
  };
}

export function useIsTenantsActive(): boolean {
  const useTenants = useSetting("use-tenants");
  return PLUGIN_TENANTS.isEnabled && useTenants;
}

export function useSharedTenantCollections(): CollectionItem[] | undefined {
  const isTenantsActive = useIsTenantsActive();
  const { data } = useListCollectionItemsQuery(
    isTenantsActive ? SHARED_TENANT_ROOT_COLLECTIONS_REQUEST : skipToken,
  );
  return data?.data;
}

export function useCanCreateSharedCollection(): {
  canCreateSharedCollection: boolean;
  isLoading: boolean;
} {
  const isTenantsActive = useIsTenantsActive();
  const isTenantUser = useSelector(getIsTenantUser);
  return useGetCollectionQuery(
    isTenantsActive && !isTenantUser
      ? { id: "root", namespace: "shared-tenant-collection" }
      : skipToken,
    {
      selectFromResult: ({ data, isLoading }) => ({
        canCreateSharedCollection: data?.can_write ?? false,
        isLoading,
      }),
    },
  );
}

export function useCanAccessTenantSpecificCollections(): {
  canAccessTenantSpecificCollections: boolean;
  isLoading: boolean;
} {
  const isTenantsActive = useIsTenantsActive();
  const isTenantUser = useSelector(getIsTenantUser);
  const isAdmin = useSelector(getUserIsAdmin);
  const { hasRoot, isLoading } = useGetCollectionQuery(
    isTenantsActive && !isTenantUser && !isAdmin
      ? { id: "root", namespace: "tenant-specific" }
      : skipToken,
    {
      selectFromResult: ({ data, isLoading }) => ({
        hasRoot: data != null,
        isLoading,
      }),
    },
  );
  return { canAccessTenantSpecificCollections: isAdmin || hasRoot, isLoading };
}

export function useHasExternalCollections(): boolean {
  const isTenantsActive = useIsTenantsActive();
  const isTenantUser = useSelector(getIsTenantUser);
  const sharedCollection = useCanCreateSharedCollection();
  const tenantSpecificCollections = useCanAccessTenantSpecificCollections();
  const { hasSharedCollections } = useListCollectionItemsQuery(
    isTenantsActive ? SHARED_TENANT_ROOT_COLLECTIONS_REQUEST : skipToken,
    {
      selectFromResult: ({ data }) => ({
        hasSharedCollections: (data?.data.length ?? 0) > 0,
      }),
    },
  );

  return (
    isTenantsActive &&
    !isTenantUser &&
    (hasSharedCollections ||
      sharedCollection.canCreateSharedCollection ||
      tenantSpecificCollections.canAccessTenantSpecificCollections)
  );
}
