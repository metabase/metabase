import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { NavbarPromoSlot } from "metabase/nav/components/NavbarPromoSlot";
import { Sidebar } from "metabase/nav/components/Sidebar";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";
import { PLUGIN_DATA_APPS, PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsNavbarOpen } from "metabase/selectors/app";
import { getIsRemoteSyncEnabled } from "metabase/settings";
import { Box, Flex } from "metabase/ui";

import { BookmarksSection } from "./BookmarksSection";
import { CollectionsSection } from "./CollectionsSection";
import { DataSection } from "./DataSection";
import { ExternalCollectionsSection } from "./ExternalCollectionsSection";
import { GettingStartedSection } from "./GettingStartedSection";
import { HomeSection } from "./HomeSection";
import { LibrarySection } from "./LibrarySection";
import S from "./MainNavbar.module.css";
import { NavbarErrorView } from "./NavbarErrorView";
import { NavbarLoadingView } from "./NavbarLoadingView";
import { OfficialCollectionsSection } from "./OfficialCollectionsSection";
import { TrashTree } from "./TrashTree";
import { useNavbarData, useNavbarShortcut } from "./hooks";

export function MainNavbar() {
  const isOpen = useSelector(getIsNavbarOpen);
  useNavbarShortcut(isOpen);

  return (
    <Sidebar
      className={S.root}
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
        <NavbarContent />
        <NavbarPromoSlot />
      </Flex>
    </Sidebar>
  );
}

function NavbarContent() {
  const { data, isLoading, isError } = useNavbarData();
  const handleItemSelect = useCloseNavbarOnSmallScreen();
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const hasSyncedCollections =
    PLUGIN_REMOTE_SYNC.isEnabled && isRemoteSyncEnabled;

  if (isError) {
    return <NavbarErrorView />;
  }

  if (isLoading) {
    return <NavbarLoadingView />;
  }

  return (
    <ErrorBoundary>
      <Box flex={1}>
        <HomeSection navbarSelection={data.navbarSelection} />
        <GettingStartedSection
          rootCollections={data.rootCollections}
          canAddData={data.canAddData}
          navbarSelection={data.navbarSelection}
          treeSelection={data.treeSelection}
        />
        <BookmarksSection
          bookmarks={data.bookmarks}
          navbarSelection={data.navbarSelection}
        />
        <ExternalCollectionsSection
          hasExternalCollections={data.hasExternalCollections}
          sharedTenantCollections={data.sharedTenantCollections}
          canCreateSharedCollection={data.canCreateSharedCollection}
          canAccessTenantSpecificCollections={
            data.canAccessTenantSpecificCollections
          }
          treeSelection={data.treeSelection}
        />
        <LibrarySection
          libraryCollections={data.libraryCollections}
          treeSelection={data.treeSelection}
        />
        {hasSyncedCollections && (
          <OfficialCollectionsSection
            rootCollections={data.rootCollections}
            treeSelection={data.treeSelection}
          />
        )}
        <CollectionsSection
          rootCollection={data.rootCollection}
          rootCollections={data.rootCollections}
          sharedTenantCollections={data.sharedTenantCollections}
          hasExternalCollections={data.hasExternalCollections}
          navbarSelection={data.navbarSelection}
          treeSelection={data.treeSelection}
        />
        {PLUGIN_DATA_APPS.isEnabled && (
          <PLUGIN_DATA_APPS.MainNavbarSection
            dataApps={data.dataApps}
            onItemSelect={handleItemSelect}
          />
        )}
        <DataSection
          links={data.dataLinks}
          navbarSelection={data.navbarSelection}
        />
        <TrashTree
          trashCollection={data.trashCollection}
          treeSelection={data.treeSelection}
        />
      </Box>
    </ErrorBoundary>
  );
}
