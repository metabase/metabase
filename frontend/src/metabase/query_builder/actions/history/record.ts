import type {
  UndoHistoryExtensionRecordInput,
  UndoHistoryExtensions,
} from "metabase/common/undo-history";
import type {
  Dispatch,
  GetState,
  QuestionHistorySnapshot,
} from "metabase/redux/store";
import type { ParameterId, ParameterValueOrArray } from "metabase-types/api";

import {
  recordQuestionHistoryEntry,
  setParameterValue,
} from "../../store/actions";
import {
  getIsQuestionHistoryEnabled,
  getQuestionHistorySnapshot,
} from "../../store/selectors";

export type QuestionHistoryRecordOptions = {
  source: string;
  coalesceKey?: string;
  extensions?: UndoHistoryExtensions;
};

/**
 * Adds an undo step from `before` to the current question state.
 * Nothing is added when `before` is `null`, when neither the question nor `options.extensions` changes,
 * or when the question history is off (the model editor, a query that cannot be edited).
 */
export const recordQuestionChange =
  (
    before: QuestionHistorySnapshot | null,
    options: QuestionHistoryRecordOptions,
  ) =>
  (dispatch: Dispatch, getState: GetState) => {
    const state = getState();
    const after = getQuestionHistorySnapshot(state);
    if (
      before == null ||
      after == null ||
      !getIsQuestionHistoryEnabled(state)
    ) {
      return;
    }
    dispatch(
      recordQuestionHistoryEntry({
        before,
        after,
        ...options,
        recordedAt: Date.now(),
      }),
    );
  };

/** Adds an undo step in which only extension state changes. */
export const recordQuestionExtensionState =
  (input: UndoHistoryExtensionRecordInput) =>
  (dispatch: Dispatch, getState: GetState) => {
    dispatch(
      recordQuestionChange(getQuestionHistorySnapshot(getState()), input),
    );
  };

/**
 * Sets the value of a SQL variable widget as an undoable change. Changes to one widget make one step
 * while each comes within `UNDO_HISTORY_COALESCE_WINDOW_MS` of the one before.
 */
export const setParameterValueFromWidget =
  (parameterId: ParameterId, value: ParameterValueOrArray | null) =>
  (dispatch: Dispatch, getState: GetState) => {
    const before = getQuestionHistorySnapshot(getState());
    dispatch(setParameterValue(parameterId, value));
    dispatch(
      recordQuestionChange(before, {
        source: "parameter",
        coalesceKey: `parameter:${parameterId}`,
      }),
    );
  };
