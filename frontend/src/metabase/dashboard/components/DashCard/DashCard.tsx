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
import { PROTOTYPE_VERSION, usePrototypeSetting } from "metabase/prototype";
import { useDispatch, useSelector, useStore } from "metabase/redux";
import type { StoreDashcard } from "metabase/redux/store";
import type { VisualizerVizDefinitionWithColumns } from "metabase/redux/store/visualizer";
import { Box } from "metabase/ui";
import { isQuestionCard, isQuestionDashCard } from "metabase/utils/dashboard";
import { GoalSourcesScopeProvider } from "metabase/visualizations/components/GoalSourcesScope";
import type { CardSlownessStatus } from "metabase/visualizations/types";
import {
  getCardIdsFromColumnValueMappings,
  getInitialStateForCardDataSource,
  getInitialStateForMultipleSeries,
  getInitialStateForVisualizerCard,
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

import { CardStyleBar, editCardQuery, isAdhocCard } from "../CardQuerySidebar";
import { useDashboardMode } from "../DashboardMode";
import { useDashCardQuestionDrop } from "../QuestionDrag/DashCardDropTarget";

import S from "./DashCard.module.css";
import {
  CardContextMenu,
  type ContextMenuPosition,
} from "./DashCardActionsPanel/CardContextMenu";
import { DashCardActionsPanel } from "./DashCardActionsPanel/DashCardActionsPanel";
import { DashCardVisualization } from "./DashCardVisualization";
import type {
  DashCardGetCardHref,
  DashCardOnChangeCardAndRunHandler,
} from "./types";
import { useAutoScrollIntoView } from "./use-auto-scroll-into-view";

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
      return getInitialStateForCardDataSource(series[0].card, series[0]);
    }
  }, [dashcard, datasets, series]);

  const onEditVisualizationClick = useCallback(() => {
    const initialState = getVisualizerInitialState();

    if (initialState != null) {
      onEditVisualization(dashcard, initialState);
    }
  }, [dashcard, onEditVisualization, getVisualizerInitialState]);

  const handleEditVisualization = isDashCardDataSeries(series)
    ? onEditVisualizationClick
    : undefined;

  const question =
    useQuestionFromCard(
      isQuestionCard(dashcard.card) ? dashcard.card : undefined,
    ) ?? null;

  // PROTOTYPE: in edit mode, a click on a question card opens the side panel
  // on its query. Not for SQL questions or models. A card that the visualizer
  // combined opens too: the panel reads its questions as its series.
  const mode = useDashboardMode();
  const [prototypeVersion] = usePrototypeSetting(PROTOTYPE_VERSION);
  const canBuildQuery =
    isEditing &&
    question != null &&
    isQuestionDashCard(dashcard) &&
    // a metric opens as a new series that uses it (see restoreCardDraft)
    (isAdhocCard(dashcard.card) ||
      question.type() === "question" ||
      question.type() === "metric") &&
    // Version B and later edit a SQL card's SQL in the panel
    (canEditQuery(question.query()) ||
      (prototypeVersion !== "a" &&
        Lib.queryDisplayInfo(question.query()).isNative));
  // In "Style", a card shows its essential style choices on hover, in place
  // of the card's own buttons, which belong to "Build"
  const showsStyleBar =
    isEditing &&
    mode === "style" &&
    isQuestionDashCard(dashcard) &&
    !isVisualizerDashboardCard(dashcard);
  const isBuildingQuery =
    sidebar.name === "cardQuery" && sidebar.props.dashcardId === dashcard.id;
  // a question dragged from the "Add" side panel onto the card becomes one of
  // its series
  const {
    setNodeRef: setQuestionDropRef,
    isDragging: isDraggingFromPanel,
    isDimmed,
    isDropTarget,
  } = useDashCardQuestionDrop({
    dashcardId: dashcard.id,
    isEnabled:
      isEditingDashboardLayout && !isLoading && !hasError && canBuildQuery,
    usedCardIds: getUsedCardIds(dashcard),
  });
  const rootRef = useMergedRef(cardRootRef, setQuestionDropRef);

  // PROTOTYPE (Version B): in "Build", a card shows nothing on hover. What its toolbar had is in
  // the menu that a right-click on the card opens.
  const hasContextMenu =
    prototypeVersion !== "a" && isEditingDashboardLayout && !showsStyleBar;
  const [contextMenuPosition, setContextMenuPosition] =
    useState<ContextMenuPosition | null>(null);
  const handleContextMenu = (event: MouseEvent) => {
    // not for a right-click in the menu itself, which is drawn outside the card
    const cardElement = cardRootRef.current;
    const isOnCard =
      event.target instanceof Node &&
      cardElement?.contains(event.target) === true;
    if (hasContextMenu && cardElement != null && isOnCard) {
      event.preventDefault();
      const { left, top } = cardElement.getBoundingClientRect();
      setContextMenuPosition({
        x: event.clientX - left,
        y: event.clientY - top,
      });
    }
  };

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
              [S.isBuilderCard]: isEditingDashboardLayout,
              [S.isBuildingQuery]: isBuildingQuery || isDropTarget,
              [S.isDimmed]: isDimmed,
              [S.isDraggedOver]: isDraggingFromPanel,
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
          onClick={handleBuilderClick}
          onContextMenu={handleContextMenu}
        >
          {showsStyleBar && (
            <CardStyleBar dashcard={dashcard} cardRef={cardRootRef} />
          )}
          {hasContextMenu && (
            <CardContextMenu
              position={contextMenuPosition}
              series={series}
              dashcard={dashcard}
              question={question}
              isLoading={isLoading}
              isTrashedOnRemove={isTrashedOnRemove}
              onClose={() => setContextMenuPosition(null)}
              onDuplicate={handleDuplicateDashcard}
              onRemove={onRemove}
              onAddClickBehavior={handleShowClickBehaviorSidebar}
              onAddParameter={handleAddParameter}
            />
          )}
          {isEditingDashboardLayout && !showsStyleBar && !hasContextMenu && (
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
              onEditVisualization={handleEditVisualization}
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
              isVisualizerDashboardCard(dashcard)
                ? handleEditVisualization
                : undefined
            }
          />
        </Box>
      </GoalSourcesScopeProvider>
    </ErrorBoundary>
  );
}

export const DashCard = memo(DashCardInner);
