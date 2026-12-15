import { useCallback, useEffect, useMemo, useState } from "react";

import {
  collectionApi,
  skipToken,
  useGetCardQuery,
  useGetCollectionQuery,
  useListBookmarksQuery,
  useListCollectionItemsQuery,
  useListDatabasesQuery,
} from "metabase/api";
import {
  canAccessSettings,
  getIsTenantUser,
  getUserCanWriteToCollections,
  getUserIsAdmin,
} from "metabase/current-user";
import { PLUGIN_DATA_APPS, PLUGIN_TENANTS } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import { closeNavbar, openNavbar } from "metabase/redux/app";
import type { State } from "metabase/redux/store";
import { useLocation, useParams } from "metabase/router";
import { useSetting } from "metabase/settings";
import { isSmallScreen } from "metabase/utils/dom";
import { is403Error } from "metabase/utils/errors";
import { isWithinIframe } from "metabase/utils/iframe";
import type {
  Bookmark,
  Collection,
  CollectionId,
  CollectionItem,
  DataApp,
  ListCollectionItemsRequest,
} from "metabase-types/api";

import { getCanUploadToDatabase } from "../../utils";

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
import type {
  CollectionTreeSelection,
  DataLinks,
  NavbarSelection,
  SelectedEntity,
} from "./types";
import {
  getAncestorChildCollectionsRequests,
  getAncestorIds,
  getDataLinks,
  getLibraryChildCollectionsRequest,
  getLibraryCollection,
  getNavbarSelection,
  getSelectedEntityIds,
} from "./utils";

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

export function useCloseNavbarOnSmallScreen() {
  const dispatch = useDispatch();

  return useCallback(() => {
    if (isSmallScreen()) {
      dispatch(closeNavbar());
    }
  }, [dispatch]);
}

type NavbarData = {
  navbarSelection: NavbarSelection;
  treeSelection: CollectionTreeSelection;
  bookmarks: Bookmark[];
  rootCollection: Collection | undefined;
  rootCollections: CollectionItem[];
  libraryCollections: CollectionItem[];
  sharedTenantCollections: CollectionItem[];
  trashCollection: Collection | undefined;
  dataApps: DataApp[];
  dataLinks: DataLinks;
  canAddData: boolean;
  canCreateSharedCollection: boolean;
  canAccessTenantSpecificCollections: boolean;
  hasExternalCollections: boolean;
};

type UseNavbarDataResult = {
  data: NavbarData;
  isLoading: boolean;
  isError: boolean;
};

