import cx from "classnames";
import {
  type MouseEvent,
  type ReactNode,
  useEffect,
  useMemo,
  useRef,
} from "react";

import DashboardS from "metabase/css/dashboard.module.css";
import {
  closeSidebar,
  openAddQuestionSidebar,
} from "metabase/dashboard/actions";
import { DashboardHeader } from "metabase/dashboard/components/DashboardHeader";
import { SIDEBAR_NAME } from "metabase/dashboard/constants";
import { useDashboardContext } from "metabase/dashboard/context";
import { getIsHeaderVisible } from "metabase/dashboard/selectors";
import { useDashboardTimelines } from "metabase/dashboard/timeline-events";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import EmbedFrameS from "metabase/embedding/theme.module.css";
import { useDispatch, useSelector } from "metabase/redux";
import { FullWidthContainer } from "metabase/styled-components/layout/FullWidthContainer";
import { Box, Flex, ScrollArea } from "metabase/ui";
import { DASHBOARD_PDF_EXPORT_ROOT_ID } from "metabase/visualizations/lib/save-dashboard-pdf";
import type { DashboardCard } from "metabase-types/api";

import { DashboardArchivedEntityBanner } from "../DashboardArchivedEntityBanner";
import {
  DashboardInfoButton,
  ExportAsPdfButton,
  FullscreenToggle,
} from "../DashboardHeader/buttons";
import {
  EDIT_BAR_SLOT_ID,
  setDashboardMode,
  useDashboardMode,
} from "../DashboardMode";
import { useCardShortcuts } from "../DashboardMode/use-card-shortcuts";
import { DashboardParameterPanel } from "../DashboardParameterPanel";
import { DashboardSidebars } from "../DashboardSidebars";
import { DashboardTabs } from "../DashboardTabs";
import { DashboardTitle } from "../DashboardTitle";
import { FilterApplyToast } from "../FilterApplyToast";
import { QuestionDndProvider } from "../QuestionDrag/QuestionDndProvider";
import { RefreshWidget } from "../RefreshWidget";

import S from "./Dashboard.module.css";
import { Grid, ParametersList } from "./components";
import { useDashboardChartPaste } from "./use-dashboard-chart-paste";

const DashboardDefaultView = ({ className }: { className?: string }) => {
  const {
    dashboard,
    isEditing,
    isFullscreen,
    isSharing,
    selectedTabId,
    sidebar,
  } = useDashboardContext();

  const hasDockedSidebar = isSharing || sidebar.name === SIDEBAR_NAME.events;

  useDashboardChartPaste();
  useCardShortcuts();
  useDashboardTimelines();

  // PROTOTYPE: a dashboard is edited in Build and Style modes. Editing always
  // starts in "Build". The side panel is next to the header and the cards, as
  // tall as both.
  const hasFullHeightSidebar = isEditing;
  useEffect(() => {
    if (!isEditing) {
      setDashboardMode("build");
    }
  }, [isEditing]);

  const isHeaderVisible = useSelector(getIsHeaderVisible);

  const currentTabDashcards = useMemo(() => {
    if (!dashboard || !Array.isArray(dashboard.dashcards)) {
      return [];
    }
    if (!selectedTabId) {
      return dashboard.dashcards;
    }
    return dashboard.dashcards.filter(
      (dc: DashboardCard) => dc.dashboard_tab_id === selectedTabId,
    );
  }, [dashboard, selectedTabId]);

  const tabHasCards = currentTabDashcards.length > 0;
  const dashboardHasCards = dashboard && dashboard.dashcards.length > 0;

  // While the dashboard loads, its header and grid render skeletons, so lay
  // the page out as for a dashboard with cards.
  const isEmpty = dashboard != null && (!dashboardHasCards || !tabHasCards);
  const hasTabs = (dashboard?.tabs?.length ?? 0) > 1;

  // Embedding SDK has parent containers that requires dashboard to be full height to avoid double scrollbars.
  const isFullHeight = isEditing || hasDockedSidebar || isEmbeddingSdk();

  return (
    <Flex
      className={cx(
        className,
        DashboardS.Dashboard,
        S.DashboardLoadingAndErrorWrapper,
        {
          [DashboardS.DashboardFullscreen]: isFullscreen,
          [S.isFullHeight]: isFullHeight,
        },
      )}
      direction="column"
      mih="100%"
      w="100%"
      flex="1 0 auto"
      data-testid="dashboard"
    >
      {dashboard?.archived && <DashboardArchivedEntityBanner />}

      {/* PROTOTYPE: where the header renders the "You're editing this
          dashboard" bar in the card builder */}
      <Box id={EDIT_BAR_SLOT_ID} flex="none" />

      {/* PROTOTYPE: questions from the sidebar can be dragged onto the grid */}
      <QuestionDndProvider>
        <MainArea hasSidebar={hasFullHeightSidebar}>
          <Box
            component="header"
            className={cx(
              S.DashboardHeaderContainer,
              EmbedFrameS.EmbedFrameHeader,
              {
                [S.isEmbeddingSdk]: isEmbeddingSdk(),
                [S.isFullscreen]: isFullscreen,
                // The tab row draws its own full-width bottom border, so drop the
                // header container's border when tabs are shown to avoid a doubled line.
                [S.noBorder]: hasTabs || isEditing || !isHeaderVisible,
              },
            )}
            data-element-id="dashboard-header-container"
            data-testid="dashboard-header-container"
          >
            <Dashboard.Header />
          </Box>

          <Flex
            pos="relative"
            miw={0}
            mih={0}
            className={cx(S.DashboardBody, {
              [S.isHeightConstrained]: isEditing || hasDockedSidebar,
              [S.isEmbeddingSdk]: isEmbeddingSdk(),
            })}
          >
            <CanvasScrollArea
              isEnabled={isEditing}
              hasSelectedCard={sidebar.name === SIDEBAR_NAME.cardQuery}
            >
              <Box
                className={cx(S.ParametersAndCardsContainer, {
                  // while editing, the scroll area around this box scrolls it
                  [S.shouldMakeDashboardHeaderStickyAfterScrolling]:
                    !isFullscreen && !isEditing && hasDockedSidebar,
                  [S.notEmpty]: !isEmpty && !isEditing,
                })}
                id={DASHBOARD_PDF_EXPORT_ROOT_ID}
                data-element-id="dashboard-parameters-and-cards"
                data-testid="dashboard-parameters-and-cards"
              >
                <DashboardParameterPanel />
                <FullWidthContainer
                  className={S.CardsContainer}
                  data-element-id="dashboard-cards-container"
                >
                  <Dashboard.Grid />
                </FullWidthContainer>
              </Box>
            </CanvasScrollArea>

            {!hasFullHeightSidebar && <DashboardSidebars />}
          </Flex>
        </MainArea>
      </QuestionDndProvider>

      <FilterApplyToast />
    </Flex>
  );
};

