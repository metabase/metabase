import { useCallback, useEffect, useMemo, useState } from "react";

import {
  skipToken,
  useGetCardQuery,
  useGetCollectionQuery,
  useListBookmarksQuery,
  useListCollectionsTreeQuery,
  useListDatabasesQuery,
} from "metabase/api";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type { CollectionTreeItem } from "metabase/common/collections/utils";
import {
  buildCollectionTree,
  currentUserPersonalCollections,
  getCollectionIcon,
  nonPersonalOrArchivedCollection,
} from "metabase/common/collections/utils";
import {
  canAccessSettings,
  getIsTenantUser,
  getUserCanWriteToCollections,
  getUserId,
  getUserIsAdmin,
} from "metabase/current-user";
import { getCanUploadToDatabase } from "metabase/nav/components/AddDataModal";
import { PLUGIN_DATA_APPS, PLUGIN_TENANTS } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import { closeNavbar, openNavbar } from "metabase/redux/app";
import { useLocation, useParams } from "metabase/router";
import {
  getCanAccessOnboardingPage,
  getIsNewInstance,
} from "metabase/selectors/onboarding";
import { useSetting, useUserSetting } from "metabase/settings";
import { isWithinIframe } from "metabase/utils/iframe";
import type { Collection } from "metabase-types/api";

