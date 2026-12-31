import cx from "classnames";
import type React from "react";
import { useEffect, useRef } from "react";
import { flushSync } from "react-dom";
import { usePrevious } from "react-use";

import { useToggle } from "metabase/common/hooks/use-toggle";
import { getIsWebApp } from "metabase/embedding/selectors";
import { getFilterItems } from "metabase/querying/filters/components/FilterPanel/utils";
import type { QueryFilterBarHandle } from "metabase/querying/filters/components/QueryFilterBar";
import { useSelector } from "metabase/redux";
import type {
  DatasetEditorTab,
  QueryBuilderMode,
  QueryModalType,
} from "metabase/redux/store";
import { Box, Flex } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";

import { getRequiredFilterState } from "../../../store/selectors";
import { FormulaBarSlotTarget, useIsFormulaBarOpen } from "../FormulaBar";
import { ViewSection } from "../ViewSection";

import ViewTitleHeaderS from "./ViewTitleHeader.module.css";
import {
  AdHocQuestionLeftSide,
  QueryBuilderBackButton,
  QuestionFilterBarHeader,
  QuestionFiltersHeader,
  SavedQuestionLeftSide,
  ViewTitleHeaderRightSide,
} from "./components";

interface ViewTitleHeaderProps {
  question: Question;
  isObjectDetail: boolean;
  isAdditionalInfoVisible?: boolean;
  onOpenQuestionInfo: () => void;
  onSave: (newQuestion: Question) => any;

  isNavBarOpen: boolean;

  originalQuestion?: Question;
  isSummarized?: boolean;

  result?: Dataset;
  queryBuilderMode: QueryBuilderMode;
  isBookmarked: boolean;
  toggleBookmark: () => void;
  isSaved: boolean;
  isModelOrMetric: boolean;
  isRunnable: boolean;
  isRunning: boolean;
  isNativeEditorOpen: boolean;
  isShowingSummarySidebar: boolean;
  isDirty: boolean;
  isResultDirty: boolean;
  isActionListVisible: boolean;
  runQuestionQuery: (opts?: {
    overrideWithQuestion?: Question;
    shouldUpdateUrl?: boolean;
    ignoreCache?: boolean;
  }) => void;
  cancelQuery: () => void;
  onOpenModal: (modalType: QueryModalType) => void;
  editSummary: () => void;
  onCloseSummary: () => void;
  setQueryBuilderMode: (
    mode: QueryBuilderMode,
    opts?: {
      shouldUpdateUrl?: boolean;
      datasetEditorTab?: DatasetEditorTab;
    },
  ) => void;
  areFiltersExpanded: boolean;
  onExpandFilters: () => void;
  onCollapseFilters: () => void;
  isShowingQuestionInfoSidebar: boolean;
  onCloseQuestionInfo: () => void;
  isRequiredFilterPickerOpen?: boolean;
  onRequiredFilterPickerOpenChange?: (opened: boolean) => void;

  updateQuestion: (question: Question, opts?: { run?: boolean }) => void;

  className?: string;
  style?: React.CSSProperties;
}

