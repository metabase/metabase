import { useElementSize } from "@mantine/hooks";
import cx from "classnames";
import { useCallback, useMemo } from "react";
import { useLatest } from "react-use";
import { c } from "ttag";

import { DebouncedFrame } from "metabase/common/components/DebouncedFrame";
import CS from "metabase/css/core/index.css";
import { FixSqlQueryButton } from "metabase/metabot/components/FixSqlQueryButton";
import { HasResultsAlertPrompt } from "metabase/notifications/HasResultsAlertPrompt";
import { SyncedParametersList } from "metabase/parameters/components/SyncedParametersList";
import { Mode } from "metabase/querying/click-actions/Mode";
import { getQueryMode } from "metabase/querying/click-actions/lib/modes";
import { QueryVisualization } from "metabase/querying/components/QueryVisualization";
import type { SelectionRange } from "metabase/querying/editor/types";
import { TimeseriesChrome } from "metabase/querying/filters/components/TimeseriesChrome";
import { RequiredFilterPrompt } from "metabase/querying/required-filter";
import { useDispatch, useSelector } from "metabase/redux";
import { editSummary, setUIControls } from "metabase/redux/query-builder";
import type { QueryBuilderMode, QueryModalType } from "metabase/redux/store";
import { Box } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import type {
  CardId,
  DatabaseId,
  NativeQuerySnippet,
  ParameterId,
} from "metabase-types/api";

import type { UpdateQuestionOpts } from "../../../../actions";
import { useVisualizationResultQBProps } from "../../../../hooks";
import { getRequiredFilterState } from "../../../../store/selectors";
import { ObjectDetailSidesheet } from "../../../ObjectDetailSidesheet";
import { useColumnFormulaBar } from "../../ColumnFormulaBar";
import { ViewFooter } from "../../ViewFooter";
import {
  type SummarySidebarOpenedTriggeredFrom,
  trackSummarySidebarOpened,
} from "../../sidebars/SummarySidebar/analytics";
import { ViewNativeQueryEditor } from "../ViewNativeQueryEditor";

import ViewMainContainerS from "./ViewMainContainer.module.css";
import { withSummarizeColumnCallback } from "./utils";

interface ViewMainContainerProps {
  question: Question;

  nativeEditorSelectedText?: string;
  modalSnippet?: NativeQuerySnippet;
  highlightedLineNumbers?: number[];

  isInitiallyOpen?: boolean;
  isNativeEditorOpen: boolean;
  isRunnable: boolean;
  isRunning: boolean;
  isDirty: boolean;
  isResultDirty: boolean;

  isShowingSummarySidebar: boolean;
  isShowingDataReference: boolean;
  isShowingTemplateTagsEditor: boolean;
  isShowingSnippetSidebar: boolean;

  readOnly?: boolean;
  canChangeDatabase?: boolean;
  resizable?: boolean;

  editorContext?: "question";

  runQuery: () => void;
  toggleEditor: () => void;
  handleResize: () => void;
  setQuery: (query: Lib.Query) => void;
  runQuestionQuery: (opts?: {
    overrideWithQuestion?: Question;
    shouldUpdateUrl?: boolean;
  }) => void;
  setNativeEditorSelectedRange: (range: SelectionRange[]) => void;
  openDataReferenceAtQuestion: (id: CardId) => void;
  openSnippetModalWithSelectedText: () => void;
  insertSnippet: (snippet: NativeQuerySnippet) => void;
  setIsNativeEditorOpen?: (isOpen: boolean) => void;
  setParameterValue: (parameterId: ParameterId, value: string) => void;
  setParameterValueToDefault: (parameterId: ParameterId) => void;
  onOpenModal: (modalType: QueryModalType) => void;
  toggleDataReference: () => void;
  toggleTemplateTagsEditor: () => void;
  toggleSnippetSidebar: () => void;
  cancelQuery?: () => void;
  closeSnippetModal: () => void;
  onSetDatabaseId?: (id: DatabaseId) => void;

  queryBuilderMode: QueryBuilderMode;
  showLeftSidebar: boolean;
  showRightSidebar: boolean;
  isLiveResizable: boolean;
  parameters: UiParameter[];

  onOpenRequiredFilterPicker?: () => void;
  updateQuestion: (question: Question, opts?: UpdateQuestionOpts) => void;
}

