import { useHotkeys } from "@mantine/hooks";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { ConnectedProps } from "react-redux";
import { useMount, usePrevious, useUnmount } from "react-use";
import { t } from "ttag";
import _ from "underscore";

import {
  useCreateBookmarkMutation,
  useDeleteBookmarkMutation,
  useListBookmarksQuery,
  useListTimelinesQuery,
} from "metabase/api";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { isRouteInSync } from "metabase/common/hooks/is-route-in-sync";
import { useCallbackEffect } from "metabase/common/hooks/use-callback-effect";
import { useFavicon } from "metabase/common/hooks/use-favicon";
import { useLoadingTimer } from "metabase/common/hooks/use-loading-timer";
import { useWebNotification } from "metabase/common/hooks/use-web-notification";
import {
  canManageSubscriptions,
  getUser,
  getUserIsAdmin,
} from "metabase/current-user";
import { getIsWebApp } from "metabase/embedding/selectors";
import { usePageTitleWithLoadingTime } from "metabase/hooks/use-page-title";
import {
  MODAL_TYPES,
  VISUALIZATION_SLOW_TIMEOUT,
} from "metabase/querying/constants";
import {
  type UnappliedNotebookDraft,
  UnappliedNotebookDraftContext,
  type UnappliedNotebookDraftHost,
} from "metabase/querying/notebook/unapplied-draft";
import { connect, useSelector, useStore } from "metabase/redux";
import {
  editSummary,
  setIsNativeEditorOpen,
  setUIControls,
} from "metabase/redux/query-builder";
import type { QueryBuilderUIControls, State } from "metabase/redux/store";
import {
  type Action,
  type Location,
  useLocation,
  useNavigate,
  useNavigationType,
  useParams,
} from "metabase/router";
import { getIsNavbarOpen } from "metabase/selectors/app";
import { getSetting } from "metabase/settings";
import { useForceUpdate } from "metabase/utils/use-force-update";
import type { Series } from "metabase-types/api";

import {
  cancelQuery,
  cancelQuestionChanges,
  closeObjectDetail,
  closeQbNewbModal,
  closeSnippetModal,
  deselectTimelineEvents,
  followForeignKey,
  initializeQB,
  insertSnippet,
  loadObjectDetailFKReferences,
  locationChanged,
  navigateToNewCardInsideQB,
  onCancelCreateNewModel,
  onModelPersistenceChange,
  onReplaceAllVisualizationSettings,
  onUpdateVisualizationSettings,
  openDataReferenceAtQuestion,
  openSnippetModalWithSelectedText,
  openTimelinesFromChart,
  popDataReferenceStack,
  pushDataReferenceStack,
  queryCompleted,
  queryErrored,
  resetRowZoom,
  runDirtyQuestionQuery,
  runOrCancelQuestionOrSelectedQuery,
  runQuestionQuery,
  selectTimelineEvents,
  setCurrentState,
  setDatasetEditorTab,
  setDidFirstNonTableChartRender,
  setIsShowingSnippetSidebar,
  setLimit,
  setMetadataDiff,
  setModalSnippet,
  setNativeEditorSelectedRange,
  setNotebookNativePreviewSidebarWidth,
  setParameterValueFromWidget,
  setParameterValueToDefault,
  setQuery,
  setQueryBuilderMode,
  setSnippetCollectionId,
  setTemplateTag,
  setTemplateTagConfig,
  softReloadCard,
  toggleDataReference,
  toggleSnippetSidebar,
  toggleTemplateTagsEditor,
  turnModelIntoQuestion,
  turnQuestionIntoModel,
  updateQuestion,
  viewNextObjectDetail,
  viewPreviousObjectDetail,
  zoomInRow,
} from "../actions";
import { trackCardBookmarkAdded } from "../analytics";
import { View } from "../components/view/View";
import {
  closeQB,
  navigateBackToDashboard,
  onCloseChartSettings,
  onCloseChartType,
  onCloseQuestionInfo,
  onCloseQuestionSettings,
  onCloseSidebars,
  onCloseSummary,
  onOpenChartSettings,
  onOpenChartType,
  onOpenQuestionInfo,
  onOpenQuestionSettings,
} from "../store/actions";
import { getIsObjectDetail } from "../store/mode-selectors";
import {
  getCard,
  getDataReferenceStack,
  getDocumentTitle,
  getEmbeddedParameterVisibilityGetter,
  getFirstQueryResult,
  getIsActionListVisible,
  getIsAdditionalInfoVisible,
  getIsDirty,
  getIsHeaderVisible,
  getIsLiveResizable,
  getIsLoadingComplete,
  getIsResultDirty,
  getIsRunnable,
  getIsTimeseries,
  getLastRunCard,
  getModalSnippet,
  getNativeEditorCursorOffset,
  getNativeEditorSelectedText,
  getOriginalCard,
  getOriginalQuestion,
  getPageFavicon,
  getParameterValues,
  getParameters,
  getQueryResults,
  getQueryStartTime,
  getQuestion,
  getRawSeries,
  getSelectedTimelineEventIds,
  getShouldShowUnsavedChangesWarning,
  getSnippetCollectionId,
  getTableForeignKeyReferences,
  getTimelineEventsVisibility,
  getUiControls,
  getVisualizationSettings,
  getZoomedObjectRowIndex,
  isResultsMetadataDirty,
} from "../store/selectors";
import { isNavigationAllowed, isQueryBuilderUrlUpdate } from "../utils";

