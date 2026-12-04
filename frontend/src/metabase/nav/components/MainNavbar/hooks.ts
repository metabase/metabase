import { useCallback, useEffect, useMemo, useState } from "react";

import {
  skipToken,
  useGetCardQuery,
  useGetCollectionQuery,
  useListCollectionsTreeQuery,
} from "metabase/api";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { getIsTenantUser, getUser } from "metabase/current-user";
import { useQuestionFromCard } from "metabase/metadata-store";
import { useAddDataState } from "metabase/nav/components/AddDataModal";
import { PLUGIN_TENANTS } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import { closeNavbar, openNavbar } from "metabase/redux/app";
import { getEntityTypes } from "metabase/redux/embedding-data-picker";
import { useLocation, useParams } from "metabase/router";
import { useSetting, useUserSetting } from "metabase/settings";
import { isWithinIframe } from "metabase/utils/iframe";
import type { Collection } from "metabase-types/api";

import { getCurrentDashboard } from "./selectors";
import type {
  DataLinks,
  NavbarCollections,
  NavbarTab,
  NavbarTabId,
  SelectedItems,
} from "./types";
import {
  getExamplesCollection,
  getLibraryTree,
  getNavbarCollectionTree,
  getRegularCollections,
  getSelectedCardId,
  getSelectedCollectionId,
  getSelectedItems,
  getSelectedNavbarTabId,
} from "./utils";

/**
 * Whether to offer the "Add data" entry points in the navbar. Shares
 * `useAddDataState` with the modal it opens so the two cannot disagree.
 */
export function useCanAddData() {
  // No separate admin term: `canManageUploads` is `canAccessSettings`, which
  // admins always pass.
  const { canUploadToDatabase, canManageUploads } = useAddDataState();

  return canUploadToDatabase || canManageUploads;
}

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

export function useSelectedItems(): SelectedItems {
  const { pathname } = useLocation();
  const params = useParams();
  const dashboard = useSelector(getCurrentDashboard);
  const cardId = getSelectedCardId(pathname, params);
  const collectionId = getSelectedCollectionId(pathname, params);
  const { currentData: card } = useGetCardQuery(
    cardId != null ? { id: cardId } : skipToken,
  );
  const { currentData: collection } = useGetCollectionQuery(
    collectionId != null ? { id: collectionId } : skipToken,
  );
  const question = useQuestionFromCard(card);

  return useMemo(
    () =>
      getSelectedItems({ pathname, params, question, dashboard, collection }),
    [pathname, params, question, dashboard, collection],
  );
}

type UseNavbarCollectionsOpts = {
  sharedTenantCollections: Collection[] | undefined;
};

export function useNavbarCollections({
  sharedTenantCollections,
}: UseNavbarCollectionsOpts): NavbarCollections {
  const currentUser = useSelector(getUser);
  const isTenantUser = useSelector(getIsTenantUser);
  const useTenants = useSetting("use-tenants");
  const { data: rootCollection } = useGetCollectionQuery({
    id: ROOT_COLLECTION.id,
  });
  const { data: collections = [] } = useListCollectionsTreeQuery({
    "exclude-other-user-collections": true,
    "exclude-archived": true,
    "include-library": true,
  });

  return useMemo(() => {
    if (!currentUser) {
      return {
        collections: [],
        examplesCollection: undefined,
        libraryTree: [],
      };
    }

    const tree = getNavbarCollectionTree({
      collections,
      rootCollection,
      currentUser,
      isTenantUser,
    });
    const regularCollections = getRegularCollections(tree);

    return {
      collections:
        useTenants && isTenantUser
          ? PLUGIN_TENANTS.getFlattenedCollectionsForNavbar({
              currentUser,
              sharedTenantCollections,
              regularCollections,
            })
          : regularCollections,
      examplesCollection: getExamplesCollection(tree),
      libraryTree: getLibraryTree(tree),
    };
  }, [
    collections,
    rootCollection,
    currentUser,
    isTenantUser,
    useTenants,
    sharedTenantCollections,
  ]);
}

type UseDataLinksOpts = {
  hasDataAccess: boolean;
};

export function useDataLinks({ hasDataAccess }: UseDataLinksOpts): DataLinks {
  const canAddData = useCanAddData();
  const entityTypes = useSelector(getEntityTypes);
  const isEmbeddingIframe = isWithinIframe();

  return {
    hasDatabasesLink:
      hasDataAccess && (!isEmbeddingIframe || entityTypes.includes("table")),
    hasModelsLink: !isEmbeddingIframe || entityTypes.includes("model"),
    hasMetricsLink: !isEmbeddingIframe,
    hasAddDataButton: canAddData && !isEmbeddingIframe,
  };
}

export function useSelectedNavbarTab(tabs: NavbarTab[]) {
  const [storedTabId, setStoredTabId] = useUserSetting("selected-tab-in-nav", {
    shouldDebounce: false,
  });
  const [clickedTabId, setClickedTabId] = useState(storedTabId);

  const selectTab = useCallback(
    (tabId: NavbarTabId) => {
      setClickedTabId(tabId);
      setStoredTabId(tabId);
    },
    [setStoredTabId],
  );

  return {
    selectedTabId: getSelectedNavbarTabId(tabs, clickedTabId),
    selectTab,
  };
}