import {
  DEFAULT_NAVBAR_TAB_ID,
  NAVBAR_COLLECTIONS_REQUEST,
  SHARED_TENANT_COLLECTIONS_REQUEST,
} from "./constants";
import {
  getCurrentDashboardCollectionId,
  getCurrentDashboardId,
  getHasModelEntityType,
  getHasTableEntityType,
  getIsCurrentDashboardArchived,
} from "./selectors";
import type {
  DataLinks,
  NavbarTab,
  NavbarTabId,
  SelectedEntity,
  SelectedItems,
} from "./types";
import {
  getLibraryTree,
  getNavbarTabs,
  getSelectedEntityIds,
  getSelectedItems,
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

export function useNavbarLoadingState() {
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const databases = useListDatabasesQuery(undefined, {
    selectFromResult: ({ isLoading, isError }) => ({ isLoading, isError }),
  });
  const trash = useGetCollectionQuery(
    canWriteToCollections ? { id: "trash" } : skipToken,
    { selectFromResult: ({ isLoading, isError }) => ({ isLoading, isError }) },
  );

  return {
    isLoading: databases.isLoading || trash.isLoading,
    isError: databases.isError || trash.isError,
  };
}

export function useNavbarTabs(): NavbarTab[] {
  const isNewInstance = useSelector(getIsNewInstance);
  const canAccessOnboarding = useSelector(getCanAccessOnboardingPage);
  const hasExternalCollections = useIsExternalCollectionsTabVisible();
  const hasDataApps = PLUGIN_DATA_APPS.useIsMainNavbarTabVisible();
  const { hasDatabasesLink, hasModelsLink, hasMetricsLink } = useDataLinks();
  const hasLibrary = useHasLibrary();
  const { hasBookmarks } = useListBookmarksQuery(undefined, {
    selectFromResult: ({ data }) => ({ hasBookmarks: (data?.length ?? 0) > 0 }),
  });
  const hasData =
    hasDatabasesLink || hasModelsLink || hasMetricsLink || hasLibrary;

  return useMemo(
    () =>
      getNavbarTabs({
        hasGettingStarted: isNewInstance && canAccessOnboarding,
        hasExternalCollections,
        hasDataApps,
        hasData,
        hasBookmarks,
      }),
    [
      isNewInstance,
      canAccessOnboarding,
      hasExternalCollections,
      hasDataApps,
      hasData,
      hasBookmarks,
    ],
  );
}

export function useSelectedNavbarTab(tabs: NavbarTab[]) {
  const [storedTabId, setStoredTabId] = useUserSetting("selected-tab-in-nav", {
    shouldDebounce: false,
  });
  const [clickedTabId, setClickedTabId] = useState(storedTabId);
  const selectedTabId =
    tabs.find((tab) => tab.id === clickedTabId)?.id ?? DEFAULT_NAVBAR_TAB_ID;

  const selectTab = useCallback(
    (tabId: NavbarTabId) => {
      setClickedTabId(tabId);
      setStoredTabId(tabId);
    },
    [setStoredTabId],
  );

  return { selectedTabId, selectTab };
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

export function useNavbarCollectionTree(): CollectionTreeItem[] {
  const userId = useSelector(getUserId);
  const isTenantUser = useSelector(getIsTenantUser);
  const { data: rootCollection } = useGetCollectionQuery({
    id: ROOT_COLLECTION.id,
  });
  const { data: collections = [] } = useListCollectionsTreeQuery(
    NAVBAR_COLLECTIONS_REQUEST,
  );

  return useMemo(() => {
    const tree = buildCollectionTree(
      [
        ...(userId != null
          ? currentUserPersonalCollections(collections, userId)
          : []),
        ...collections.filter(nonPersonalOrArchivedCollection),
      ],
      { isTenantUser },
    );

    if (!rootCollection) {
      return tree;
    }

    const rootTreeItem: CollectionTreeItem = {
      ...rootCollection,
      icon: getCollectionIcon(rootCollection, { isTenantUser }),
      children: [],
    };
    return [rootTreeItem, ...tree];
  }, [collections, rootCollection, userId, isTenantUser]);
}

function useHasLibrary(): boolean {
  const { hasLibrary } = useListCollectionsTreeQuery(
    NAVBAR_COLLECTIONS_REQUEST,
    {
      selectFromResult: ({ data }) => ({
        hasLibrary: getLibraryTree(buildCollectionTree(data)).length > 0,
      }),
    },
  );

  return hasLibrary;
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

export function useSharedTenantCollections(): Collection[] | undefined {
  const isTenantsActive = useIsTenantsActive();
  const { data } = useListCollectionsTreeQuery(
    isTenantsActive ? SHARED_TENANT_COLLECTIONS_REQUEST : skipToken,
  );
  return data;
}

export function useCanCreateSharedCollection(): boolean {
  const isTenantsActive = useIsTenantsActive();
  const isTenantUser = useSelector(getIsTenantUser);
  const { canWrite } = useGetCollectionQuery(
    isTenantsActive && !isTenantUser
      ? { id: "root", namespace: "shared-tenant-collection" }
      : skipToken,
    {
      selectFromResult: ({ data }) => ({ canWrite: data?.can_write ?? false }),
    },
  );
  return canWrite;
}

export function useCanAccessTenantSpecificCollections(): boolean {
  const isTenantsActive = useIsTenantsActive();
  const isTenantUser = useSelector(getIsTenantUser);
  const isAdmin = useSelector(getUserIsAdmin);
  const { hasRoot } = useGetCollectionQuery(
    isTenantsActive && !isTenantUser && !isAdmin
      ? { id: "root", namespace: "tenant-specific" }
      : skipToken,
    { selectFromResult: ({ data }) => ({ hasRoot: data != null }) },
  );
  return isAdmin || hasRoot;
}

function useIsExternalCollectionsTabVisible(): boolean {
  const isTenantsActive = useIsTenantsActive();
  const isTenantUser = useSelector(getIsTenantUser);
  const canCreateSharedCollection = useCanCreateSharedCollection();
  const canAccessTenantSpecificCollections =
    useCanAccessTenantSpecificCollections();
  const { hasSharedCollections } = useListCollectionsTreeQuery(
    isTenantsActive ? SHARED_TENANT_COLLECTIONS_REQUEST : skipToken,
    {
      selectFromResult: ({ data }) => ({
        hasSharedCollections: (data?.length ?? 0) > 0,
      }),
    },
  );

  return (
    isTenantsActive &&
    !isTenantUser &&
    (hasSharedCollections ||
      canCreateSharedCollection ||
      canAccessTenantSpecificCollections)
  );
}