import { useCreateQuestion } from "./use-create-question";
import { useRegisterQueryBuilderMetabotContext } from "./use-register-query-builder-metabot-context";
import { useSaveQuestion } from "./use-save-question";

const mapStateToProps = (state: State) => {
  return {
    user: getUser(state),
    canManageSubscriptions: canManageSubscriptions(state),
    isAdmin: getUserIsAdmin(state),

    question: getQuestion(state),
    originalQuestion: getOriginalQuestion(state),
    lastRunCard: getLastRunCard(state),

    parameterValues: getParameterValues(state),

    tableForeignKeyReferences: getTableForeignKeyReferences(state),

    card: getCard(state),
    originalCard: getOriginalCard(state),

    timelineEventsVisibility: getTimelineEventsVisibility(state),
    selectedTimelineEventIds: getSelectedTimelineEventIds(state),

    result: getFirstQueryResult(state),
    results: getQueryResults(state),
    rawSeries: getRawSeries(state),

    uiControls: getUiControls(state),
    ...state.qb.uiControls,
    dataReferenceStack: getDataReferenceStack(state),

    isDirty: getIsDirty(state),
    isObjectDetail: getIsObjectDetail(state),
    isNavBarOpen: getIsNavbarOpen(state),
    isLiveResizable: getIsLiveResizable(state),
    isTimeseries: getIsTimeseries(state),
    isHeaderVisible: getIsHeaderVisible(state),
    isActionListVisible: getIsActionListVisible(state),
    isAdditionalInfoVisible: getIsAdditionalInfoVisible(state),

    parameters: getParameters(state),

    isRunnable: getIsRunnable(state),
    isResultDirty: getIsResultDirty(state),
    isMetadataDirty: isResultsMetadataDirty(state),

    visualizationSettings: getVisualizationSettings(state),

    queryStartTime: getQueryStartTime(state),
    nativeEditorCursorOffset: getNativeEditorCursorOffset(state),
    nativeEditorSelectedText: getNativeEditorSelectedText(state),
    modalSnippet: getModalSnippet(state),
    snippetCollectionId: getSnippetCollectionId(state),
    documentTitle: getDocumentTitle(state),
    pageFavicon: getPageFavicon(state),
    isLoadingComplete: getIsLoadingComplete(state),

    zoomedRowIndex: getZoomedObjectRowIndex(state),

    reportTimezone: getSetting(state, "report-timezone-long"),
    didFirstNonTableChartGenerated: getSetting(
      state,
      "non-table-chart-generated",
    ),

    getEmbeddedParameterVisibility: getEmbeddedParameterVisibilityGetter(state),
  };
};

