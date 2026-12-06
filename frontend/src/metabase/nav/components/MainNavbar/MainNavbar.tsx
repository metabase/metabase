import { match } from "ts-pattern";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { NavbarPromoSlot } from "metabase/nav/components/NavbarPromoSlot";
import { Sidebar, SidebarSection } from "metabase/nav/components/Sidebar";
import { PLUGIN_DATA_APPS } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsNavbarOpen } from "metabase/selectors/app";
import { Box, Divider, Flex } from "metabase/ui";

import { BookmarksTab } from "./BookmarksTab";
import { CollectionsTab } from "./CollectionsTab";
import { DataTab } from "./DataTab";
import { ExternalCollectionsTab } from "./ExternalCollectionsTab";
import { GettingStartedTab } from "./GettingStartedTab";
import S from "./MainNavbar.module.css";
import { NavbarErrorView } from "./NavbarErrorView";
import { NavbarLoadingView } from "./NavbarLoadingView";
import { NavbarTabList } from "./NavbarTabList";
import { OfficialCollectionsTab } from "./OfficialCollectionsTab";
import { TrashTree } from "./TrashTree";
import { NAVBAR_TAB_PANEL_ID } from "./constants";
import {
  useNavbarLoadingState,
  useNavbarShortcut,
  useNavbarTabs,
  useSelectedNavbarTab,
} from "./hooks";
import type { NavbarTab, NavbarTabId } from "./types";
import { getNavbarTabElementId } from "./utils";

export function MainNavbar() {
  const isOpen = useSelector(getIsNavbarOpen);
  useNavbarShortcut(isOpen);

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
        <NavbarContent />
        <NavbarPromoSlot />
      </Flex>
    </Sidebar>
  );
}

function NavbarContent() {
  const { isLoading, isError } = useNavbarLoadingState();
  const { tabs, isLoading: isTabsLoading } = useNavbarTabs();

  if (isError) {
    return <NavbarErrorView />;
  }

  if (isLoading || isTabsLoading) {
    return <NavbarLoadingView />;
  }

  return (
    <ErrorBoundary>
      <NavbarTabs tabs={tabs} />
    </ErrorBoundary>
  );
}

type NavbarTabsProps = {
  tabs: NavbarTab[];
};

function NavbarTabs({ tabs }: NavbarTabsProps) {
  const { selectedTabId, selectTab } = useSelectedNavbarTab(tabs);
  const hasTrash =
    selectedTabId === "official-collections" ||
    selectedTabId === "collections" ||
    selectedTabId === "external-collections";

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
          data-testid="main-navbar-tab-panel"
          aria-labelledby={getNavbarTabElementId(selectedTabId)}
          mt="md"
          mb="lg"
          px="lg"
        >
          <ErrorBoundary key={selectedTabId}>
            <NavbarTabPanel tabId={selectedTabId} />
          </ErrorBoundary>
        </Box>
      </Box>
      {hasTrash && (
        <ErrorBoundary>
          <TrashTree />
        </ErrorBoundary>
      )}
    </Flex>
  );
}

type NavbarTabPanelProps = {
  tabId: NavbarTabId;
};

function NavbarTabPanel({ tabId }: NavbarTabPanelProps) {
  return match(tabId)
    .with("getting-started", () => <GettingStartedTab />)
    .with("official-collections", () => <OfficialCollectionsTab />)
    .with("collections", () => <CollectionsTab />)
    .with("external-collections", () => <ExternalCollectionsTab />)
    .with("data-apps", () => <PLUGIN_DATA_APPS.MainNavbarTab />)
    .with("data", () => <DataTab />)
    .with("bookmarks", () => <BookmarksTab />)
    .exhaustive();
}
