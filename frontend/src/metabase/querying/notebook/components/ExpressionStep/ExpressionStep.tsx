import { type JSX, useMemo, useRef, useState } from "react";
import { useMount, useUnmount } from "react-use";
import { t } from "ttag";

import { useTranslateContent } from "metabase/content-translation/hooks";
import * as Lib from "metabase-lib";

import type { NotebookStepProps } from "../../types";
import { ClauseStepDndContext, ClauseStepDndItem } from "../ClauseStep";
import { InlineExpressionEditor } from "../InlineExpressionEditor";
import { NotebookCell } from "../NotebookCell";
import { useNotebookEditor } from "../NotebookEditorProvider";

import { ExpressionAddButton } from "./ExpressionAddButton";
import { ExpressionPill, type ExpressionPillRename } from "./ExpressionPill";
import S from "./ExpressionStep.module.css";
import { renameExpression } from "./rename-expression";
import { useFocusAfterClose } from "./use-focus-after-close";

type DraftCustomName = {
  session: number;
  name: string;
};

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
  const {
    activeEditor,
    isDirty,
    isDiscardPending,
    openEditor,
    closeEditor,
    runAfterDiscard,
  } = useNotebookEditor();
  const editor = activeEditor?.stepId === step.id ? activeEditor : null;
  const [draftName, setDraftName] = useState<string>();
  const [draftCustomName, setDraftCustomName] =
    useState<DraftCustomName | null>(null);
  const isNewColumnDrafted = editor?.target.type === "new";
  const addButtonRef =
    useFocusAfterClose<HTMLButtonElement>(isNewColumnDrafted);
  const draftPillRef = useRef<HTMLDivElement>(null);
  const customName =
    editor !== null && draftCustomName?.session === editor.session
      ? draftCustomName.name
      : undefined;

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

  const isEdited = (clause: Lib.ExpressionClause) =>
    editor?.target.type === "edit" &&
    Lib.isSameClause(editor.target.clause, clause);

  const handleRemove = (clause: Lib.ExpressionClause) => {
    const remove = () => {
      updateQuery(Lib.removeClause(query, stageIndex, clause));
      (addButtonRef.current ?? draftPillRef.current)?.focus();
    };
    const removesEditor =
      editor !== null && (isEdited(clause) || expressions.length === 1);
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
   * A rename is refused while any formula editor of the notebook has unapplied changes,
   * so that the draft is kept and can't refer to the old name. Otherwise an open editor
   * closes first, in any step, for the same reason.
   */
  const getRename = (
    clause: Lib.ExpressionClause,
    name: string,
  ): ExpressionPillRename => ({
    name,
    onStart: () => {
      if (isDirty) {
        return false;
      }
      if (activeEditor !== null) {
        // a clean editor's Run shows the applied column, so its preview stays open and the
        // rename makes it stale, instead of closing it with the discarded draft
        if (editor !== null) {
          draftPreview?.commit();
        }
        closeEditor();
      }
      return true;
    },
    onRename: (name) =>
      updateQuery(renameExpression(query, stageIndex, clause, name)),
  });

  const getDraftRename = (session: number): ExpressionPillRename => ({
    name: customName ?? draftName ?? "",
    onStart: () => !isDiscardPending,
    onRename: (name) => setDraftCustomName({ session, name }),
  });

  return (
    <>
      <NotebookCell color={color}>
        <ClauseStepDndContext items={expressions} onReorder={handleReorder}>
          {expressions.map((clause, index) => {
            const { displayName, longDisplayName } = Lib.displayInfo(
              query,
              stageIndex,
              clause,
            );
            return (
              <ClauseStepDndItem
                key={index}
                className={S.item}
                index={index}
                readOnly={readOnly}
                hasSortableAttributes={false}
              >
                <ExpressionPill
                  name={tc(longDisplayName)}
                  isSelected={isEdited(clause)}
                  hasUnappliedChanges={isEdited(clause) && isDirty}
                  readOnly={readOnly}
                  rename={readOnly ? undefined : getRename(clause, displayName)}
                  onOpen={
                    readOnly
                      ? undefined
                      : () => openEditor(step.id, { type: "edit", clause })
                  }
                  onRemove={readOnly ? undefined : () => handleRemove(clause)}
                />
              </ClauseStepDndItem>
            );
          })}
        </ClauseStepDndContext>
        {editor?.target.type === "new" && (
          <ExpressionPill
            ref={draftPillRef}
            name={customName ?? draftName ?? t`Untitled`}
            isPlaceholder={customName === undefined && draftName === undefined}
            isSelected
            rename={getDraftRename(editor.session)}
            onRemove={() => runAfterDiscard(closeEditor)}
          />
        )}
        {!readOnly && !isNewColumnDrafted && (
          <ExpressionAddButton
            ref={addButtonRef}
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
          customName={customName}
          reportTimezone={reportTimezone}
          draftPreview={draftPreview}
          updateQuery={updateQuery}
          onDraftNameChange={setDraftName}
        />
      )}
    </>
  );
};