const mapDispatchToProps = {
  closeQB,
  closeQbNewbModal,
  navigateBackToDashboard,
  onCloseChartSettings,
  onCloseChartType,
  onCloseQuestionInfo,
  onCloseQuestionSettings,
  onCloseSidebars,
  onCloseSummary,
  editSummary,
  onOpenChartSettings,
  onOpenChartType,
  onOpenQuestionInfo,
  onOpenQuestionSettings,
  onOpenTimelines: openTimelinesFromChart,
  setIsNativeEditorOpen,
  setParameterValue: setParameterValueFromWidget,
  setUIControls,

  cancelQuery,
  cancelQuestionChanges,
  closeObjectDetail,
  closeSnippetModal,
  deselectTimelineEvents,
  followForeignKey,
  initializeQB,
  insertSnippet,
  loadObjectDetailFKReferences,
  locationChanged,
  navigateToNewCardInsideQB,
  onCancelCreateNewModel,
  onModelPersistenceChange,
  onReplaceAllVisualizationSettings,
  onUpdateVisualizationSettings,
  openDataReferenceAtQuestion,
  openSnippetModalWithSelectedText,
  popDataReferenceStack,
  pushDataReferenceStack,
  queryCompleted,
  queryErrored,
  resetRowZoom,
  runDirtyQuestionQuery,
  runOrCancelQuestionOrSelectedQuery,
  runQuestionQuery,
  selectTimelineEvents,
  setCurrentState,
  setDatasetEditorTab,
  setQuery,
  setDidFirstNonTableChartRender,
  setIsShowingSnippetSidebar,
  setLimit,
  setMetadataDiff,
  setModalSnippet,
  setNativeEditorSelectedRange,
  setNotebookNativePreviewSidebarWidth,
  setParameterValueToDefault,
  setQueryBuilderMode,
  setSnippetCollectionId,
  setTemplateTag,
  setTemplateTagConfig,
  softReloadCard,
  toggleDataReference,
  toggleSnippetSidebar,
  toggleTemplateTagsEditor,
  turnModelIntoQuestion,
  turnQuestionIntoModel,
  updateQuestion,
  viewNextObjectDetail,
  viewPreviousObjectDetail,
  zoomInRow,
};

const connector = connect(mapStateToProps, mapDispatchToProps);
type ReduxProps = ConnectedProps<typeof connector>;

type QueryBuilderInnerProps = ReduxProps;

