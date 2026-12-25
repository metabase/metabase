import { type Ref, useCallback, useState } from "react";

import { skipToken, useGetDatabaseQuery } from "metabase/api";
import { Box } from "metabase/ui";
import * as Lib from "metabase-lib";

import { useAiFormulaGeneration } from "../../../notebook/components/InlineExpressionEditor/use-ai-formula-generation";
import { CloseModal } from "../Editor/CloseModal";

import { FormulaDraftEditor } from "./FormulaDraftEditor";
import S from "./FormulaDraftEditor.module.css";
import { FormulaPopoverLayout } from "./FormulaPopoverLayout";
import {
  type FormulaDraft,
  getUnchangedQuery,
  useFormulaDraft,
} from "./use-formula-draft";
import { type FormulaExitGuard, usePopoverExit } from "./use-popover-exit";

type FormulaDraftOptions = Parameters<typeof useFormulaDraft>[0];

export type FormulaDraftPopoverProps = {
  query: Lib.Query;
  stageIndex: number;
  expressionMode: Lib.ExpressionMode;
  /** The clause to edit; none for a new one */
  clause: Lib.Expressionable | undefined;
  availableColumns: Lib.ColumnMetadata[];
  getDraftQuery?: FormulaDraftOptions["getDraftQuery"];
  exitGuard?: Ref<FormulaExitGuard>;
  /** Adds the list of expressions and an Auto-format button */
  hasTools?: boolean;
  onBack: () => void;
  onApply: (clause: Lib.ExpressionClause) => void;
  onCancel: () => void;
  onClose: () => void;
};

/**
 * The formula editor in a popover that has no step preview: Done checks the formula
 * against the current query, and applies it once.
 */
export function FormulaDraftPopover({
  query,
  stageIndex,
  expressionMode,
  clause,
  availableColumns,
  getDraftQuery = getUnchangedQuery,
  exitGuard,
  hasTools = false,
  onBack,
  onApply,
  onCancel,
  onClose,
}: FormulaDraftPopoverProps) {
  const databaseId = Lib.databaseID(query);
  const { data: database } = useGetDatabaseQuery(
    databaseId != null ? { id: databaseId } : skipToken,
  );
  const handleApply = useCallback(
    ({ clause }: FormulaDraft) => onApply(clause),
    [onApply],
  );

  const draft = useFormulaDraft({
    query,
    stageIndex,
    expressionMode,
    initialClause: clause,
    availableColumns,
    database,
    getDraftQuery,
    hasRunStep: false,
    onApply: handleApply,
    onClose,
  });
  const aiGeneration = useAiFormulaGeneration({
    query,
    stageIndex,
    expressionMode,
    availableColumns,
  });
  const [hasPendingPrompt, setHasPendingPrompt] = useState(false);
  const hasUnappliedText =
    (draft.isDirty && draft.source.trim() !== "") || hasPendingPrompt;
  const {
    rootRef,
    showModal,
    handleBack,
    handleKeepEditing,
    handleKeyDown,
    handleDiscard,
  } = usePopoverExit({ hasUnappliedText, exitGuard, onBack, onClose });
  const [listContainer, setListContainer] = useState<HTMLDivElement | null>(
    null,
  );

  return (
    <>
      <Box
        ref={rootRef}
        data-ignore-editor-clicks="true"
        onKeyDown={handleKeyDown}
      >
        <FormulaPopoverLayout onBack={handleBack}>
          <FormulaDraftEditor
            draft={draft}
            query={query}
            stageIndex={stageIndex}
            expressionMode={expressionMode}
            availableColumns={availableColumns}
            database={database}
            askAi={{
              generation: aiGeneration,
              isNewClause: clause === undefined,
            }}
            variant="popover"
            expressionListContainer={hasTools ? listContainer : null}
            hasFormatButton={hasTools}
            onCancel={onCancel}
            setHasPendingPrompt={setHasPendingPrompt}
          />
          {hasTools && (
            <Box ref={setListContainer} className={S.popoverExpressionList} />
          )}
        </FormulaPopoverLayout>
      </Box>
      {showModal && (
        <CloseModal
          onKeepEditing={handleKeepEditing}
          onDiscardChanges={handleDiscard}
        />
      )}
    </>
  );
}
