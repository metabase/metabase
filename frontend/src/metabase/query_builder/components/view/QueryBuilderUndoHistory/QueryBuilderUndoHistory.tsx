import { type ReactNode, useCallback } from "react";

import {
  UndoHistoryProvider,
  UndoHistoryShortcuts,
} from "metabase/common/undo-history";
import { useDispatch, useSelector } from "metabase/redux";

import {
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

  return (
    <UndoHistoryProvider
      canUndo={canUndo}
      canRedo={canRedo}
      onUndo={handleUndo}
      onRedo={handleRedo}
    >
      <UndoHistoryShortcuts />
      {children}
    </UndoHistoryProvider>
  );
}