function QueryBuilderInner(props: QueryBuilderInnerProps) {
  const location = useLocation();
  const navigate = useNavigate();
  const params = useParams();
  const navigationType = useNavigationType();
  const { data: bookmarks = [] } = useListBookmarksQuery();
  const [createBookmarkMutation] = useCreateBookmarkMutation();
  const [deleteBookmarkMutation] = useDeleteBookmarkMutation();

  useFavicon({ favicon: props.pageFavicon ?? null });
  useListTimelinesQuery({ include: "events" });

  const {
    uiControls,
    initializeQB,
    locationChanged,
    setUIControls,
    runOrCancelQuestionOrSelectedQuery,
    cancelQuery,
    card,
    isAdmin,
    isLoadingComplete,
    closeQB,
    queryBuilderMode,
    didFirstNonTableChartGenerated,
    setDidFirstNonTableChartRender,
    documentTitle,
    queryStartTime,
  } = props;

  const isBookmarked = bookmarks.some(
    (bookmark) => bookmark.type === "card" && bookmark.item_id === card?.id,
  );

  usePageTitleWithLoadingTime(documentTitle || card?.name || t`Question`, {
    titleIndex: 1,
    startTime: queryStartTime,
    isRunning: uiControls.isRunning,
  });

  const didTrackFirstNonTableChartGeneratedRef = useRef(
    didFirstNonTableChartGenerated,
  );
  const handleVisualizationRendered = useCallback(
    (series: Series) => {
      const isNonTable = series[0].card.display !== "table";
      if (
        isAdmin &&
        !didFirstNonTableChartGenerated &&
        !didTrackFirstNonTableChartGeneratedRef.current &&
        isNonTable
      ) {
        if (card?.display) {
          setDidFirstNonTableChartRender(card.display);
        }
        didTrackFirstNonTableChartGeneratedRef.current = true;
      }
    },
    [
      isAdmin,
      card?.display,
      didFirstNonTableChartGenerated,
      setDidFirstNonTableChartRender,
    ],
  );

  const forceUpdate = useForceUpdate();
  const forceUpdateDebounced = useMemo(
    () => _.debounce(forceUpdate, 400),
    [forceUpdate],
  );
  const timeout = useRef<number>(undefined);

  const previousUIControls = usePrevious(uiControls);
  const previousLocation = usePrevious(location);

  const closeModal = useCallback(
    () => setUIControls({ modal: null }),
    [setUIControls],
  );

  const onClickBookmark = () => {
    const { card } = props;
    if (!card) {
      return;
    }

    if (!isBookmarked) {
      trackCardBookmarkAdded(card);
      createBookmarkMutation({ id: card.id, type: "card" });
    } else {
      deleteBookmarkMutation({ id: card.id, type: "card" });
    }
  };

  /**
   * Navigation is scheduled so that LeaveRouteConfirmModal's isEnabled
   * prop has a chance to re-compute on re-render
   */
  const [isCallbackScheduled, scheduleCallback] = useCallbackEffect();

  const handleCreate = useCreateQuestion({ scheduleCallback });

  const handleSave = useSaveQuestion({ scheduleCallback });

  useMount(() => {
    // Prevent initializing the query builder if the route is out of sync
    // metabase#65500
    if (!isRouteInSync(location.pathname)) {
      return;
    }

    initializeQB(location, params);
  });

  useRegisterQueryBuilderMetabotContext();

  useEffect(() => {
    window.addEventListener("resize", forceUpdateDebounced);
    return () => window.removeEventListener("resize", forceUpdateDebounced);
  });

  const shouldShowUnsavedChangesWarning = useSelector(
    getShouldShowUnsavedChangesWarning,
  );

  useUnmount(() => {
    cancelQuery();
    closeModal();
    closeQB();
    clearTimeout(timeout.current);
  });

  useEffect(() => {
    const { isShowingDataReference, isShowingTemplateTagsEditor } = uiControls;
    const {
      isShowingDataReference: wasShowingDataReference,
      isShowingTemplateTagsEditor: wasShowingTemplateTagsEditor,
    } = previousUIControls ?? {};

    if (
      isShowingDataReference !== wasShowingDataReference ||
      isShowingTemplateTagsEditor !== wasShowingTemplateTagsEditor
    ) {
      // when the data reference is toggled we need to trigger a rerender after a short delay in order to
      // ensure that some components are updated after the animation completes (e.g. card visualization)
      timeout.current = window.setTimeout(forceUpdateDebounced, 300);
    }
  }, [uiControls, previousUIControls, forceUpdateDebounced]);

  useEffect(() => {
    if (previousLocation && location !== previousLocation) {
      locationChanged(previousLocation, location, params, navigationType);
    }
  }, [location, params, previousLocation, navigationType, locationChanged]);

  const [isShowingToaster, setIsShowingToaster] = useState(false);

  const { isRunning } = uiControls;

  const onTimeout = useCallback(() => {
    if ("Notification" in window && Notification.permission === "default") {
      setIsShowingToaster(true);
    }
  }, []);

  useLoadingTimer(isRunning, {
    timer: VISUALIZATION_SLOW_TIMEOUT,
    onTimeout,
  });

  const { requestPermission, showNotification } = useWebNotification();

  useEffect(() => {
    if (isLoadingComplete) {
      setIsShowingToaster(false);

      if (
        "Notification" in window &&
        Notification.permission === "granted" &&
        document.hidden
      ) {
        showNotification(
          t`All Set! Your question is ready.`,
          t`${card?.name} is loaded.`,
        );
      }
    }
  }, [isLoadingComplete, showNotification, card?.name]);

  const onConfirmToast = useCallback(async () => {
    await requestPermission();
    setIsShowingToaster(false);
  }, [requestPermission]);

  const onDismissToast = useCallback(() => {
    setIsShowingToaster(false);
  }, []);

  const store = useStore();
  const isCallbackScheduledRef = useRef(isCallbackScheduled);
  isCallbackScheduledRef.current = isCallbackScheduled;

  const isWebApp = useSelector(getIsWebApp);
  const unappliedDraftRef = useRef<UnappliedNotebookDraft | null>(null);
  const registerUnappliedDraft = useCallback(
    (draft: UnappliedNotebookDraft) => {
      unappliedDraftRef.current = draft;
      return () => {
        if (unappliedDraftRef.current === draft) {
          unappliedDraftRef.current = null;
        }
      };
    },
    [],
  );
  const draftHost = useMemo<UnappliedNotebookDraftHost>(
    () => ({
      register: registerUnappliedDraft,
      runAfterDiscard(action) {
        const draft = unappliedDraftRef.current;
        if (draft) {
          draft.runAfterDiscard(action);
        } else {
          action();
        }
      },
    }),
    [registerUnappliedDraft],
  );
  const openModal = useCallback(
    (modal: QueryBuilderUIControls["modal"]) => {
      const open = () => setUIControls({ modal });
      if (modal === MODAL_TYPES.SAVE || modal === MODAL_TYPES.CLONE) {
        draftHost.runAfterDiscard(open);
      } else {
        open();
      }
    },
    [draftHost, setUIControls],
  );

  const hasUnappliedDraft = useCallback(
    () => unappliedDraftRef.current?.hasChanges() ?? false,
    [],
  );
  const discardUnappliedDraft = useCallback(
    () => unappliedDraftRef.current?.discard(),
    [],
  );
  const handleLeaveConfirmOpenChange = useCallback((opened: boolean) => {
    if (opened) {
      unappliedDraftRef.current?.cancelPendingAction();
    }
  }, []);
  const keepEditingUnappliedDraft = useCallback(() => {
    if (hasUnappliedDraft()) {
      unappliedDraftRef.current?.keepEditing();
    }
  }, [hasUnappliedDraft]);

  // Decide blocking from the store at call time, not from values captured in
  // render. React 19 can run a Back navigation against a render that has not
  // committed the freshly-dirtied question yet, so a render-captured decision
  // reads the question as clean and lets the navigation through without the
  // discard prompt (metabase#76382).
  const isBlocking = useCallback(
    (location: Location | undefined, historyAction: Action) => {
      const state = store.getState();
      if (isCallbackScheduledRef.current) {
        return false;
      }
      // a draft lives only in the mounted editor, so only the builder's own URL sync keeps it
      if (hasUnappliedDraft()) {
        return !isQueryBuilderUrlUpdate(
          location,
          historyAction,
          state.qb.currentState,
        );
      }
      if (!getShouldShowUnsavedChangesWarning(state)) {
        return false;
      }
      return !isNavigationAllowed({
        destination: location,
        question: getQuestion(state),
        isNewQuestion: !getOriginalQuestion(state),
      });
    },
    [store, hasUnappliedDraft],
  );

  const handleCmdEnter = () => {
    if (queryBuilderMode !== "notebook") {
      runOrCancelQuestionOrSelectedQuery();
    }
  };

  useHotkeys([["mod+Enter", handleCmdEnter]], []);

  return (
    <UnappliedNotebookDraftContext.Provider value={isWebApp ? draftHost : null}>
      <View
        {...props}
        onChangeLocation={navigate}
        modal={uiControls.modal}
        recentlySaved={uiControls.recentlySaved}
        onOpenModal={openModal}
        onCloseModal={closeModal}
        onSave={handleSave}
        onCreate={handleCreate}
        handleResize={forceUpdateDebounced}
        isBookmarked={isBookmarked}
        toggleBookmark={onClickBookmark}
        onDismissToast={onDismissToast}
        onConfirmToast={onConfirmToast}
        isShowingToaster={isShowingToaster}
        onVisualizationRendered={handleVisualizationRendered}
      />

      <LeaveRouteConfirmModal
        isEnabled={shouldShowUnsavedChangesWarning && !isCallbackScheduled}
        isBlocking={isBlocking}
        checksOwnRoute={hasUnappliedDraft}
        onConfirm={discardUnappliedDraft}
        onClose={keepEditingUnappliedDraft}
        onOpenChange={handleLeaveConfirmOpenChange}
      />
    </UnappliedNotebookDraftContext.Provider>
  );
}

export const QueryBuilder = connector(QueryBuilderInner);
