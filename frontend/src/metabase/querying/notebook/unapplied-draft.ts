import { createContext, useContext } from "react";

export type UnappliedNotebookDraft = {
  hasChanges: () => boolean;
  discard: () => void;
  keepEditing: () => void;
  cancelPendingAction: () => void;
  runAfterDiscard: (action: () => void) => void;
};

export type UnappliedNotebookDraftHost = {
  /** Returns the function that unregisters the draft. */
  register: (draft: UnappliedNotebookDraft) => () => void;
  runAfterDiscard: (action: () => void) => void;
};

/**
 * Lets the page of the notebook ask before it leaves an inline editor with unapplied
 * changes, for a navigation or for a control outside the notebook.
 */
export const UnappliedNotebookDraftContext =
  createContext<UnappliedNotebookDraftHost | null>(null);

export function useRunAfterUnappliedDraftDiscard() {
  return useContext(UnappliedNotebookDraftContext)?.runAfterDiscard ?? runNow;
}

function runNow(action: () => void) {
  action();
}
