import cx from "classnames";
import type { ReactNode } from "react";

import { MetabotAppBarButton } from "metabase/metabot/components/MetabotAppBarButton";
import type { DetailViewState } from "metabase/redux/store";
import { Box, Flex } from "metabase/ui";
import type { SearchResult } from "metabase-types/api";

import { APP_BAR_HEIGHT } from "../../../constants";
import { AppSwitcher } from "../../AppSwitcher";
import { SearchBar } from "../../search/SearchBar";
import { SearchButton } from "../../search/SearchButton";
import AppBarS from "../AppBar.module.css";
import { AppBarInfo } from "../AppBarInfo";
import { AppBarLogo } from "../AppBarLogo";
import { AppBarToggle } from "../AppBarToggle";

import S from "./AppBarMobile.module.css";
import { useAppBarMobileSearch } from "./hooks";

const APP_SUBHEADER_HEIGHT = "48px";

type AppBarMobileProps = {
  detailView: DetailViewState | null;
  collectionBreadcrumbs?: ReactNode;
  questionLineage?: ReactNode;
  isNavBarOpen?: boolean;
  isNavBarEnabled?: boolean;
  isLogoVisible?: boolean;
  isSearchVisible?: boolean;
  isEmbeddingIframe?: boolean;
  isAppSwitcherVisible?: boolean;
  isCollectionPathVisible?: boolean;
  isQuestionLineageVisible?: boolean;
  onSearchItemSelect?: (result: SearchResult) => void;
  onToggleNavbar: () => void;
  onCloseNavbar: () => void;
};

export function AppBarMobile({
  detailView,
  collectionBreadcrumbs,
  questionLineage,
  isNavBarOpen,
  isNavBarEnabled,
  isLogoVisible,
  isSearchVisible,
  isEmbeddingIframe,
  isAppSwitcherVisible,
  isCollectionPathVisible,
  isQuestionLineageVisible,
  onSearchItemSelect,
  onToggleNavbar,
  onCloseNavbar,
}: AppBarMobileProps) {
  const isNavBarVisible = isNavBarOpen && isNavBarEnabled;

  const { isSearchActive, handleSearchActive, handleSearchInactive } =
    useAppBarMobileSearch({ onCloseNavbar });
  const isInfoVisible = isQuestionLineageVisible || isCollectionPathVisible;
  const isHeaderVisible =
    isLogoVisible || isNavBarEnabled || isSearchVisible || isAppSwitcherVisible;
  const isSubheaderVisible = !isNavBarVisible && isInfoVisible;
  const isLogoShown = isLogoVisible && !isSearchActive;

  return (
    <Box bg="background_page-primary">
      {isHeaderVisible && (
        <Box
          className={cx(AppBarS.navBar, {
            [AppBarS.withBorder]: !isSubheaderVisible,
          })}
          pos="relative"
          h={APP_BAR_HEIGHT}
          px="lg"
        >
          <Flex justify="space-between" align="center" gap="sm" h="100%">
            <Box flex="0 0 auto">
              <AppBarToggle
                isSmallAppBar
                isNavBarEnabled={isNavBarEnabled}
                isNavBarOpen={isNavBarVisible}
                onToggleClick={onToggleNavbar}
              />
            </Box>
            <Box flex="1 1 auto">
              {isSearchVisible &&
                (isEmbeddingIframe ? (
                  <SearchBar
                    onSearchActive={handleSearchActive}
                    onSearchInactive={handleSearchInactive}
                    onSearchItemSelect={onSearchItemSelect}
                  />
                ) : (
                  <Flex justify="end">
                    <SearchButton />
                  </Flex>
                ))}
            </Box>
            {!isEmbeddingIframe && <MetabotAppBarButton />}
            {isAppSwitcherVisible && <AppSwitcher />}
          </Flex>
          <Box
            className={cx(S.translateCenter, S.logoFade, {
              [S.hidden]: !isLogoShown,
            })}
            opacity={isLogoShown ? 1 : 0}
            pos="absolute"
            top="50%"
            left="50%"
          >
            <AppBarLogo
              isSmallAppBar
              isLogoVisible={isLogoVisible}
              isNavBarEnabled={isNavBarEnabled}
              onLogoClick={onCloseNavbar}
            />
          </Box>
        </Box>
      )}
      {isSubheaderVisible && (
        <Box
          className={cx(AppBarS.navBar, AppBarS.withTransition, {
            [AppBarS.withBorder]: isNavBarVisible,
          })}
          h={APP_SUBHEADER_HEIGHT}
          py="lg"
          pr="lg"
          pl="1.25rem"
        >
          <AppBarInfo
            detailView={detailView}
            collectionBreadcrumbs={collectionBreadcrumbs}
            questionLineage={questionLineage}
            isQuestionLineageVisible={isQuestionLineageVisible}
            isCollectionPathVisible={isCollectionPathVisible}
          />
        </Box>
      )}
    </Box>
  );
}