export function ViewTitleHeader({
  question,
  isObjectDetail,
  isAdditionalInfoVisible,
  onOpenQuestionInfo,
  onSave,
  onOpenModal,
  isNavBarOpen,
  originalQuestion,
  result,
  queryBuilderMode,
  updateQuestion,
  isBookmarked,
  toggleBookmark,
  isRunnable,
  isRunning,
  isNativeEditorOpen,
  isShowingSummarySidebar,
  isDirty,
  isResultDirty,
  isActionListVisible,
  runQuestionQuery,
  cancelQuery,
  editSummary,
  onCloseSummary,
  setQueryBuilderMode,
  isShowingQuestionInfoSidebar,
  onCloseQuestionInfo,
  isRequiredFilterPickerOpen,
  onRequiredFilterPickerOpenChange,
  className,
  style,
}: ViewTitleHeaderProps): React.JSX.Element {
  const isFormulaBarOpen = useIsFormulaBarOpen();
  const requiredFilter = useSelector(getRequiredFilterState);
  const [
    areFiltersExpanded,
    { turnOn: expandFilters, turnOff: collapseFilters, toggle: toggleFilters },
  ] = useToggle(!question?.isSaved());

  const isFilterBarEnabled = useSelector(getIsWebApp);
  const previousQuestion = usePrevious(question);

  const query = question.query();
  const previousQuery = usePrevious(query);
  const { isNative } = Lib.queryDisplayInfo(query);

  const filterBarRef = useRef<QueryFilterBarHandle>(null);

  const handleFocusFilters = () => filterBarRef.current?.focus();

  const handleExpandFilters = () => {
    // A collapsed bar is not mounted: render it now, so there is something to focus.
    flushSync(expandFilters);
    if (getFilterItems(query).length === 0) {
      handleFocusFilters();
    }
  };

  useEffect(() => {
    const isPreviousQuestionNative =
      previousQuery && Lib.queryDisplayInfo(previousQuery).isNative;

    if (isNative || isPreviousQuestionNative) {
      return;
    }

    const filtersCount = Lib.filters(query, -1).length;
    const previousFiltersCount =
      previousQuery && Lib.filters(previousQuery, -1).length;

    if (previousFiltersCount != null && filtersCount > previousFiltersCount) {
      expandFilters();
    }
  }, [
    previousQuestion,
    question,
    expandFilters,
    previousQuery,
    query,
    isNative,
  ]);

  const isSaved = question.isSaved();
  const isModelOrMetric =
    question.type() === "model" || question.type() === "metric";
  const isSummarized = Lib.aggregations(query, -1).length > 0;
  const isFiltersBarForcedOpen = Boolean(requiredFilter?.violation);
  const isFiltersBarExpanded = areFiltersExpanded || isFiltersBarForcedOpen;

  return (
    <>
      <ViewSection
        className={cx(ViewTitleHeaderS.ViewHeaderContainer, className, {
          [ViewTitleHeaderS.isNavBarOpen]: isNavBarOpen,
        })}
        style={style}
        data-testid="qb-header"
      >
        <Flex className={ViewTitleHeaderS.ViewHeaderLeftSideWrapper}>
          <QueryBuilderBackButton mr="sm" />
          {isSaved ? (
            <SavedQuestionLeftSide
              question={question}
              isObjectDetail={isObjectDetail}
              isAdditionalInfoVisible={isAdditionalInfoVisible}
              onOpenQuestionInfo={onOpenQuestionInfo}
              onSave={onSave}
            />
          ) : (
            <AdHocQuestionLeftSide
              question={question}
              isObjectDetail={isObjectDetail}
              isSummarized={isSummarized}
              isNative={isNative}
              originalQuestion={originalQuestion}
              onOpenModal={onOpenModal}
            />
          )}
        </Flex>
        <ViewTitleHeaderRightSide
          question={question}
          result={result}
          queryBuilderMode={queryBuilderMode}
          isBookmarked={isBookmarked}
          isRunnable={isRunnable}
          isRunning={isRunning}
          isNativeEditorOpen={isNativeEditorOpen}
          isShowingSummarySidebar={isShowingSummarySidebar}
          isDirty={isDirty}
          isResultDirty={isResultDirty}
          isActionListVisible={isActionListVisible}
          runQuestionQuery={runQuestionQuery}
          cancelQuery={cancelQuery}
          onOpenModal={onOpenModal}
          editSummary={editSummary}
          onCloseSummary={onCloseSummary}
          setQueryBuilderMode={setQueryBuilderMode}
          toggleBookmark={toggleBookmark}
          onOpenQuestionInfo={onOpenQuestionInfo}
          onCloseQuestionInfo={onCloseQuestionInfo}
          isShowingQuestionInfoSidebar={isShowingQuestionInfoSidebar}
          isObjectDetail={isObjectDetail}
          isSaved={isSaved}
          isModelOrMetric={isModelOrMetric}
          areFiltersExpanded={isFiltersBarExpanded}
          isFiltersBarForcedOpen={isFiltersBarForcedOpen}
          onExpandFilters={handleExpandFilters}
          onCollapseFilters={collapseFilters}
          onToggleFilters={toggleFilters}
          onFocusFilters={handleFocusFilters}
        />
      </ViewSection>
      <Box className={ViewTitleHeaderS.FormulaBarAndFilters}>
        {!isFormulaBarOpen &&
          QuestionFiltersHeader.shouldRender({
            question,
            queryBuilderMode,
          }) &&
          (isFilterBarEnabled ? (
            <QuestionFilterBarHeader
              expanded={isFiltersBarExpanded}
              filterBarRef={filterBarRef}
              question={question}
              requiredFilter={requiredFilter}
              isRequiredFilterPickerOpen={isRequiredFilterPickerOpen}
              onRequiredFilterPickerOpenChange={
                onRequiredFilterPickerOpenChange
              }
              updateQuestion={updateQuestion}
            />
          ) : (
            <QuestionFiltersHeader
              expanded={isFiltersBarExpanded}
              question={question}
              requiredFilter={requiredFilter}
              isRequiredFilterPickerOpen={isRequiredFilterPickerOpen}
              onRequiredFilterPickerOpenChange={
                onRequiredFilterPickerOpenChange
              }
              updateQuestion={updateQuestion}
            />
          ))}
        <FormulaBarSlotTarget className={ViewTitleHeaderS.FormulaBarSlot} />
      </Box>
    </>
  );
}
