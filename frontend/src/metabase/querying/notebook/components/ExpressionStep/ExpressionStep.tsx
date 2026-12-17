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

  // Lib merges an empty first stage into the next one, which moves each later stage and
  // its step one index down
  const movesStep = (nextQuery: Lib.Query) =>
    stageIndex > 0 && Lib.stageCount(nextQuery) < Lib.stageCount(query);

  const removesEditedClause = (nextQuery: Lib.Query) =>
    editor?.target.type === "edit" &&
    !Lib.expressions(nextQuery, stageIndex).some(stepEditor.isEdited);

  const handleRemove = (clause: Lib.ExpressionClause) => {
    const nextQuery = Lib.removeClause(query, stageIndex, clause);
    const closesEditor =
      expressions.length === 1 ||
      movesStep(nextQuery) ||
      removesEditedClause(nextQuery);
    stepEditor.removeClause(
      clause,
      () => {
        updateQuery(nextQuery);
        (addButtonRef.current ?? draftPillRef.current)?.focus();
      },
      { closesEditor },
    );
  };

  // cancels a delayed click, which would replace the action that the discard prompt confirms
  const canOpen = !readOnly && !isDiscardPending;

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
    </>
  );
};
