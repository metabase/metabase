import type * as Lib from "metabase-lib";

import type { NotebookStep } from "../../types";

export type NotebookEditorTarget =
  | {
      type: "new";
      initialExpressionClause?: Lib.DefinedClauseName;
      /** The editor closes with any of these clauses, e.g. the filters next to its draft */
      dependsOn?: Lib.Clause[];
    }
  | { type: "edit"; clause: Lib.Expressionable };

export type NotebookEditor = {
  stepId: NotebookStep["id"];
  target: NotebookEditorTarget;
  /** Changes each time the editor opens, so that a new draft starts. */
  session: number;
};

export type EditorFocusRequest = { session: number };

export type NotebookEditorContextValue = {
  activeEditor: NotebookEditor | null;
  isDirty: boolean;
  isDiscardPending: boolean;
  focusRequest: EditorFocusRequest | null;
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
