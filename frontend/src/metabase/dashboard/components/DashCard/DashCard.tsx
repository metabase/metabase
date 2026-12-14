import { useMergedRef } from "@mantine/hooks";
import cx from "classnames";
import type { MouseEvent } from "react";
import { memo, useCallback, useEffect, useMemo, useRef, useState } from "react";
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
import { PROTOTYPE_VERSION, usePrototypeSetting } from "metabase/prototype";
import { useDispatch, useSelector, useStore } from "metabase/redux";
import type { StoreDashcard } from "metabase/redux/store";
import type { VisualizerVizDefinitionWithColumns } from "metabase/redux/store/visualizer";
import { Box } from "metabase/ui";
import {
  isQuestionCard,
  isQuestionDashCard,
  isVirtualDashCard,
} from "metabase/utils/dashboard";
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
  isRestrictedLinkEntity,
  isVisualizerDashboardCard,
} from "metabase-types/guards/dashboard";

import { useClickToEdit } from "../../visualizations/use-click-to-edit";
import { CardStyleBar, editCardQuery, isAdhocCard } from "../CardQuerySidebar";
import { useDashboardMode } from "../DashboardMode";
import { useDashCardQuestionDrop } from "../QuestionDrag/DashCardDropTarget";
import { DropConfirmation } from "../QuestionDrag/DropConfirmation";
import { useIsConfirmingDrop } from "../QuestionDrag/PendingDrop";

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

/**
 * PROTOTYPE: what opens the menu of a card while the dashboard is edited. Version B: a
 * right-click on the card, in "Build". Version C: a button in the card's top left corner, in
 * "Build" and in "Style".
 */
