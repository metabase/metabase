import { type ReactNode, useCallback } from "react";

import {
  type UndoHistoryExtensionRecordInput,
  UndoHistoryProvider,
  UndoHistoryShortcuts,
} from "metabase/common/undo-history";
import { useDispatch, useSelector } from "metabase/redux";

import {
  recordQuestionExtensionState,
  redoQuestionChange,
  undoQuestionChange,
} from "../../../actions/history";
import {
  getCanRedoQuestionChange,
  getCanUndoQuestionChange,
} from "../../../store/selectors";

type QueryBuilderUndoHistoryProps = {
  children?: ReactNode;
};

/** Gives the question's undo history and its keyboard shortcuts to the query builder view. */
export function QueryBuilderUndoHistory({
  children,
}: QueryBuilderUndoHistoryProps) {
  const dispatch = useDispatch();
  const canUndo = useSelector(getCanUndoQuestionChange);
  const canRedo = useSelector(getCanRedoQuestionChange);

  const handleUndo = useCallback(
    () => dispatch(undoQuestionChange()),
    [dispatch],
  );
  const handleRedo = useCallback(
    () => dispatch(redoQuestionChange()),
    [dispatch],
  );
  const handleRecordExtensionState = useCallback(
    (input: UndoHistoryExtensionRecordInput) =>
      dispatch(recordQuestionExtensionState(input)),
    [dispatch],
  );

  return (
    <UndoHistoryProvider
      canUndo={canUndo}
      canRedo={canRedo}
      onUndo={handleUndo}
      onRedo={handleRedo}
      onRecordExtensionState={handleRecordExtensionState}
    >
      <UndoHistoryShortcuts />
      {children}
    </UndoHistoryProvider>
  );
}
