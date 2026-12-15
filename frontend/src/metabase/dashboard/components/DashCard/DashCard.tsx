import cx from "classnames";
import { memo, useCallback, useMemo, useRef, useState } from "react";
import { shallowEqual } from "react-redux";
import { useMount, useUpdateEffect } from "react-use";

import { isActionCard } from "metabase/actions/utils";
import { OFFICIAL_COLLECTION } from "metabase/common/collections/constants";
import { isOfficialCollection } from "metabase/common/collections/utils";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import CS from "metabase/css/core/index.css";
import DashboardS from "metabase/css/dashboard.module.css";
import {
  addParameter,
  duplicateCard,
  getNewCardUrlFromDashboard,
} from "metabase/dashboard/actions";
import { DASHBOARD_SLOW_TIMEOUT } from "metabase/dashboard/constants";
import { useDashboardStableContext } from "metabase/dashboard/context";
import {
  getDashcardData,
  getDashcardHref,
  getSlowCards,
} from "metabase/dashboard/selectors";
import {
  getDashcardGoalSourcesScope,
  getDashcardResultsError,
  isDashcardLoading,
} from "metabase/dashboard/utils";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import EmbedFrameS from "metabase/embedding/theme.module.css";
import { useQuestionFromCard } from "metabase/metadata-store";
import type { NewParameterOpts } from "metabase/parameters/utils/dashboards";
import { useDispatch, useSelector, useStore } from "metabase/redux";
import type { StoreDashcard } from "metabase/redux/store";
import type { VisualizerVizDefinitionWithColumns } from "metabase/redux/store/visualizer";
import { getIsSyncedContentOfficial } from "metabase/settings";
import { Box } from "metabase/ui";
import { isQuestionCard, isQuestionDashCard } from "metabase/utils/dashboard";
import { GoalSourcesScopeProvider } from "metabase/visualizations/components/GoalSourcesScope";
import type { CardSlownessStatus } from "metabase/visualizations/types";
import {
  getInitialStateForCardDataSource,
  getInitialStateForMultipleSeries,
  getInitialStateForVisualizerCard,
} from "metabase/visualizer/utils";
import {
  extendCardWithDashcardSettings,
  getVisualizationRaw,
} from "metabase/viz-core";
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

import S from "./DashCard.module.css";
import { DashCardActionsPanel } from "./DashCardActionsPanel/DashCardActionsPanel";
import { DashCardVisualization } from "./DashCardVisualization";
import type {
  DashCardGetCardHref,
  DashCardOnChangeCardAndRunHandler,
} from "./types";
import { useAutoScrollIntoView } from "./use-auto-scroll-into-view";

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

const EMPTY_SLOW_CARDS: Record<number, boolean> = {};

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
    isEditing,
    isEditingParameter,
    navigateToNewCardFromDashboard,
    reportAutoScrolledToDashcard,
    isGuestEmbed,
  } = useDashboardStableContext();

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

  // Subscribe only to slowness flags for this dashcard's own card(s) so one slow
  // card does not re-render every other card on the dashboard.
  const slowCards = useSelector((state) => {
    const allSlowCards = getSlowCards(state);
    let result: Record<number, boolean> | null = null;
    for (const card of cards) {
      if (card.id != null && allSlowCards[card.id]) {
        if (!result) {
          result = {};
        }
        result[card.id] = true;
      }
    }
    return result ?? EMPTY_SLOW_CARDS;
  }, shallowEqual);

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

  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);

  const headerIcon = useMemo(() => {
    const isOfficialQuestion = isOfficialCollection(
      { authority_level: dashcard.collection_authority_level },
      { isSyncedContentOfficial },
    );
    const isOfficialDashboard = isOfficialCollection(
      { authority_level: dashboard?.collection_authority_level },
      { isSyncedContentOfficial },
    );
    if (isOfficialQuestion && !isOfficialDashboard) {
      const iconSize = 16;
      return {
        name: OFFICIAL_COLLECTION.icon,
        color: OFFICIAL_COLLECTION.color,
        tooltip: OFFICIAL_COLLECTION.tooltips?.belonging,
        size: iconSize,

        // Workaround: headerIcon on cards in a first column have incorrect offset out of the box
        targetOffsetX: dashcard.col === 0 ? iconSize : 0,
      };
    }
  }, [
    dashcard,
    dashboard?.collection_authority_level,
    isSyncedContentOfficial,
  ]);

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
            },
            className,
          )}
          style={(theme) => {
            const { border } = theme.other.dashboard.card;
            if (border) {
              return { border };
            }
          }}
          ref={cardRootRef}
        >
          {isEditingDashboardLayout && (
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