function getCardMenuTrigger({
  prototypeVersion,
  isEditingDashboardLayout,
  showsStyleBar,
}: {
  prototypeVersion: string;
  isEditingDashboardLayout: boolean;
  showsStyleBar: boolean;
}): "button" | "right-click" | null {
  if (!isEditingDashboardLayout || prototypeVersion === "a") {
    return null;
  }
  if (prototypeVersion === "vc") {
    return "button";
  }
  return showsStyleBar ? null : "right-click";
}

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
    const isOfficialQuestion = isOfficialCollection({
      authority_level: dashcard.collection_authority_level,
    });
    const isOfficialDashboard = isOfficialCollection({
      authority_level: dashboard?.collection_authority_level,
    });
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
    // a filter's columns are being linked to the cards
    !isEditingParameter &&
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
  // PROTOTYPE ("Drop confirmation"): a card that waits for a drop's confirmation takes no other
  const isConfirmingDrop = useIsConfirmingDrop(dashcard.id);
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
      isEditingDashboardLayout &&
      !isLoading &&
      !hasError &&
      canBuildQuery &&
      !isConfirmingDrop,
    usedCardIds: getUsedCardIds(dashcard),
  });
  const rootRef = useMergedRef(cardRootRef, setQuestionDropRef);

  // PROTOTYPE (Version B): in "Build", a card shows nothing on hover. What its toolbar had is in
  // the menu that a right-click on the card opens.
  const menuTrigger = getCardMenuTrigger({
    prototypeVersion,
    isEditingDashboardLayout,
    showsStyleBar,
  });
  const hasMenuButton = menuTrigger === "button";
  const hasContextMenu = menuTrigger != null;
  const [contextMenuPosition, setContextMenuPosition] =
    useState<ContextMenuPosition | null>(null);
  const handleContextMenu = (event: MouseEvent) => {
    // not for a right-click in the menu itself, which is drawn outside the card
    const cardElement = cardRootRef.current;
    const isOnCard =
      event.target instanceof Node &&
      cardElement?.contains(event.target) === true;
    if (hasContextMenu && !hasMenuButton && cardElement != null && isOnCard) {
      event.preventDefault();
      const { left, top } = cardElement.getBoundingClientRect();
      setContextMenuPosition({
        x: event.clientX - left,
        y: event.clientY - top,
      });
    }
  };

  // PROTOTYPE (Version B): with no toolbar on hover, a click on an embed or a link card starts
  // editing it, as the pencil of its toolbar did. Its right-click menu has "Edit" too. When the
  // focus goes elsewhere, the card shows its content again.
  const link = isVirtualDashCard(dashcard)
    ? dashcard.visualization_settings.link
    : undefined;
  const linkEntity = link?.entity;
  // the item that a link card pointed to before its text was edited
  const [linkEntityBeforeEdit, setLinkEntityBeforeEdit] =
    useState<typeof linkEntity>(undefined);
  const editContent =
    prototypeVersion === "a" || !isEditingDashboardLayout
      ? null
      : supportPreviewing && isPreviewingCard
        ? () => setIsPreviewingCard(false)
        : linkEntity != null && !isRestrictedLinkEntity(linkEntity)
          ? () => {
              setLinkEntityBeforeEdit(linkEntity);
              onUpdateVisualizationSettings(dashcard.id, {
                link: { url: linkEntity.name },
              });
            }
          : null;
  const clickToEdit = useClickToEdit(() => editContent?.());

  const isEditingEmbed =
    prototypeVersion !== "a" &&
    isEditing &&
    supportPreviewing &&
    !isPreviewingCard;
  const isEditingLink = linkEntityBeforeEdit != null && linkEntity == null;
  const stopEditingContentRef = useRef(() => {});
  stopEditingContentRef.current = () => {
    if (isEditingEmbed) {
      setIsPreviewingCard(true);
    }
    if (linkEntityBeforeEdit != null) {
      // the text wasn't changed: the card points to its item again
      if (
        linkEntity == null &&
        !isRestrictedLinkEntity(linkEntityBeforeEdit) &&
        (link?.url ?? "") === linkEntityBeforeEdit.name
      ) {
        onUpdateVisualizationSettings(dashcard.id, {
          link: { entity: linkEntityBeforeEdit },
        });
      }
      setLinkEntityBeforeEdit(undefined);
    }
  };
  const isEditingContent = isEditingEmbed || isEditingLink;
  useEffect(() => {
    if (!isEditingContent) {
      return;
    }
    // the card itself, and what it opens over the page (the link card's search results)
    const isOnCard = (target: EventTarget | null) =>
      target instanceof Node &&
      (cardRootRef.current?.contains(target) === true ||
        (target instanceof Element &&
          target.closest(
            "[role='dialog'], [role='menu'], .mantine-Popover-dropdown",
          ) != null));
    const handlePointerDown = (event: PointerEvent) => {
      if (!isOnCard(event.target)) {
        stopEditingContentRef.current();
      }
    };
    const handleFocusIn = (event: FocusEvent) => {
      if (!isOnCard(event.target)) {
        stopEditingContentRef.current();
      }
    };
    document.addEventListener("pointerdown", handlePointerDown, true);
    document.addEventListener("focusin", handleFocusIn, true);
    return () => {
      document.removeEventListener("pointerdown", handlePointerDown, true);
      document.removeEventListener("focusin", handleFocusIn, true);
    };
  }, [isEditingContent]);
  useEffect(() => {
    // a new item was picked for the link
    if (linkEntityBeforeEdit != null && linkEntity != null) {
      setLinkEntityBeforeEdit(undefined);
    }
  }, [linkEntity, linkEntityBeforeEdit]);

  const handleBuilderClick = (event: MouseEvent) => {
    // the card's own buttons (remove, replace…) keep doing only their job
    const isButtonClick =
      event.target instanceof Element &&
      event.target.closest("button, a, input, textarea") != null;
    // a click in a popover that the card opened (a filter's column picker) comes here too
    const isOnCard =
      event.target instanceof Node &&
      cardRootRef.current?.contains(event.target) === true;
    if (isButtonClick || !isOnCard) {
      return;
    }
    if (canBuildQuery) {
      dispatch(editCardQuery(dashcard.id));
    } else if (editContent != null) {
      clickToEdit.onClick(event);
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
              [S.hasMenuButton]: hasMenuButton,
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
          onMouseDown={clickToEdit.onMouseDown}
          onClick={handleBuilderClick}
          onContextMenu={handleContextMenu}
        >
          {showsStyleBar && (
            <CardStyleBar dashcard={dashcard} cardRef={cardRootRef} />
          )}
          {hasContextMenu && (
            <CardContextMenu
              position={contextMenuPosition}
              onOpenFromButton={
                hasMenuButton ? setContextMenuPosition : undefined
              }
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
              onEditContent={editContent ?? undefined}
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
          <DropConfirmation dashcardId={dashcard.id} />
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
