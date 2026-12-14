import cx from "classnames";
import type { ReactNode } from "react";
import { t } from "ttag";

import { MetabotAppBarButton } from "metabase/metabot/components/MetabotAppBarButton";
import { useUserMetabotPermissions } from "metabase/metabot/hooks";
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import type { DetailViewState } from "metabase/redux/store";
import { Box, Flex } from "metabase/ui";
import type { CollectionId, SearchResult } from "metabase-types/api";

import { APP_BAR_HEIGHT } from "../../../constants";
import { AppSwitcher } from "../../AppSwitcher";
import { SearchBar } from "../../search/SearchBar";
import { SearchButton } from "../../search/SearchButton";
import AppBarS from "../AppBar.module.css";
import { AppBarInfo } from "../AppBarInfo";
import { AppBarLogo } from "../AppBarLogo";
import { AppBarToggle } from "../AppBarToggle";

import S from "./AppBarDesktop.module.css";
import { NewItemButton } from "./NewItemButton";

type AppBarDesktopProps = {
  detailView: DetailViewState | null;
  collectionId?: CollectionId;
  collectionBreadcrumbs?: ReactNode;
  questionLineage?: ReactNode;
  isNavBarOpen?: boolean;
  isNavBarEnabled?: boolean;
  isMetabotVisible?: boolean;
  isDocumentSidebarOpen?: boolean;
  isLogoVisible?: boolean;
  isSearchVisible?: boolean;
  isEmbeddingIframe?: boolean;
  isNewButtonVisible?: boolean;
  isAppSwitcherVisible?: boolean;
  isCollectionPathVisible?: boolean;
  isQuestionLineageVisible?: boolean;
  isMetricsViewer?: boolean;
  isGitSyncVisible?: boolean;
  onSearchItemSelect?: (result: SearchResult) => void;
  onToggleNavbar: () => void;
  onOpenNavbar: () => void;
};

export function AppBarDesktop({
  detailView,
  collectionId,
  collectionBreadcrumbs,
  questionLineage,
  isNavBarOpen,
  isNavBarEnabled,
  isMetabotVisible,
  isDocumentSidebarOpen,
  isLogoVisible,
  isSearchVisible,
  isEmbeddingIframe,
  isNewButtonVisible,
  isAppSwitcherVisible,
  isCollectionPathVisible,
  isQuestionLineageVisible,
  isMetricsViewer,
  isGitSyncVisible,
  onSearchItemSelect,
  onToggleNavbar,
  onOpenNavbar,
}: AppBarDesktopProps) {
  const isNavBarVisible = isNavBarOpen && isNavBarEnabled;
  const isInfoVisible = !isNavBarVisible || isQuestionLineageVisible;

  return (
    <Flex
      className={cx(AppBarS.navBar, AppBarS.withTransition, {
        [AppBarS.withBorder]:
          isNavBarVisible ||
          isMetabotVisible ||
          isDocumentSidebarOpen ||
          isMetricsViewer,
      })}
      align="center"
      gap="lg"
      h={APP_BAR_HEIGHT}
      pl="1.325rem"
      pr="lg"
      bg="background_page-primary"
    >
      <Flex align="center" miw="5rem" flex="1 1 auto">
        <AppBarToggle
          isNavBarEnabled={isNavBarEnabled}
          isNavBarOpen={isNavBarOpen}
          onToggleClick={onToggleNavbar}
        />
        <AppBarLogo
          isLogoVisible={isLogoVisible}
          isNavBarEnabled={isNavBarEnabled}
          isGitSyncVisible={isGitSyncVisible}
          onLogoClick={onOpenNavbar}
        />
        <PLUGIN_REMOTE_SYNC.AppBarControls />
        <Flex
          className={cx(S.fade, { [S.hidden]: !isInfoVisible })}
          opacity={isInfoVisible ? 1 : 0}
          miw={0}
        >
          <AppBarInfo
            detailView={detailView}
            collectionBreadcrumbs={collectionBreadcrumbs}
            questionLineage={questionLineage}
            isQuestionLineageVisible={isQuestionLineageVisible}
            isCollectionPathVisible={isCollectionPathVisible}
          />
        </Flex>
      </Flex>
      <AppBarDesktopActions
        collectionId={collectionId}
        isSearchVisible={isSearchVisible}
        isEmbeddingIframe={isEmbeddingIframe}
        isNewButtonVisible={isNewButtonVisible}
        isAppSwitcherVisible={isAppSwitcherVisible}
        onSearchItemSelect={onSearchItemSelect}
      />
    </Flex>
  );
}

type AppBarDesktopActionsProps = {
  collectionId?: CollectionId;
  isSearchVisible?: boolean;
  isEmbeddingIframe?: boolean;
  isNewButtonVisible?: boolean;
  isAppSwitcherVisible?: boolean;
  onSearchItemSelect?: (result: SearchResult) => void;
};

function AppBarDesktopActions({
  collectionId,
  isSearchVisible,
  isEmbeddingIframe,
  isNewButtonVisible,
  isAppSwitcherVisible,
  onSearchItemSelect,
}: AppBarDesktopActionsProps) {
  const { hasMetabotAccess } = useUserMetabotPermissions();
  if (
    !isSearchVisible &&
    !isNewButtonVisible &&
    !isAppSwitcherVisible &&
    !hasMetabotAccess
  ) {
    return null;
  }
  return (
    <Flex
      align="center"
      gap="sm"
      justify="flex-end"
      maw="32.5rem"
      flex="1 1 auto"
    >
      {isSearchVisible &&
        (isEmbeddingIframe ? (
          <SearchBar onSearchItemSelect={onSearchItemSelect} />
        ) : (
          <SearchButton mr="lg" />
        ))}
      {isNewButtonVisible && <NewItemButton collectionId={collectionId} />}
      <MetabotAppBarButton />
      {isAppSwitcherVisible && (
        <Box c="text-primary" aria-label={t`Settings menu`}>
          <AppSwitcher />
        </Box>
      )}
    </Flex>
  );
}
