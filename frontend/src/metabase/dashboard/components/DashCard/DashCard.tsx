import { useMergedRef } from "@mantine/hooks";
import cx from "classnames";
import type { MouseEvent } from "react";
import { memo, useCallback, useMemo, useRef, useState } from "react";
import { useMount, useUpdateEffect } from "react-use";

import { isActionCard } from "metabase/actions/utils";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import CS from "metabase/css/core/index.css";
import DashboardS from "metabase/css/dashboard.module.css";
import {
  addParameter,
  duplicateCard,
  getNewCardUrlFromDashboard,
} from "metabase/dashboard/actions";
import { DASHBOARD_SLOW_TIMEOUT } from "metabase/dashboard/constants";
import { useDashboardContext } from "metabase/dashboard/context";
import { getDashcardData, getDashcardHref } from "metabase/dashboard/selectors";
import {
  getDashcardGoalSourcesScope,
  getDashcardResultsError,
  isDashcardLoading,
} from "metabase/dashboard/utils";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import EmbedFrameS from "metabase/embedding/theme.module.css";
import { useQuestionFromCard } from "metabase/metadata-store";
import type { NewParameterOpts } from "metabase/parameters/utils/dashboards";
import { PLUGIN_COLLECTIONS } from "metabase/plugins";
import { useDispatch, useSelector, useStore } from "metabase/redux";
import type { StoreDashcard } from "metabase/redux/store";
import type { VisualizerVizDefinitionWithColumns } from "metabase/redux/store/visualizer";
import { Box } from "metabase/ui";
import { isQuestionCard, isQuestionDashCard } from "metabase/utils/dashboard";
import { GoalSourcesScopeProvider } from "metabase/visualizations/components/GoalSourcesScope";
import type { CardSlownessStatus } from "metabase/visualizations/types";
import type { VisualizationEditorMode } from "metabase/visualizer/components/VisualizationEditor/VisualizationEditorModal";
import { isNumberChart } from "metabase/visualizer/components/VisualizationEditor/card-axis";
import {
  canEditorAddSeries,
  getCardIdsFromColumnValueMappings,
  getInitialStateForCardDataSource,
  getInitialStateForCardWithOwnDisplay,
  getInitialStateForMultipleSeries,
  getInitialStateForVisualizerCard,
  isVisualizationEditorSupported,
  isVisualizerSupportedVisualization,
} from "metabase/visualizer/utils";
import {
  extendCardWithDashcardSettings,
  getVisualizationRaw,
} from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type {
  Card,
  DashCardId,
  DashCardSeries,
  DashboardCard,
  VirtualCard,
  VisualizationSettings,
} from "metabase-types/api";
import {
  isDashCardDataSeries,
  isVisualizerDashboardCard,
} from "metabase-types/guards/dashboard";

import {
  CardStyleBar,
  editCardQuery,
  hasStyleBar,
  isAdhocCard,
} from "../CardQuerySidebar";
import { useDashboardMode, useIsCardBuilder } from "../DashboardMode";
import {
  DashCardDropOverlay,
  useDashCardQuestionDrop,
} from "../QuestionDrag/DashCardDropTarget";

import S from "./DashCard.module.css";
import { DashCardActionsPanel } from "./DashCardActionsPanel/DashCardActionsPanel";
import { DashCardVisualization } from "./DashCardVisualization";
import type {
  DashCardGetCardHref,
  DashCardOnChangeCardAndRunHandler,
} from "./types";
import { useAutoScrollIntoView } from "./use-auto-scroll-into-view";

/** PROTOTYPE: a press and release closer than this is a click, not a drag */
const CLICK_MAX_DISTANCE_PX = 4;

function canEditQuery(query: Lib.Query) {
  const { isNative, isEditable } = Lib.queryDisplayInfo(query);
  return !isNative && isEditable;
}

/** The questions a dashboard card shows already */
function getUsedCardIds(dashcard: StoreDashcard) {
  if (isVisualizerDashboardCard(dashcard)) {
    return getCardIdsFromColumnValueMappings(
      dashcard.visualization_settings.visualization.columnValuesMapping,
    );
  }
  if (dashcard.card_id == null) {
    return [];
  }
  const series = isQuestionDashCard(dashcard) ? (dashcard.series ?? []) : [];
  return [dashcard.card_id, ...series.map((card) => card.id)];
}

function preventDragging(event: React.SyntheticEvent) {
  event.stopPropagation();
}

export interface DashCardProps {
  dashcard: StoreDashcard;
  gridItemWidth: number;
  totalNumGridCols: number;

