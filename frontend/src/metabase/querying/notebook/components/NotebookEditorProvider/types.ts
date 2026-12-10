import type * as Lib from "metabase-lib";

import type { NotebookStep } from "../../types";

export type NotebookEditorTarget =
  | { type: "new" }
  | { type: "edit"; clause: Lib.ExpressionClause };

export type NotebookEditor = {
  stepId: NotebookStep["id"];
  target: NotebookEditorTarget;
  /** Changes each time the editor opens, so that a new draft starts. */
  session: number;
};

export type NotebookEditorContextValue = {
  activeEditor: NotebookEditor | null;
  openEditor: (
    stepId: NotebookStep["id"],
    target: NotebookEditorTarget,
  ) => void;
  closeEditor: () => void;
  setIsDirty: (isDirty: boolean) => void;
  /** Runs `action` at once, or after the user discards the changed draft. */
  runAfterDiscard: (action: () => void) => void;
  /** Where the open editor can show a side panel, next to the notebook. */
  sidePanelContainer: HTMLElement | null;
};
