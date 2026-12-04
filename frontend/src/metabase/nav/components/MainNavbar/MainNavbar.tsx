import { useCallback } from "react";
import { match } from "ts-pattern";

import {
  useGetCollectionQuery,
  useListBookmarksQuery,
  useListDatabasesQuery,
} from "metabase/api";
import type { CollectionTreeItem } from "metabase/common/collections/utils";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { Tree } from "metabase/common/components/tree";
import {
  getIsTenantUser,
  getUserCanWriteToCollections,
} from "metabase/current-user";
import { NavbarPromoSlot } from "metabase/nav/components/NavbarPromoSlot";
import { Sidebar, SidebarSection } from "metabase/nav/components/Sidebar";
import { SidebarCollectionLink } from "metabase/nav/components/SidebarItems";
import { PLUGIN_DATA_APPS, PLUGIN_TENANTS } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import { closeNavbar } from "metabase/redux/app";
import type { StoreDashboard } from "metabase/redux/store";
import { getIsNavbarOpen } from "metabase/selectors/app";
import {
  getCanAccessOnboardingPage,
  getIsNewInstance,
} from "metabase/selectors/onboarding";
import { Box, Divider, Flex } from "metabase/ui";
import { isSmallScreen } from "metabase/utils/dom";
import type { Collection } from "metabase-types/api";

import { BookmarksTab } from "./BookmarksTab";
import { CollectionsTab } from "./CollectionsTab";
import { DataTab } from "./DataTab";
import { GettingStartedTab } from "./GettingStartedTab";
import S from "./MainNavbar.module.css";
import { NavbarErrorView } from "./NavbarErrorView";
import { NavbarLoadingView } from "./NavbarLoadingView";
import { NavbarTabList } from "./NavbarTabList";
import { NAVBAR_TAB_PANEL_ID } from "./constants";
import {
  useDataLinks,
  useNavbarCollections,
  useNavbarShortcut,
  useSelectedItems,
  useSelectedNavbarTab,
} from "./hooks";
import type { SelectedItems } from "./types";
import {
  getNavbarTabElementId,
  getNavbarTabs,
  getTrashTreeItem,
  hasAnyDataLink,
  isCollectionsTab,
} from "./utils";

type MainNavbarProps = {
  dashboard: StoreDashboard | undefined;
};

export function MainNavbar({ dashboard }: MainNavbarProps) {
  const isOpen = useSelector(getIsNavbarOpen);
  const selectedItems = useSelectedItems(dashboard);
  const dispatch = useDispatch();
  useNavbarShortcut(isOpen);

  const handleItemSelect = useCallback(() => {
    if (isSmallScreen()) {
      dispatch(closeNavbar());
    }
  }, [dispatch]);

  return (
    <Sidebar
      isOpen={isOpen}
      side="left"
      aria-hidden={!isOpen}
      data-testid="main-navbar-root"
      data-element-id="navbar-root"
    >
      <Flex
        component="nav"
        className={S.nav}
        direction="column"
        pt="sm"
        h="100%"
      >
        <MainNavbarTabs
          selectedItems={selectedItems}
          onItemSelect={handleItemSelect}
        />
        <NavbarPromoSlot />
      </Flex>
    </Sidebar>
  );
}

type MainNavbarTabsProps = {
  selectedItems: SelectedItems;
  onItemSelect: () => void;
};

function MainNavbarTabs({ selectedItems, onItemSelect }: MainNavbarTabsProps) {
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const {
    data: databasesResponse,
    isLoading: isLoadingDatabases,
    error: databasesError,
  } = useListDatabasesQuery();
  const {
    data: trashCollection,
    isLoading: isLoadingTrash,
    error: trashError,
  } = useGetCollectionQuery({ id: "trash" }, { skip: !canWriteToCollections });

  if (databasesError || trashError) {
    return <NavbarErrorView />;
  }

  if (isLoadingDatabases || isLoadingTrash) {
    return <NavbarLoadingView />;
  }

  return (
    <ErrorBoundary>
      <LoadedMainNavbarTabs
        hasDataAccess={(databasesResponse?.data.length ?? 0) > 0}
        trashCollection={trashCollection}
        selectedItems={selectedItems}
        onItemSelect={onItemSelect}
      />
    </ErrorBoundary>
  );
}

type LoadedMainNavbarTabsProps = {
  hasDataAccess: boolean;
  trashCollection: Collection | undefined;
  selectedItems: SelectedItems;
  onItemSelect: () => void;
};

