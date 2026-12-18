import { getPreExistingQuestionId } from "metabase/querying/required-filter";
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
  const editedQuestionId = getPreExistingQuestionId(
    uiOptions?.requiredFilter?.originalQuestion,
  );
  const {
    result,
    rawSeries,
    isRunnable,
    isRunning,
    isResultDirty,
    runQuery,
    cancelQuery,
  } = useQueryResults(
    question,
    uiState,
    onChangeUiState,
    onRunQueryStart,
    editedQuestionId,
  );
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
    editedQuestionId,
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