const DASHCARD_SELECTOR = '[data-testid="dashcard"]';

/**
 * PROTOTYPE: while the dashboard is edited, its canvas scrolls in a scroll area, for the
 * scrollbar that the side panels have too.
 */
function CanvasScrollArea({
  isEnabled,
  hasSelectedCard,
  children,
}: {
  isEnabled: boolean;
  /** The card panel is open on a card */
  hasSelectedCard: boolean;
  children: ReactNode;
}) {
  const dispatch = useDispatch();
  const mode = useDashboardMode();
  // A drag that starts on a card and ends on the canvas, e.g. a resize, also ends in a click on
  // the canvas. Only a click that starts on the canvas too deselects.
  const didPressCanvasRef = useRef(false);
  const isOnCanvas = (event: MouseEvent<HTMLElement>) =>
    event.target instanceof Element &&
    // a menu opened from a card isn't in the canvas, but its clicks come here too
    event.currentTarget.contains(event.target) &&
    event.target.closest(DASHCARD_SELECTOR) == null;

  return isEnabled ? (
    <ScrollArea
      className={S.CanvasScrollArea}
      classNames={{ viewport: S.CanvasViewport }}
      onMouseDown={(event) => {
        didPressCanvasRef.current = isOnCanvas(event);
      }}
      // A click on the canvas, outside the cards, deselects the card. In "Build", "Add" replaces
      // its panel; in "Style" the panel closes, as there is nothing to add there.
      onClick={(event) => {
        if (hasSelectedCard && didPressCanvasRef.current && isOnCanvas(event)) {
          dispatch(
            mode === "style" ? closeSidebar() : openAddQuestionSidebar(),
          );
        }
      }}
    >
      {children}
    </ScrollArea>
  ) : (
    <>{children}</>
  );
}

/**
 * PROTOTYPE: the header and the cards. In the card builder they are a column with the side panel to
 * its right. Otherwise the two boxes around them take no part in the layout, which stays as it
 * was: the header, then the cards with the side panel.
 */
function MainArea({
  hasSidebar,
  children,
}: {
  hasSidebar: boolean;
  children: ReactNode;
}) {
  return (
    <Box className={cx(S.MainArea, { [S.hasSidebar]: hasSidebar })}>
      <Box className={S.MainColumn}>{children}</Box>
      {hasSidebar && <DashboardSidebars />}
    </Box>
  );
}

type DashboardComponentType = typeof DashboardDefaultView & {
  Header: typeof DashboardHeader;
  Grid: typeof Grid;
  Title: typeof DashboardTitle;
  Tabs: typeof DashboardTabs;
  ParametersList: typeof ParametersList;
  FullscreenButton: typeof FullscreenToggle;
  ExportAsPdfButton: typeof ExportAsPdfButton;
  InfoButton: typeof DashboardInfoButton;
  RefreshPeriod: typeof RefreshWidget;
};

// Unjustified type cast. FIXME
const DashboardComponent = DashboardDefaultView as DashboardComponentType;
DashboardComponent.Header = DashboardHeader;
DashboardComponent.Grid = Grid;
DashboardComponent.Title = DashboardTitle;
DashboardComponent.Tabs = DashboardTabs;
DashboardComponent.ParametersList = ParametersList;
DashboardComponent.FullscreenButton = FullscreenToggle;
DashboardComponent.ExportAsPdfButton = ExportAsPdfButton;
DashboardComponent.InfoButton = DashboardInfoButton;
DashboardComponent.RefreshPeriod = RefreshWidget;

export const Dashboard = DashboardComponent;
