import { useEffect, useMemo, useRef } from "react";
import { useLatest } from "react-use";

import { useLazyGetAdhocQueryQuery } from "metabase/api";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import { normalizeParameters } from "metabase-lib/v1/parameters/utils/parameter-values";
import type { CardId, Dataset, DatasetQuery } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import type { QueryEditorUiState, SelectionRange } from "../../types";
import { locationToPosition } from "../use-query-controls";

export function useQueryResults(
  question: Question,
  uiState: QueryEditorUiState,
  onChangeUiState: (newUiState: QueryEditorUiState) => void,
  onRunQueryStart?: (query: DatasetQuery) => boolean | void,
  editedQuestionId?: CardId,
) {
  const { lastRunResult, lastRunQuery } = uiState;
  const [runAdhocQuery, { isFetching: isRunning = false }] =
    useLazyGetAdhocQueryQuery();
  const abortRef = useRef<() => void>(undefined);
  const uiStateRef = useLatest(uiState);

  const { lastRunQuestion, rawSeries, isRunnable, isResultDirty } =
    useMemo(() => {
      const lastRunQuestion = lastRunQuery
        ? Question.create({
            metadata: question.metadata(),
            dataset_query: lastRunQuery,
            cardType: question.type(),
            display: question.display(),
            visualization_settings: question.settings(),
          })
        : null;
      const rawSeries =
        lastRunQuestion && lastRunResult
          ? [{ card: lastRunQuestion.card(), data: lastRunResult.data }]
          : null;
      const isRunnable = Lib.canRun(question.query(), question.type());
      const isResultDirty =
        lastRunQuestion == null ||
        !Lib.areQueriesEqual(
          question.datasetQuery(),
          lastRunQuestion.datasetQuery(),
        );

      return {
        lastRunQuestion,
        rawSeries,
        isRunnable,
        isResultDirty,
      };
    }, [question, lastRunResult, lastRunQuery]);

  const runQuery = async () => {
    const runQuestion = getQuestionToRun(question, uiState.selectionRange);
    const lastRunQuery = runQuestion.datasetQuery();
    const shouldRunQuery = onRunQueryStart?.(lastRunQuery) !== false;
    if (!shouldRunQuery) {
      onChangeUiState({ ...uiState, lastRunResult: null, lastRunQuery });
      return;
    }
    const action = runAdhocQuery({
      ...lastRunQuery,
      parameters: normalizeParameters(runQuestion.parameters()),
      question_id: editedQuestionId,
    });
    abortRef.current = action.abort;
    const { data, error } = await action;
    abortRef.current = undefined;

    const lastRunResult = data ?? (hasDataset(error) ? error.data : null);
    onChangeUiState({ ...uiStateRef.current, lastRunResult, lastRunQuery });
  };

  const cancelQuery = () => {
    abortRef.current?.();
    abortRef.current = undefined;
  };

  useEffect(() => {
    return () => abortRef.current?.();
  }, []);

  return {
    result: lastRunResult,
    lastRunQuestion,
    rawSeries,
    isRunnable,
    isRunning,
    isResultDirty,
    runQuery,
    cancelQuery,
  };
}

function getQuestionToRun(
  question: Question,
  selectionRange: SelectionRange[],
): Question {
  const query = question.query();
  if (!Lib.queryDisplayInfo(query).isNative) {
    return question;
  }
  const text = Lib.rawNativeQuery(query);
  const selectedText = selectionRange
    .map(({ start, end }) =>
      text.slice(
        locationToPosition(text, start),
        locationToPosition(text, end),
      ),
    )
    .join("");
  return selectedText
    ? question.setQuery(Lib.withNativeQuery(query, selectedText))
    : question;
}

function hasDataset(value: unknown): value is { data: Dataset } {
  return isObject(value) && "data" in value;
}