export const ViewMainContainer = (props: ViewMainContainerProps) => {
  const dispatch = useDispatch();
  const {
    queryBuilderMode,
    question,
    isDirty,
    isShowingSummarySidebar,
    showLeftSidebar,
    showRightSidebar,
    parameters,
    setParameterValue,
    isLiveResizable,
    updateQuestion,
  } = props;

  const visualizationResultProps = useVisualizationResultQBProps();
  const requiredFilter = useSelector(getRequiredFilterState);
  const requiredFilterViolation = requiredFilter?.violation;

  const { ref: mainRef, height: mainHeight } = useElementSize();
  const { ref: footerRef, height: footerHeight } = useElementSize();

  const summaryStateRef = useLatest({ question, isShowingSummarySidebar });
  const trackSummaryOpened = useCallback(
    (triggeredFrom: SummarySidebarOpenedTriggeredFrom) => {
      const { question, isShowingSummarySidebar } = summaryStateRef.current;
      if (!isShowingSummarySidebar) {
        trackSummarySidebarOpened(question, triggeredFrom);
      }
    },
    [summaryStateRef],
  );
  const handleEditSummary = useCallback(() => {
    trackSummaryOpened("chart_placeholder");
    dispatch(editSummary());
  }, [dispatch, trackSummaryOpened]);
  const handleEditSummaryFormula = useCallback(
    (expression: Lib.ExpressionClause) => {
      trackSummaryOpened("column_header");
      dispatch(editSummary());
      dispatch(setUIControls({ summaryFormulaToEdit: expression }));
    },
    [dispatch, trackSummaryOpened],
  );
  const columnFormula = useColumnFormulaBar({
    question,
    readOnly: props.readOnly,
    isActive: queryBuilderMode === "view",
    onQuestionChange: (nextQuestion, { isNewColumn }) => {
      if (isNewColumn) {
        dispatch(setUIControls({ scrollToLastColumn: true }));
      }
      updateQuestion(nextQuestion, {
        run: true,
        isInPlaceColumnChange: !isNewColumn,
      });
    },
    onEditSummaryFormula: handleEditSummaryFormula,
  });
  const { isNative, isEditable } = Lib.queryDisplayInfo(question.query());
  const canAddRequiredFilter =
    !props.readOnly && isEditable && !question.isArchived();
  const { open: onAddColumn, mapClickActions } = columnFormula;
  const clickActionMode = useMemo(
    () =>
      new Mode(getQueryMode, {
        hasColumnShortcutActions: true,
        onAddColumn,
        mapActions: (actions, clicked) =>
          withSummarizeColumnCallback(
            mapClickActions ? mapClickActions(actions, clicked) : actions,
            () => trackSummaryOpened("column_header_summarize"),
          ),
      }),
    [onAddColumn, mapClickActions, trackSummaryOpened],
  );

  if (queryBuilderMode === "notebook") {
    // we need to render main only in view mode
    return;
  }

  const isSidebarOpen = showLeftSidebar || showRightSidebar;

  const availableHeight = mainHeight ? mainHeight - footerHeight : undefined;

  return (
    <Box
      component="main"
      className={cx(ViewMainContainerS.QueryBuilderMain, {
        [ViewMainContainerS.isSidebarOpen]: isSidebarOpen,
      })}
      data-testid="query-builder-main"
      ref={mainRef}
    >
      {isNative ? (
        <ViewNativeQueryEditor {...props} availableHeight={availableHeight} />
      ) : (
        <SyncedParametersList
          className={ViewMainContainerS.StyledSyncedParametersList}
          parameters={parameters}
          dashboardId={question.getDashboardProps().dashboardId}
          setParameterValue={setParameterValue}
          commitImmediately
        />
      )}

      <DebouncedFrame
        className={ViewMainContainerS.StyledDebouncedFrame}
        enabled={!isLiveResizable}
        resetKey={props.isRunning}
      >
        <QueryVisualization
          {...props}
          {...visualizationResultProps}
          scrollToLastColumn={
            visualizationResultProps.scrollToLastColumn &&
            !props.isRunning &&
            !props.isResultDirty
          }
          noHeader
          className={CS.spread}
          mode={clickActionMode}
          hasColumnReordering
          noResultsAction={
            !isDirty && <HasResultsAlertPrompt question={question} />
          }
          errorAction={<FixSqlQueryButton />}
          emptyStateMessage={
            requiredFilterViolation ? (
              <RequiredFilterPrompt
                query={question.query()}
                violation={requiredFilterViolation}
                onTriggerClick={
                  canAddRequiredFilter
                    ? props.onOpenRequiredFilterPicker
                    : undefined
                }
                onAddFilter={
                  canAddRequiredFilter
                    ? (filter) =>
                        updateQuestion(
                          question.setQuery(
                            Lib.filter(question.query(), 0, filter),
                          ),
                          { run: true },
                        )
                    : undefined
                }
                message={(trigger) =>
                  canAddRequiredFilter && props.onOpenRequiredFilterPicker
                    ? c("{0} is a column name")
                        .jt`Pick a value for ${trigger} above to run this question`
                    : c("{0} is a column name")
                        .jt`Add a filter on ${trigger} to run this question`
                }
              />
            ) : undefined
          }
          editSummary={handleEditSummary}
          onUpdateQuestion={updateQuestion}
        />
      </DebouncedFrame>
      <ObjectDetailSidesheet />
      {columnFormula.bar}
      <Box ref={footerRef} className={ViewMainContainerS.Footer}>
        <TimeseriesChrome
          question={question}
          updateQuestion={updateQuestion}
          requiredFilter={requiredFilter}
        />
        <ViewFooter className={CS.flexNoShrink} />
      </Box>
    </Box>
  );
};
