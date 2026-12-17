import _ from "underscore";

import type { UndoHistoryExtensions } from "metabase/common/undo-history";
import { loadMetadataForCard } from "metabase/questions/actions";
import { setUIControls } from "metabase/redux/query-builder";
import type {
  Dispatch,
  GetState,
  QuestionHistorySnapshot,
  State,
} from "metabase/redux/store";
import { clone } from "metabase/utils/clone";
import type { Card, ParameterValuesMap, UnsavedCard } from "metabase-types/api";

import {
  redoQuestionHistoryEntry,
  restoreQuestionCard,
  setParameterValue,
  undoQuestionHistoryEntry,
} from "../../store/actions";
import {
  getCanRedoQuestionChange,
  getCanUndoQuestionChange,
  getIsResultDirty,
  getOriginalCard,
  getQuestion,
  getQuestionHistory,
  getQuestionHistorySnapshot,
} from "../../store/selectors";
import {
  getCardToRestore,
  isSameHistoryCard,
} from "../../utils/question-history";
import { cancelSummaryFormulaRequests } from "../navigation";
import { cancelQuery, runQuestionQuery } from "../querying";
import { updateUrl } from "../url";

type HistoryMove = "undo" | "redo";

export function shouldRunAfterHistoryChange(
  state: State,
  previousCard: Card | UnsavedCard,
  restoredCard: Card | UnsavedCard,
) {
  const question = getQuestion(state);
  return (
    question != null &&
    question.canAutoRun() &&
    !isSameHistoryCard(previousCard, restoredCard) &&
    getIsResultDirty(state)
  );
}

const restoreParameterValues = (
  dispatch: Dispatch,
  currentValues: ParameterValuesMap,
  restoredValues: ParameterValuesMap,
) => {
  const parameterIds = _.union(
    Object.keys(currentValues),
    Object.keys(restoredValues),
  );
  parameterIds
    .filter((id) => !_.isEqual(currentValues[id], restoredValues[id]))
    .forEach((id) =>
      dispatch(setParameterValue(id, restoredValues[id] ?? null)),
    );
};

const restoreQuestionSnapshot =
  (snapshot: QuestionHistorySnapshot, current: QuestionHistorySnapshot) =>
  async (dispatch: Dispatch, getState: GetState) => {
    dispatch(cancelQuery());
    dispatch(cancelSummaryFormulaRequests());

    const card = clone(
      getCardToRestore({
        snapshot,
        current,
        originalCard: getOriginalCard(getState()),
      }),
    );
    // Undo does not change the saved card (`originalCard`), so the dirty check keeps comparing with it.
    dispatch(
      restoreQuestionCard({ card, originalCard: getOriginalCard(getState()) }),
    );
    dispatch(
      setUIControls({
        summaryGeneratedExpressions: snapshot.summaryGeneratedExpressions,
      }),
    );
    restoreParameterValues(
      dispatch,
      current.parameterValues,
      snapshot.parameterValues,
    );
    dispatch(loadMetadataForCard(card));

    if (shouldRunAfterHistoryChange(getState(), current.card, card)) {
      dispatch(runQuestionQuery());
    } else {
      dispatch(updateUrl(null, { replaceState: true }));
    }
  };

const moveInQuestionHistory =
  (move: HistoryMove) =>
  async (
    dispatch: Dispatch,
    getState: GetState,
  ): Promise<UndoHistoryExtensions | null> => {
    const state = getState();
    const canMove =
      move === "undo"
        ? getCanUndoQuestionChange(state)
        : getCanRedoQuestionChange(state);
    const current = getQuestionHistorySnapshot(state);
    if (!canMove || current == null) {
      return null;
    }

    dispatch(
      move === "undo" ? undoQuestionHistoryEntry() : redoQuestionHistoryEntry(),
    );
    const entry = getQuestionHistory(getState()).present;
    if (entry == null) {
      return null;
    }

    await dispatch(restoreQuestionSnapshot(entry.snapshot, current));
    return entry.extensions;
  };

/** Restores the question state before the last recorded change. Resolves to the extension state of that step, or `null` when there is nothing to undo. */
export const undoQuestionChange = () => moveInQuestionHistory("undo");

/** Restores the question state after the last undone change. Resolves to the extension state of that step, or `null` when there is nothing to redo. */
export const redoQuestionChange = () => moveInQuestionHistory("redo");
