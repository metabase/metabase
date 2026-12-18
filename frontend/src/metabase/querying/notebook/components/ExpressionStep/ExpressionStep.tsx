import { type JSX, useMemo, useRef, useState } from "react";
import { useMount } from "react-use";
import { t } from "ttag";

import { useTranslateContent } from "metabase/content-translation/hooks";
import * as Lib from "metabase-lib";

import type { NotebookStepProps } from "../../types";
import {
  ClauseStepDndContext,
  ClauseStepDndItem,
  type PillRename,
  useFocusAfterClose,
} from "../ClauseStep";
import { NotebookCell } from "../NotebookCell";
import { useNotebookEditor, useStepEditor } from "../NotebookEditorProvider";

import { CustomColumnEditor } from "./CustomColumnEditor";
import { ExpressionAddButton } from "./ExpressionAddButton";
import { ExpressionPill } from "./ExpressionPill";
import S from "./ExpressionStep.module.css";
import { renameExpression } from "./rename-expression";
import { useRemoveExpression } from "./use-remove-expression";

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
  const { isDirty, isDiscardPending } = useNotebookEditor();
  const stepEditor = useStepEditor(step.id, draftPreview);
  const { editor } = stepEditor;
  const [draftName, setDraftName] = useState<string>();
  const [draftCustomName, setDraftCustomName] =
    useState<DraftCustomName | null>(null);
  const addButtonRef = useFocusAfterClose<HTMLButtonElement>(
    stepEditor.isDraftOpen,
  );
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
      stepEditor.openDraft();
    }
  });

  const handleReorder = (
    sourceClause: Lib.ExpressionClause,
    targetClause: Lib.ExpressionClause,
  ) => {
    updateQuery(Lib.swapClauses(query, stageIndex, sourceClause, targetClause));
  };

  const { removeExpression, confirmationModal } = useRemoveExpression({
    query,
    stageIndex,
    stepEditor,
    updateQuery,
    onRemove: () => (addButtonRef.current ?? draftPillRef.current)?.focus(),
  });

  // cancels a delayed click, which would replace the action that an open prompt confirms
  const canOpen = !readOnly && !isDiscardPending && confirmationModal === null;

  const getRename = (
    clause: Lib.ExpressionClause,
    name: string,
  ): PillRename => ({
    name,
    onStart: stepEditor.startRename,
    onRename: (name) =>
      updateQuery(renameExpression(query, stageIndex, clause, name)),
  });

  const getDraftRename = (session: number): PillRename => ({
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
                  isSelected={stepEditor.isEdited(clause)}
                  hasUnappliedChanges={stepEditor.isEdited(clause) && isDirty}
                  readOnly={readOnly}
                  rename={readOnly ? undefined : getRename(clause, displayName)}
                  onOpen={
                    canOpen ? () => stepEditor.toggleClause(clause) : undefined
                  }
                  onRemove={
                    readOnly ? undefined : () => removeExpression(clause)
                  }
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
            onRemove={stepEditor.closeDraft}
          />
        )}
        {!readOnly && !stepEditor.isDraftOpen && (
          <ExpressionAddButton
            ref={addButtonRef}
            onClick={() => stepEditor.openDraft()}
          />
        )}
      </NotebookCell>
      {editor !== null && (
        <CustomColumnEditor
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
      {confirmationModal}
    </>
  );
};
