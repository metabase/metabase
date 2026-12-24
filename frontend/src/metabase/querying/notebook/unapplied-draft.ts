import { createContext } from "react";

export type UnappliedNotebookDraft = {
  hasChanges: () => boolean;
  discard: () => void;
  keepEditing: () => void;
  cancelPendingAction: () => void;
};

/**
 * Lets the page of the notebook ask before it leaves an inline editor with unapplied
 * changes. The notebook registers its draft, and calls the returned function to unregister it.
 */
export const UnappliedNotebookDraftContext = createContext<
  ((draft: UnappliedNotebookDraft) => () => void) | null
>(null);
