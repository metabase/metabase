import { useUnmount } from "react-use";

import * as Lib from "metabase-lib";

import type { NotebookStep } from "../../types";

import { useNotebookEditor } from "./NotebookEditorProvider";

/** The inline editor of a notebook step, which edits one clause or drafts a new one. */
export function useStepEditor(stepId: NotebookStep["id"]) {
  const { activeEditor, isDirty, openEditor, closeEditor, runAfterDiscard } =
    useNotebookEditor();
  const editor = activeEditor?.stepId === stepId ? activeEditor : null;

  useUnmount(() => {
    if (editor !== null) {
      closeEditor();
    }
  });

  const isEdited = (clause: Lib.Clause) =>
    editor?.target.type === "edit" &&
    Lib.isSameClause(editor.target.clause, clause);

  /**
   * Asks before an edited clause goes with its changed draft. With `closesEditor`, an
   * open editor of the step also closes when it edits another clause or a draft, after
   * the same question when its draft has changes.
   */
  const removeClause = (
    clause: Lib.Clause,
    remove: () => void,
    { closesEditor = false }: { closesEditor?: boolean } = {},
  ) => {
    const removesEditor = editor !== null && (closesEditor || isEdited(clause));
    if (removesEditor) {
      runAfterDiscard(() => {
        closeEditor();
        remove();
      });
    } else {
      remove();
    }
  };

  /**
   * A rename is refused while a formula editor of the notebook has unapplied changes, so
   * that the draft can't refer to the old name. Otherwise an open editor closes first.
   */
  const startRename = () => {
    if (isDirty) {
      return false;
    }
    if (activeEditor !== null) {
      closeEditor();
    }
    return true;
  };

  return {
    editor,
    isDraftOpen: editor?.target.type === "new",
    isEdited,
    openClause: (clause: Lib.Expressionable) =>
      openEditor(stepId, { type: "edit", clause }),
    openDraft: (initialClauseName?: Lib.DefinedClauseName) =>
      openEditor(stepId, { type: "new", initialClauseName }),
    closeDraft: () => runAfterDiscard(closeEditor),
    removeClause,
    startRename,
  };
}