  clickBehaviorSidebarDashcard?: DashboardCard | null;

  isMobile?: boolean;

  /** Bool if removing the dashcard will queue the card to be trashed on dashboard save */
  isTrashedOnRemove: boolean;
  onRemove: (dashcard: StoreDashcard) => void;
  onReplaceCard: (dashcard: StoreDashcard) => void;
  markNewCardSeen: (dashcardId: DashCardId) => void;
  onReplaceAllDashCardVisualizationSettings: (
    dashcardId: DashCardId,
    settings: VisualizationSettings,
  ) => void;
  onUpdateVisualizationSettings: (
    dashcardId: DashCardId,
    settings: VisualizationSettings,
  ) => void;
  showClickBehaviorSidebar: (dashcardId: DashCardId | null) => void;

  /** Auto-scroll to this card on mount */
  autoScroll: boolean;

  className?: string;

  onEditVisualization: (
    dashcard: StoreDashcard,
    initialState: VisualizerVizDefinitionWithColumns,
    mode: VisualizationEditorMode,
  ) => void;
}

function DashCardInner({
  dashcard,
  isMobile,
  gridItemWidth,
  totalNumGridCols,
  clickBehaviorSidebarDashcard,
  isTrashedOnRemove,
  onRemove,
  onReplaceCard,
  markNewCardSeen,
  showClickBehaviorSidebar,
  onUpdateVisualizationSettings,
  onReplaceAllDashCardVisualizationSettings,
  autoScroll,
  className,
  onEditVisualization,
}: DashCardProps) {
  const {
    dashboard,
    slowCards,
    isEditing,
    isEditingParameter,
    navigateToNewCardFromDashboard,
    reportAutoScrolledToDashcard,
    isGuestEmbed,
    sidebar,
  } = useDashboardContext();

  const dashcardData = useSelector((state) =>
    getDashcardData(state, dashcard.id),
  );
  const store = useStore();
  const dispatch = useDispatch();
  const getHref = useCallback(
    () => getDashcardHref(store.getState(), dashcard.id),
    [store, dashcard.id],
  );
  const getCardHref = useCallback<DashCardGetCardHref>(
    (opts) =>
      getNewCardUrlFromDashboard(store.getState(), { ...opts, dashcard }),
    [store, dashcard],
  );
  const [isPreviewingCard, setIsPreviewingCard] = useState(!dashcard.justAdded);
  const cardRootRef = useRef<HTMLDivElement>(null);

  const handlePreviewToggle = useCallback(() => {
    setIsPreviewingCard((wasPreviewingCard) => !wasPreviewingCard);
  }, []);

  useMount(() => {
    if (dashcard.justAdded) {
      cardRootRef?.current?.scrollIntoView({ block: "nearest" });
      markNewCardSeen(dashcard.id);
    }
  });

  useAutoScrollIntoView({
    ref: cardRootRef,
    enabled: Boolean(autoScroll),
    onScrolled: () => reportAutoScrolledToDashcard?.(),
  });

  useUpdateEffect(() => {
    if (!isEditing) {
      setIsPreviewingCard(true);
    }
  }, [isEditing]);

  const mainCard: Card | VirtualCard = useMemo(
    () =>
      extendCardWithDashcardSettings(
        dashcard.card,
        dashcard.visualization_settings,
      ),
    [dashcard],
  );

  const cards = useMemo(() => {
    if (isQuestionDashCard(dashcard) && Array.isArray(dashcard.series)) {
      return [mainCard, ...dashcard.series];
    }
    return [mainCard];
  }, [mainCard, dashcard]);

  const series: DashCardSeries = useMemo(() => {
    return cards.map((card) => {
      const isSlow = card.id ? slowCards[card.id] : false;
      const isUsuallyFast =
        card.query_average_duration != null &&
        card.query_average_duration < DASHBOARD_SLOW_TIMEOUT;

      if (!card.id) {
        return { card, isSlow, isUsuallyFast };
      }

      return {
        ...dashcardData?.[card.id],
        card,
        isSlow,
        isUsuallyFast,
      };
    });
  }, [cards, dashcardData, slowCards]);

  const isLoading = useMemo(
    () => isDashcardLoading(dashcard, dashcardData),
    [dashcard, dashcardData],
  );

  const isAction = isActionCard(mainCard);

  const { expectedDuration, isSlow } = useMemo(() => {
    const expectedDuration = Math.max(
      ...series.map((s) => s.card.query_average_duration || 0),
    );
    const isUsuallyFast = series.every((s) => s.isUsuallyFast);
    let isSlow: CardSlownessStatus = false;
    if (isLoading && series.some((s) => s.isSlow)) {
      isSlow = isUsuallyFast ? "usually-fast" : "usually-slow";
    }
    return { expectedDuration, isSlow };
  }, [series, isLoading]);

  const error = useMemo(
    () => getDashcardResultsError(series, !!isGuestEmbed),
    [series, isGuestEmbed],
  );
  const hasError = !!error;

  const goalSourcesScope = useMemo(
    () => getDashcardGoalSourcesScope(dashcard),
    [dashcard],
  );

  const gridSize = useMemo(
    () => ({ width: dashcard.size_x, height: dashcard.size_y }),
    [dashcard],
  );

  const shouldForceHiddenBackground = useMemo(() => {
    if (!isEditing) {
      return false;
    }

    const isHeadingCard = mainCard.display === "heading";
    const isTextCard = mainCard.display === "text";

    return (
      (isHeadingCard || isTextCard) &&
      mainCard.visualization_settings["dashcard.background"] === false
    );
  }, [isEditing, mainCard]);

  const hasHiddenBackground = useMemo(() => {
    if (isEditing) {
      return false;
    }

    return (
      mainCard.visualization_settings["dashcard.background"] === false ||
      isAction
    );
  }, [isEditing, isAction, mainCard]);

  const headerIcon = useMemo(() => {
    const { isRegularCollection } = PLUGIN_COLLECTIONS;
    const isRegularQuestion = isRegularCollection({
      authority_level: dashcard.collection_authority_level,
    });
    const isRegularDashboard = isRegularCollection({
      authority_level: dashboard?.collection_authority_level,
    });
    const authorityLevel = dashcard.collection_authority_level;
    if (isRegularDashboard && !isRegularQuestion && authorityLevel) {
      const opts = PLUGIN_COLLECTIONS.AUTHORITY_LEVEL[authorityLevel];
      const iconSize = 16;
      return {
        name: opts.icon,
        color: opts.color,
        tooltip: opts.tooltips?.belonging,
        size: iconSize,

        // Workaround: headerIcon on cards in a first column have incorrect offset out of the box
        targetOffsetX: dashcard.col === 0 ? iconSize : 0,
      };
    }
  }, [dashcard, dashboard?.collection_authority_level]);

  const { supportPreviewing } = getVisualizationRaw(series) ?? {};
  const isEditingCardContent = supportPreviewing && !isPreviewingCard;

  const isEditingDashboardLayout =
    isEditing &&
    !clickBehaviorSidebarDashcard &&
    !isEditingParameter &&
    !isEditingCardContent;

  const isClickBehaviorSidebarOpen = !!clickBehaviorSidebarDashcard;
  const isEditingDashCardClickBehavior =
    clickBehaviorSidebarDashcard?.id === dashcard.id;

  const handleShowClickBehaviorSidebar = useCallback(() => {
    showClickBehaviorSidebar(dashcard.id);
  }, [dashcard.id, showClickBehaviorSidebar]);

  const changeCardAndRunHandler =
    useCallback<DashCardOnChangeCardAndRunHandler>(
      ({ nextCard, previousCard, objectId }) => {
        return navigateToNewCardFromDashboard?.({
          nextCard,
          previousCard,
          dashcard,
          objectId,
        });
      },
      [dashcard, navigateToNewCardFromDashboard],
    );

  const datasets = useSelector((state) => getDashcardData(state, dashcard.id));

  const handleAddParameter = useCallback(
    (options: NewParameterOpts) => {
      dispatch(addParameter({ options, dashcardId: dashcard.id }));
    },
    [dashcard.id, dispatch],
  );

  const handleDuplicateDashcard = useCallback(() => {
    dispatch(duplicateCard({ id: dashcard.id }));
  }, [dashcard.id, dispatch]);

  const getVisualizerInitialState = useCallback(() => {
    if (!isDashCardDataSeries(series)) {
      return null;
    }
    if (isVisualizerDashboardCard(dashcard)) {
      return getInitialStateForVisualizerCard(dashcard, datasets);
    } else if (series.length > 1) {
      return getInitialStateForMultipleSeries(series);
    } else {
      const { card } = series[0];
      return isVisualizerSupportedVisualization(card.display)
        ? getInitialStateForCardDataSource(card, series[0])
        : getInitialStateForCardWithOwnDisplay(card, series[0]);
    }
  }, [dashcard, datasets, series]);

  const onEditVisualizationClick = useCallback(
    (mode: VisualizationEditorMode) => {
      const initialState = getVisualizerInitialState();

      if (initialState != null) {
        onEditVisualization(dashcard, initialState, mode);
      }
    },
    [dashcard, onEditVisualization, getVisualizerInitialState],
  );

  const handleEditVisualization = isDashCardDataSeries(series)
    ? onEditVisualizationClick
    : undefined;

  // PROTOTYPE: in dashboard edit mode, a click on the card selects it and
  // opens the visualization editor. A press that moves the mouse is a drag of
  // the card, not a click.
  const pressPointRef = useRef<{ x: number; y: number } | null>(null);
  const visualizationDisplay = isVisualizerDashboardCard(dashcard)
    ? dashcard.visualization_settings.visualization.display
    : dashcard.card.display;
  const canEditVisualization =
    !isLoading &&
    !hasError &&
    (isVisualizerDashboardCard(dashcard) ||
      isVisualizationEditorSupported(dashcard.card.display));

  const question =
    useQuestionFromCard(
      isQuestionCard(dashcard.card) ? dashcard.card : undefined,
    ) ?? null;

  // PROTOTYPE: "Card builder". In edit mode, a click on a question card opens
  // the side panel on its query. Not for SQL questions, models or metrics. A
  // card that the visualizer combined opens too: the panel reads its questions
  // as its series.
  const isCardBuilder = useIsCardBuilder();
  const mode = useDashboardMode();
  const canBuildQuery =
    isCardBuilder &&
    isEditing &&
    question != null &&
    isQuestionDashCard(dashcard) &&
    // a metric opens as a new series that uses it (see restoreCardDraft)
    (isAdhocCard(dashcard.card) ||
      question.type() === "question" ||
      question.type() === "metric") &&
    canEditQuery(question.query());
  // PROTOTYPE: a question dragged from the "Add questions" sidebar can be
  // combined with this card, when the two fit
  const visualizerDefinition = isVisualizerDashboardCard(dashcard)
    ? dashcard.visualization_settings.visualization
    : undefined;
  const usedCardIds = getUsedCardIds(dashcard);
  const {
    setNodeRef: setQuestionDropRef,
    dropStatus,
    isDimmed,
    isDropTarget,
  } = useDashCardQuestionDrop({
    dashcardId: dashcard.id,
    isEnabled:
      isEditingDashboardLayout &&
      !isLoading &&
      !hasError &&
      isQuestionDashCard(dashcard) &&
      (!isCardBuilder || canBuildQuery),
    hasNoCheck: isCardBuilder,
    canTakeSeries: canEditorAddSeries(visualizationDisplay),
    isNumber: isNumberChart(visualizationDisplay) && usedCardIds.length === 1,
    mainCardId: dashcard.card_id ?? null,
    mainOverride:
      dashcard.card_id != null
        ? visualizerDefinition?.dimensionOverrides?.[`card:${dashcard.card_id}`]
        : undefined,
    usedCardIds,
    getInitialState: getVisualizerInitialState,
  });
  const rootRef = useMergedRef(cardRootRef, setQuestionDropRef);

  const handleCardMouseDown = (event: MouseEvent) => {
    pressPointRef.current = { x: event.clientX, y: event.clientY };
  };

  const handleCardClick = (event: MouseEvent) => {
    // The hover actions are on the card, and React passes up the clicks in
    // their menus too, which are portals. Neither selects the card.
    if (
      !(event.target instanceof Element) ||
      !event.currentTarget.contains(event.target) ||
      event.target.closest('[data-testid="dashboardcard-actions-panel"]')
    ) {
      return;
    }
    const pressPoint = pressPointRef.current;
    const isClick =
      pressPoint != null &&
      Math.hypot(event.clientX - pressPoint.x, event.clientY - pressPoint.y) <
        CLICK_MAX_DISTANCE_PX;
    if (isClick && canEditVisualization && handleEditVisualization) {
      const hasSeries = canEditorAddSeries(visualizationDisplay);
      handleEditVisualization(hasSeries ? "series" : "appearance");
    }
  };

  // In "Style", a bar, line or combo chart shows its essential style choices
  // on hover, in place of the card's own buttons, which belong to "Build"
  const showsStyleBar =
    isCardBuilder &&
    isEditing &&
    mode === "style" &&
    isQuestionDashCard(dashcard) &&
    !isVisualizerDashboardCard(dashcard) &&
    hasStyleBar(dashcard.card.display);
  const isBuildingQuery =
    isCardBuilder &&
    sidebar.name === "cardQuery" &&
    sidebar.props.dashcardId === dashcard.id;
  const handleBuilderClick = (event: MouseEvent) => {
    // the card's own buttons (remove, replace…) keep doing only their job
    const isButtonClick =
      event.target instanceof Element &&
      event.target.closest("button, a") != null;
    if (canBuildQuery && !isButtonClick) {
      dispatch(editCardQuery(dashcard.id));
    }
  };

  return (
    <ErrorBoundary>
      <GoalSourcesScopeProvider scope={goalSourcesScope}>
        <Box
          data-testid="dashcard"
          data-dashcard-key={dashcard.id}
          className={cx(
            S.DashboardCardRoot,
            S.DashCardRoot,
            DashboardS.Card,
            EmbedFrameS.Card,
            CS.relative,
            CS.flex,
            CS.flexColumn,
            CS.hoverParent,
            CS.hoverVisibility,
            {
              [S.hasHiddenBackground]: hasHiddenBackground,
              [S.shouldForceHiddenBackground]: shouldForceHiddenBackground,
              [S.isEmbeddingSdk]: isEmbeddingSdk(),
              [S.isAction]: isAction,
              [S.isBuilderCard]: isCardBuilder && isEditingDashboardLayout,
              [S.isBuildingQuery]: isBuildingQuery || isDropTarget,
              [S.isDimmed]: isDimmed,
            },
            className,
          )}
          style={(theme) => {
            const { border } = theme.other.dashboard.card;
            if (border) {
              return { border };
            }
          }}
          ref={rootRef}
          onMouseDown={
            isEditingDashboardLayout ? handleCardMouseDown : undefined
          }
          onClick={
            isCardBuilder
              ? handleBuilderClick
              : isEditingDashboardLayout
                ? handleCardClick
                : undefined
          }
        >
          {showsStyleBar && (
            <CardStyleBar dashcard={dashcard} cardRef={cardRootRef} />
          )}
          {isEditingDashboardLayout && !showsStyleBar && (
            <DashCardActionsPanel
              className={S.DashCardActionsPanel}
              onMouseDown={preventDragging}
              onLeftEdge={dashcard.col === 0}
              series={series}
              dashcard={dashcard}
              question={question}
              isLoading={isLoading}
              isPreviewing={isPreviewingCard}
              hasError={hasError}
              onDuplicate={handleDuplicateDashcard}
              onRemove={onRemove}
              onReplaceCard={onReplaceCard}
              onUpdateVisualizationSettings={onUpdateVisualizationSettings}
              onReplaceAllDashCardVisualizationSettings={
                onReplaceAllDashCardVisualizationSettings
              }
              showClickBehaviorSidebar={handleShowClickBehaviorSidebar}
              onPreviewToggle={handlePreviewToggle}
              isTrashedOnRemove={isTrashedOnRemove}
              onAddParameter={handleAddParameter}
            />
          )}
          <DashCardVisualization
            dashcard={dashcard}
            question={question}
            series={series}
            gridSize={gridSize}
            gridItemWidth={gridItemWidth}
            totalNumGridCols={totalNumGridCols}
            headerIcon={headerIcon}
            expectedDuration={expectedDuration}
            error={error}
            getHref={navigateToNewCardFromDashboard ? getHref : undefined}
            getCardHref={
              navigateToNewCardFromDashboard ? getCardHref : undefined
            }
            isAction={isAction}
            isEditingDashCardClickBehavior={isEditingDashCardClickBehavior}
            isEditingDashboardLayout={isEditingDashboardLayout}
            isClickBehaviorSidebarOpen={isClickBehaviorSidebarOpen}
            isSlow={isSlow}
            isPreviewing={isPreviewingCard}
            isMobile={isMobile}
            showClickBehaviorSidebar={showClickBehaviorSidebar}
            onUpdateVisualizationSettings={onUpdateVisualizationSettings}
            onChangeCardAndRun={
              navigateToNewCardFromDashboard ? changeCardAndRunHandler : null
            }
            onTogglePreviewing={handlePreviewToggle}
            onEditVisualization={
              isVisualizerDashboardCard(dashcard) && handleEditVisualization
                ? () => handleEditVisualization("appearance")
                : undefined
            }
          />
          {dropStatus && <DashCardDropOverlay status={dropStatus} />}
        </Box>
      </GoalSourcesScopeProvider>
    </ErrorBoundary>
  );
}

export const DashCard = memo(DashCardInner);
