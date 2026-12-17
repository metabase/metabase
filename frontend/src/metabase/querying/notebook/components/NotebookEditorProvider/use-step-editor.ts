import { useUnmount } from "react-use";

import * as Lib from "metabase-lib";

import type { NotebookStep, NotebookStepDraftPreview } from "../../types";

import { useNotebookEditor } from "./NotebookEditorProvider";

/** The inline editor of a notebook step, which edits one clause or drafts a new one. */
export function useStepEditor(
  stepId: NotebookStep["id"],
  draftPreview?: NotebookStepDraftPreview,
) {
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
      // a clean editor's Run shows the applied clause, so its preview stays open and the
      // rename makes it stale, instead of closing it with the discarded draft
      if (editor !== null) {
        draftPreview?.commit();
      }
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
    /**
     * Opens `clause`, or closes its open editor, after the discard question when the
     * draft has changes.
     */
    toggleClause: (clause: Lib.Expressionable) => {
      if (isEdited(clause)) {
        runAfterDiscard(closeEditor);
      } else {
        openEditor(stepId, { type: "edit", clause });
      }
    },
    openDraft: (initialExpressionClause?: Lib.DefinedClauseName) =>
      openEditor(stepId, { type: "new", initialExpressionClause }),
    closeDraft: () => runAfterDiscard(closeEditor),
    removeClause,
    startRename,
  };
}
