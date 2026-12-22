import type { ReactNode } from "react";
import { t } from "ttag";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { useIsSmallScreen } from "metabase/common/hooks/use-is-small-screen";
import type { DetailViewState } from "metabase/redux/store";
import type { CollectionId, SearchResult } from "metabase-types/api";

import S from "./AppBar.module.css";
import { AppBarDesktop } from "./AppBarDesktop";
import { AppBarMobile } from "./AppBarMobile";

type AppBarProps = {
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
  onCloseNavbar: () => void;
};

export function AppBar({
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
  onCloseNavbar,
}: AppBarProps) {
  const isSmallScreen = useIsSmallScreen();
  return (
    <header
      className={S.appBarRoot}
      data-element-id="app-bar"
      data-testid="app-bar"
      data-with-border={detailView != null}
      aria-label={t`Navigation bar`}
    >
      <ErrorBoundary>
        {isSmallScreen ? (
          <AppBarMobile
            detailView={detailView}
            collectionBreadcrumbs={collectionBreadcrumbs}
            questionLineage={questionLineage}
            isNavBarOpen={isNavBarOpen}
            isNavBarEnabled={isNavBarEnabled}
            isLogoVisible={isLogoVisible}
            isSearchVisible={isSearchVisible}
            isEmbeddingIframe={isEmbeddingIframe}
            isAppSwitcherVisible={isAppSwitcherVisible}
            isCollectionPathVisible={isCollectionPathVisible}
            isQuestionLineageVisible={isQuestionLineageVisible}
            onSearchItemSelect={onSearchItemSelect}
            onToggleNavbar={onToggleNavbar}
            onCloseNavbar={onCloseNavbar}
          />
        ) : (
          <AppBarDesktop
            detailView={detailView}
            collectionId={collectionId}
            collectionBreadcrumbs={collectionBreadcrumbs}
            questionLineage={questionLineage}
            isNavBarOpen={isNavBarOpen}
            isNavBarEnabled={isNavBarEnabled}
            isMetabotVisible={isMetabotVisible}
            isDocumentSidebarOpen={isDocumentSidebarOpen}
            isLogoVisible={isLogoVisible}
            isSearchVisible={isSearchVisible}
            isEmbeddingIframe={isEmbeddingIframe}
            isNewButtonVisible={isNewButtonVisible}
            isAppSwitcherVisible={isAppSwitcherVisible}
            isCollectionPathVisible={isCollectionPathVisible}
            isQuestionLineageVisible={isQuestionLineageVisible}
            isMetricsViewer={isMetricsViewer}
            isGitSyncVisible={isGitSyncVisible}
            onSearchItemSelect={onSearchItemSelect}
            onToggleNavbar={onToggleNavbar}
            onOpenNavbar={onOpenNavbar}
          />
        )}
      </ErrorBoundary>
    </header>
  );
}
