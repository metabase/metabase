import { t } from "ttag";

import { useConfirmation } from "metabase/common/hooks/use-confirmation";
import * as Lib from "metabase-lib";

import {
  useNotebookEditor,
  type useStepEditor,
} from "../NotebookEditorProvider";

import { hasEditableClause, removesDependents } from "./removed-dependents";

type UseRemoveExpressionOptions = {
  stageIndex: number;
  stepEditor: ReturnType<typeof useStepEditor>;
  updateQuery: (query: Lib.Query) => Promise<void>;
  onRemove: () => void;
};

/**
 * Removes a custom column at once when nothing else uses it. When the removal also takes
 * other clauses, it asks first with `confirmationModal`, which replaces the question
 * about discarding a changed draft.
 */
export function useRemoveExpression({
  stageIndex,
  stepEditor,
  updateQuery,
  onRemove,
}: UseRemoveExpressionOptions) {
  const { activeEditor, isDirty, closeEditor } = useNotebookEditor();
  const { modalContent: confirmationModal, show: showConfirmation } =
    useConfirmation();
  const { editor } = stepEditor;

  // Lib merges an empty first stage into the next one, which moves each later stage and
  // its step one index down
  const movesStep = (query: Lib.Query, nextQuery: Lib.Query) =>
    stageIndex > 0 && Lib.stageCount(nextQuery) < Lib.stageCount(query);

  const removesEditedClause = (nextQuery: Lib.Query) =>
    editor?.target.type === "edit" &&
    !Lib.expressions(nextQuery, stageIndex).some(stepEditor.isEdited);

  const removesActiveEditTarget = (nextQuery: Lib.Query) =>
    activeEditor?.target.type === "edit" &&
    !hasEditableClause(nextQuery, activeEditor.target.clause);

  const removeExpression = (query: Lib.Query, index: number) => {
    const expressions = Lib.expressions(query, stageIndex);
    const clause = expressions[index];
    const nextQuery = Lib.removeClause(query, stageIndex, clause);
    const remove = () => {
      updateQuery(nextQuery);
      onRemove();
    };
    const closesEditor =
      expressions.length === 1 ||
      movesStep(query, nextQuery) ||
      removesEditedClause(nextQuery);

    if (!removesDependents(query, nextQuery)) {
      stepEditor.removeClause(clause, remove, { closesEditor });
      return;
    }

    const closesActiveEditor =
      (editor !== null && closesEditor) || removesActiveEditTarget(nextQuery);
    const { displayName } = Lib.displayInfo(query, stageIndex, clause);
    const messages = [
      t`Other columns, filters, or aggregations use this column. If you remove it, they are removed too.`,
    ];
    if (closesActiveEditor && isDirty) {
      messages.push(
        t`The unsaved changes to the formula you're editing will be lost.`,
      );
    }
    showConfirmation({
      title: t`Remove ${displayName}?`,
      message: messages.join(" "),
      confirmButtonText: t`Remove`,
      onConfirm: () => {
        if (closesActiveEditor) {
          closeEditor();
        }
        remove();
      },
    });
  };

  return { removeExpression, confirmationModal };
}
