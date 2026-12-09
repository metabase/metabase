import { type JSX, useMemo, useState } from "react";
import { useMount, useUnmount } from "react-use";
import { t } from "ttag";

import { useTranslateContent } from "metabase/content-translation/hooks";
import * as Lib from "metabase-lib";

import type { NotebookStepProps } from "../../types";
import { ClauseStepDndContext, ClauseStepDndItem } from "../ClauseStep";
import { NotebookCell, NotebookCellAdd } from "../NotebookCell";
import { useNotebookEditor } from "../NotebookEditorProvider";

import { ExpressionPill } from "./ExpressionPill";
import { InlineExpressionEditor } from "./InlineExpressionEditor";

export const ExpressionStep = ({
  color,
  updateQuery,
  isLastOpened,
  reportTimezone,
  readOnly = false,
  step,
  draftPreview,
}: NotebookStepProps): JSX.Element => {
  const { query, stageIndex } = step;
  const tc = useTranslateContent();
  const { activeEditor, openEditor, closeEditor, runAfterDiscard } =
    useNotebookEditor();
  const editor = activeEditor?.stepId === step.id ? activeEditor : null;
  const [draftName, setDraftName] = useState<string>();

  const expressions = useMemo(
    () => Lib.expressions(query, stageIndex),
    [query, stageIndex],
  );

  useMount(() => {
    if (isLastOpened && !readOnly) {
      openEditor(step.id, { type: "new" });
    }
  });

  useUnmount(() => {
    if (editor != null) {
      closeEditor();
    }
  });

  const handleReorder = (
    sourceClause: Lib.ExpressionClause,
    targetClause: Lib.ExpressionClause,
  ) => {
    updateQuery(Lib.swapClauses(query, stageIndex, sourceClause, targetClause));
  };

  const handleRemove = (clause: Lib.ExpressionClause) => {
    const remove = () =>
      updateQuery(Lib.removeClause(query, stageIndex, clause));
    const isEdited =
      editor?.target.type === "edit" &&
      Lib.isSameClause(editor.target.clause, clause);
    const removesEditor =
      editor != null && (isEdited || expressions.length === 1);
    if (removesEditor) {
      runAfterDiscard(() => {
        closeEditor();
        remove();
      });
    } else {
      remove();
    }
  };

  return (
    <>
      <NotebookCell color={color}>
        <ClauseStepDndContext items={expressions} onReorder={handleReorder}>
          {expressions.map((clause, index) => (
            <ClauseStepDndItem key={index} index={index} readOnly={readOnly}>
              <ExpressionPill
                color={color}
                label={tc(
                  Lib.displayInfo(query, stageIndex, clause).longDisplayName,
                )}
                readOnly={readOnly}
                onClick={
                  readOnly
                    ? undefined
                    : () => openEditor(step.id, { type: "edit", clause })
                }
                onRemove={readOnly ? undefined : () => handleRemove(clause)}
              />
            </ClauseStepDndItem>
          ))}
        </ClauseStepDndContext>
        {editor?.target.type === "new" && (
          <ExpressionPill
            color={color}
            label={draftName ?? t`Untitled`}
            onRemove={() => runAfterDiscard(closeEditor)}
          />
        )}
        {!readOnly && (
          <NotebookCellAdd
            color={color}
            onClick={() => openEditor(step.id, { type: "new" })}
          />
        )}
      </NotebookCell>
      {editor != null && (
        <InlineExpressionEditor
          key={editor.session}
          query={query}
          stageIndex={stageIndex}
          target={editor.target}
          reportTimezone={reportTimezone}
          draftPreview={draftPreview}
          updateQuery={updateQuery}
          onDraftNameChange={setDraftName}
        />
      )}
    </>
  );
};