function LoadedMainNavbarTabs({
  hasDataAccess,
  trashCollection,
  selectedItems,
  onItemSelect,
}: LoadedMainNavbarTabsProps) {
  const isTenantUser = useSelector(getIsTenantUser);
  const isNewInstance = useSelector(getIsNewInstance);
  const canAccessOnboarding = useSelector(getCanAccessOnboardingPage);
  const tenantData = PLUGIN_TENANTS.useTenantMainNavbarData();
  const { collections, examplesCollection, libraryTree } = useNavbarCollections(
    {
      sharedTenantCollections: tenantData.sharedTenantCollections,
    },
  );
  const { data: bookmarks = [] } = useListBookmarksQuery();
  const dataLinks = useDataLinks({ hasDataAccess });
  const isDataAppsTabVisible = PLUGIN_DATA_APPS.useIsMainNavbarSectionVisible();

  const tabs = getNavbarTabs({
    hasGettingStarted: isNewInstance && canAccessOnboarding,
    hasExternalCollections: tenantData.showExternalCollectionsSection,
    hasDataApps: PLUGIN_DATA_APPS.isEnabled && isDataAppsTabVisible,
    hasData: hasAnyDataLink(dataLinks) || libraryTree.length > 0,
    hasBookmarks: bookmarks.length > 0,
  });
  const { selectedTabId, selectTab } = useSelectedNavbarTab(tabs);
  const trashTreeItem =
    isCollectionsTab(selectedTabId) && trashCollection
      ? getTrashTreeItem(trashCollection, isTenantUser)
      : undefined;

  const tabPanel = match(selectedTabId)
    .with("getting-started", () => (
      <GettingStartedTab
        examplesCollection={examplesCollection}
        selectedItems={selectedItems}
        onItemSelect={onItemSelect}
      />
    ))
    .with("collections", () => (
      <CollectionsTab
        collections={collections}
        selectedItems={selectedItems}
        onItemSelect={onItemSelect}
      />
    ))
    .with("external-collections", () => (
      <PLUGIN_TENANTS.MainNavSharedCollections
        canAccessTenantSpecificCollections={
          tenantData.canAccessTenantSpecificCollections
        }
        canCreateSharedCollection={tenantData.canCreateSharedCollection}
        sharedTenantCollections={tenantData.sharedTenantCollections}
      />
    ))
    .with("data-apps", () => (
      <PLUGIN_DATA_APPS.MainNavbarSection onItemSelect={onItemSelect} />
    ))
    .with("data", () => (
      <DataTab
        links={dataLinks}
        libraryTree={libraryTree}
        selectedItems={selectedItems}
        onItemSelect={onItemSelect}
      />
    ))
    .with("bookmarks", () => (
      <BookmarksTab
        bookmarks={bookmarks}
        selectedItems={selectedItems}
        onItemSelect={onItemSelect}
      />
    ))
    .exhaustive();

  return (
    <Flex direction="column" flex={1}>
      <Box flex="1 0 auto">
        <SidebarSection mb="md">
          <NavbarTabList
            tabs={tabs}
            selectedTabId={selectedTabId}
            onSelect={selectTab}
          />
        </SidebarSection>
        <Divider />
        <Box
          role="tabpanel"
          id={NAVBAR_TAB_PANEL_ID}
          aria-labelledby={getNavbarTabElementId(selectedTabId)}
          mt="md"
          mb="lg"
          px="lg"
        >
          <ErrorBoundary key={selectedTabId}>{tabPanel}</ErrorBoundary>
        </Box>
      </Box>
      {trashTreeItem && (
        <TrashTree
          trashTreeItem={trashTreeItem}
          selectedItems={selectedItems}
          onItemSelect={onItemSelect}
        />
      )}
    </Flex>
  );
}

type TrashTreeProps = {
  trashTreeItem: CollectionTreeItem;
  selectedItems: SelectedItems;
  onItemSelect: () => void;
};

function TrashTree({
  trashTreeItem,
  selectedItems,
  onItemSelect,
}: TrashTreeProps) {
  return (
    <SidebarSection>
      <ErrorBoundary>
        <Tree
          data={[trashTreeItem]}
          selectedId={selectedItems.collection?.id}
          onSelect={onItemSelect}
          TreeNode={SidebarCollectionLink}
          role="tree"
        />
      </ErrorBoundary>
    </SidebarSection>
  );
}
