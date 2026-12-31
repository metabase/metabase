import { useCallback, useMemo } from "react";

import {
  getPreExistingQuestionId,
  getRequiredFilterState,
} from "metabase/querying/required-filter";
import * as Lib from "metabase-lib";
import type { DatasetQuery } from "metabase-types/api";

import type { QueryEditorUiOptions, QueryEditorUiState } from "../../types";
import { useQueryControls } from "../use-query-controls";
import { useQueryMetadata } from "../use-query-metadata";
import { useQueryQuestion } from "../use-query-question";
import { useQueryResults } from "../use-query-results";

type UseQueryEditorProps = {
  query: Lib.Query;
  uiState: QueryEditorUiState;
  uiOptions?: QueryEditorUiOptions;
  onChangeQuery: (newQuery: Lib.Query) => void;
  onChangeUiState: (newUiState: QueryEditorUiState) => void;
  onRunQueryStart?: (query: DatasetQuery) => boolean | void;
};

export function useQueryEditor({
  query,
  uiState,
  uiOptions,
  onChangeQuery,
  onChangeUiState,
  onRunQueryStart,
}: UseQueryEditorProps) {
  const { question, setQuestion, setParameterValues, parameterValues } =
    useQueryQuestion(query, uiOptions, onChangeQuery);
  const { isLoading, error } = useQueryMetadata(question);
  const requiredFilterOptions = uiOptions?.requiredFilter;
  const requiredFilter = useMemo(
    () =>
      requiredFilterOptions
        ? getRequiredFilterState(
            question,
            requiredFilterOptions.originalQuestion,
          )
        : undefined,
    [question, requiredFilterOptions],
  );
  const editedQuestionId = useMemo(
    () =>
      getPreExistingQuestionId(
        requiredFilterOptions?.originalQuestion,
        question,
      ),
    [requiredFilterOptions?.originalQuestion, question],
  );
  const {
    result,
    lastRunQuestion,
    rawSeries,
    isRunnable: isQueryRunnable,
    isRunning,
    isResultDirty,
    runQuery: runQueryResults,
    cancelQuery,
  } = useQueryResults(
    question,
    uiState,
    onChangeUiState,
    onRunQueryStart,
    editedQuestionId,
  );
  const renderedEditedQuestionId = useMemo(
    () =>
      lastRunQuestion
        ? getPreExistingQuestionId(
            requiredFilterOptions?.originalQuestion,
            lastRunQuestion,
          )
        : editedQuestionId,
    [
      requiredFilterOptions?.originalQuestion,
      lastRunQuestion,
      editedQuestionId,
    ],
  );
  const isRunnable = isQueryRunnable && !requiredFilter?.violation;
  const runQuery = useCallback(async () => {
    if (requiredFilter?.violation != null) {
      return;
    }
    await runQueryResults();
  }, [requiredFilter?.violation, runQueryResults]);
  const {
    selectedText,
    openModal,
    setSelectionRange,
    setModalSnippet,
    openSnippetModalWithSelectedText,
    insertSnippet,
    convertToNative,
    toggleDataReferenceSidebar,
    toggleSnippetSidebar,
    toggleNativeQuerySidebar,
    toggleTemplateTagsSidebar,
    togglePreviewQueryModal,
  } = useQueryControls(question, uiState, setQuestion, onChangeUiState);
  const { isNative } = Lib.queryDisplayInfo(question.query());

  return {
    question,
    requiredFilter,
    editedQuestionId,
    renderedEditedQuestionId,
    error,
    result,
    rawSeries,
    selectedText,
    isLoading,
    isNative,
    isRunnable,
    isRunning,
    isResultDirty,
    setQuestion,
    setParameterValues,
    runQuery,
    cancelQuery,
    openModal,
    setSelectionRange,
    setModalSnippet,
    openSnippetModalWithSelectedText,
    parameterValues,
    insertSnippet,
    convertToNative,
    toggleDataReferenceSidebar,
    toggleSnippetSidebar,
    togglePreviewQueryModal,
    toggleNativeQuerySidebar,
    toggleTemplateTagsSidebar,
  };
}