export function useNavbarData(): UseNavbarDataResult {
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const canManageUploads = useSelector(canAccessSettings);
  const isAdmin = useSelector(getUserIsAdmin);
  const isTenantUser = useSelector(getIsTenantUser);
  const hasTableEntityType = useSelector(getHasTableEntityType);
  const hasModelEntityType = useSelector(getHasModelEntityType);
  const isTenantsActive = useIsTenantsActive();
  const { pathname } = useLocation();
  const { slug, cardId: cardIdParam } = useParams();
  const params = useMemo(
    () => ({ slug, cardId: cardIdParam }),
    [slug, cardIdParam],
  );
  const { cardId, collectionId } = getSelectedEntityIds(pathname, params);
  const dashboard = useSelectedDashboard();

  const {
    data: databases,
    error: databasesError,
    isLoading: isLoadingDatabases,
  } = useListDatabasesQuery();
  const {
    data: trashCollection,
    error: trashCollectionError,
    isLoading: isLoadingTrashCollection,
  } = useGetCollectionQuery(
    canWriteToCollections ? { id: "trash" } : skipToken,
  );
  const {
    data: rootCollection,
    error: rootCollectionError,
    isLoading: isLoadingRootCollection,
  } = useGetCollectionQuery({ id: "root" });
  const {
    data: rootCollections,
    error: rootCollectionsError,
    isLoading: isLoadingRootCollections,
  } = useListCollectionItemsQuery(ROOT_COLLECTIONS_REQUEST);
  const {
    data: libraryCollections,
    error: libraryCollectionsError,
    isLoading: isLoadingLibraryCollections,
  } = useListCollectionItemsQuery(
    getLibraryChildCollectionsRequest(
      getLibraryCollection(rootCollections?.data ?? []),
    ),
  );
  const {
    data: sharedTenantCollections,
    error: sharedTenantCollectionsError,
    isLoading: isLoadingSharedTenantCollections,
  } = useListCollectionItemsQuery(
    isTenantsActive ? SHARED_TENANT_ROOT_COLLECTIONS_REQUEST : skipToken,
  );
  const {
    data: sharedTenantRootCollection,
    error: sharedTenantRootCollectionError,
    isLoading: isLoadingSharedTenantRootCollection,
  } = useGetCollectionQuery(
    isTenantsActive && !isTenantUser
      ? { id: "root", namespace: "shared-tenant-collection" }
      : skipToken,
  );
  const {
    data: tenantSpecificRootCollection,
    error: tenantSpecificRootCollectionError,
    isLoading: isLoadingTenantSpecificRootCollection,
  } = useGetCollectionQuery(
    isTenantsActive && !isTenantUser && !isAdmin
      ? { id: "root", namespace: "tenant-specific" }
      : skipToken,
  );
  const {
    data: bookmarks,
    error: bookmarksError,
    isLoading: isLoadingBookmarks,
  } = useListBookmarksQuery();
  const {
    data: dataApps,
    error: dataAppsError,
    isLoading: isLoadingDataApps,
  } = PLUGIN_DATA_APPS.useDataApps({ skip: !PLUGIN_DATA_APPS.isEnabled });
  const { currentData: selectedCard, isLoading: isLoadingSelectedCard } =
    useGetCardQuery(cardId != null ? { id: cardId } : skipToken);
  const {
    currentData: selectedCollection,
    isLoading: isLoadingSelectedCollection,
  } = useGetCollectionQuery(
    collectionId != null ? { id: collectionId } : skipToken,
  );

  const navbarSelection = useMemo(
    () =>
      getNavbarSelection({
        pathname,
        params,
        card:
          cardId != null && selectedCard != null
            ? {
                id: cardId,
                collectionId: selectedCard.collection_id,
                isArchived: selectedCard.archived,
              }
            : undefined,
        dashboard,
        isCollectionArchived: selectedCollection?.archived ?? false,
      }),
    [pathname, params, cardId, selectedCard, dashboard, selectedCollection],
  );
  const { treeSelection, isLoading: isLoadingTreeSelection } = useTreeSelection(
    navbarSelection.collection?.id,
  );

  const isLoadingAny =
    isLoadingDatabases ||
    isLoadingTrashCollection ||
    isLoadingRootCollection ||
    isLoadingRootCollections ||
    isLoadingLibraryCollections ||
    isLoadingSharedTenantCollections ||
    isLoadingSharedTenantRootCollection ||
    isLoadingTenantSpecificRootCollection ||
    isLoadingBookmarks ||
    isLoadingDataApps ||
    isLoadingSelectedCard ||
    isLoadingSelectedCollection ||
    isLoadingTreeSelection;
  const [hasLoaded, setHasLoaded] = useState(false);
  useEffect(() => {
    if (!isLoadingAny) {
      setHasLoaded(true);
    }
  }, [isLoadingAny]);

  const isError =
    databasesError != null ||
    trashCollectionError != null ||
    isFailedAccessCheck(rootCollectionError) ||
    rootCollectionsError != null ||
    libraryCollectionsError != null ||
    sharedTenantCollectionsError != null ||
    isFailedAccessCheck(sharedTenantRootCollectionError) ||
    isFailedAccessCheck(tenantSpecificRootCollectionError) ||
    bookmarksError != null ||
    dataAppsError != null;

  const canAddData =
    getCanUploadToDatabase(databases?.data) || canManageUploads;
  const canCreateSharedCollection =
    sharedTenantRootCollection?.can_write ?? false;
  const canAccessTenantSpecificCollections =
    isAdmin || tenantSpecificRootCollection != null;
  const sharedTenantCollectionItems = sharedTenantCollections?.data ?? [];

  return {
    data: {
      navbarSelection,
      treeSelection,
      bookmarks: bookmarks ?? [],
      rootCollection,
      rootCollections: rootCollections?.data ?? [],
      libraryCollections: libraryCollections?.data ?? [],
      sharedTenantCollections: sharedTenantCollectionItems,
      trashCollection,
      dataApps: dataApps ?? [],
      dataLinks: getDataLinks({
        hasDataAccess: (databases?.data.length ?? 0) > 0,
        canAddData,
        isEmbeddingIframe: isWithinIframe(),
        hasTableEntityType,
        hasModelEntityType,
      }),
      canAddData,
      canCreateSharedCollection,
      canAccessTenantSpecificCollections,
      hasExternalCollections:
        isTenantsActive &&
        !isTenantUser &&
        (sharedTenantCollectionItems.length > 0 ||
          canCreateSharedCollection ||
          canAccessTenantSpecificCollections),
    },
    isLoading: isLoadingAny && !hasLoaded,
    isError,
  };
}

function isFailedAccessCheck(error: unknown): boolean {
  return error != null && !is403Error(error);
}

type UseTreeSelectionResult = {
  treeSelection: CollectionTreeSelection;
  isLoading: boolean;
};

function useTreeSelection(
  selectedId: CollectionId | undefined,
): UseTreeSelectionResult {
  const {
    currentData: selectedCollection,
    isLoading: isLoadingSelectedCollection,
  } = useGetCollectionQuery(
    typeof selectedId === "number" ? { id: selectedId } : skipToken,
  );
  const ancestorChildCollectionsRequests = useMemo(
    () => getAncestorChildCollectionsRequests(selectedCollection),
    [selectedCollection],
  );
  const isLoadingAncestorChildCollections = useCollectionItemsPrefetch(
    ancestorChildCollectionsRequests,
  );
  const treeSelection = useMemo(
    () => ({
      selectedId,
      ancestorIds: getAncestorIds(selectedCollection?.effective_location),
    }),
    [selectedId, selectedCollection],
  );

  return {
    treeSelection,
    isLoading: isLoadingSelectedCollection || isLoadingAncestorChildCollections,
  };
}

function useCollectionItemsPrefetch(
  requests: ListCollectionItemsRequest[],
): boolean {
  const dispatch = useDispatch();
  const selectors = useMemo(
    () =>
      requests.map((request) =>
        collectionApi.endpoints.listCollectionItems.select(request),
      ),
    [requests],
  );

  useEffect(() => {
    const subscriptions = requests.map((request) =>
      dispatch(collectionApi.endpoints.listCollectionItems.initiate(request)),
    );
    return () => {
      subscriptions.forEach((subscription) => subscription.unsubscribe());
    };
  }, [dispatch, requests]);

  return useSelector((state: State) =>
    selectors.some((selectCollectionItems) => {
      const { isUninitialized, isLoading } = selectCollectionItems(state);
      return isUninitialized || isLoading;
    }),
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

export function useIsTenantsActive(): boolean {
  const useTenants = useSetting("use-tenants");
  return PLUGIN_TENANTS.isEnabled && useTenants;
}
