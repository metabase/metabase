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
  /** True while the open editor has changes that aren't applied. */
  isDirty: boolean;
  openEditor: (
    stepId: NotebookStep["id"],
    target: NotebookEditorTarget,
  ) => void;
  closeEditor: () => void;
  setIsDirty: (isDirty: boolean) => void;
  /** Runs `action` at once, or after the user discards the changed draft. */
  runAfterDiscard: (action: () => void) => void;
  sidePanelContainer: HTMLElement | null;
};
