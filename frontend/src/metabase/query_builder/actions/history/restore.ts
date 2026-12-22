import _ from "underscore";

import { selectQuestionFromCardBuilder } from "metabase/metadata-store";
import { loadMetadataForCard } from "metabase/questions/actions";
import { setUIControls } from "metabase/redux/query-builder";
import type {
  Dispatch,
  GetState,
  QuestionHistorySnapshot,
  State,
} from "metabase/redux/store";
import { clone } from "metabase/utils/clone";
import * as Lib from "metabase-lib";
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
  (dispatch: Dispatch, getState: GetState) => {
    dispatch(cancelQuery());
    dispatch(cancelSummaryFormulaRequests());

    const buildQuestion = selectQuestionFromCardBuilder(getState());
    const isNativeCard = (card: Card | UnsavedCard) =>
      Lib.queryDisplayInfo(buildQuestion(card).query()).isNative;
    const card = clone(
      getCardToRestore({
        snapshot,
        current,
        originalCard: getOriginalCard(getState()),
        areBothNative:
          isNativeCard(snapshot.card) && isNativeCard(current.card),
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
  (move: HistoryMove) => (dispatch: Dispatch, getState: GetState) => {
    const state = getState();
    const canMove =
      move === "undo"
        ? getCanUndoQuestionChange(state)
        : getCanRedoQuestionChange(state);
    const current = getQuestionHistorySnapshot(state);
    if (!canMove || current == null) {
      return;
    }

    dispatch(
      move === "undo" ? undoQuestionHistoryEntry() : redoQuestionHistoryEntry(),
    );
    const entry = getQuestionHistory(getState()).present;
    if (entry == null) {
      return;
    }

    dispatch(restoreQuestionSnapshot(entry.snapshot, current));
  };

/** Restores the question state before the last recorded change. Does nothing when there is nothing to undo. */
export const undoQuestionChange = () => moveInQuestionHistory("undo");

/** Restores the question state after the last undone change. Does nothing when there is nothing to redo. */
export const redoQuestionChange = () => moveInQuestionHistory("redo");
