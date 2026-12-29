import { type KeyboardEvent, useCallback, useRef, useState } from "react";

import { skipToken, useGetDatabaseQuery } from "metabase/api";
import { Box } from "metabase/ui";
import * as Lib from "metabase-lib";

import { useAiFormulaGeneration } from "../AiFormulaGenerator";
import { CloseModal, useCloseModal } from "../Editor/CloseModal";

import { FormulaDraftEditor } from "./FormulaDraftEditor";
import { FormulaPopoverLayout } from "./FormulaPopoverLayout";
import { trackChangesDiscarded } from "./analytics";
import {
  type FormulaDraft,
  getUnchangedQuery,
  useFormulaDraft,
} from "./use-formula-draft";

const LOCATION = "question_header_filter";

type FormulaDraftOptions = Parameters<typeof useFormulaDraft>[0];

export type FormulaDraftPopoverProps = {
  query: Lib.Query;
  stageIndex: number;
  expressionMode: Lib.ExpressionMode;
  clause: Lib.Expressionable | undefined;
  availableColumns: Lib.ColumnMetadata[];
  getDraftQuery?: FormulaDraftOptions["getDraftQuery"];
  expressionListContainer?: HTMLElement | null;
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
  expressionListContainer,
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
    location: LOCATION,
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
  const { showModal, openModal, closeModal } = useCloseModal({
    allowPopoverExit: !hasUnappliedText,
  });
  const [isBackExit, setIsBackExit] = useState(false);
  const rowRef = useRef<HTMLDivElement>(null);

  const handleBack = () => {
    if (hasUnappliedText) {
      setIsBackExit(true);
      openModal();
    } else {
      onBack();
    }
  };

  const handleKeepEditing = () => {
    setIsBackExit(false);
    closeModal();
    // the closing dialog leaves the focus on the page
    requestAnimationFrame(() =>
      rowRef.current
        ?.querySelector<HTMLElement>('textarea, [contenteditable="true"]')
        ?.focus(),
    );
  };

  const handleDiscard = () => {
    trackChangesDiscarded(LOCATION, draft.isNewClause);
    if (isBackExit) {
      onBack();
    } else {
      onClose();
    }
  };

  // Back sits outside the editor, so this handles the Escape that nothing else consumed
  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const isUnhandledEscape =
      event.key === "Escape" &&
      !event.defaultPrevented &&
      !event.nativeEvent.isComposing;
    if (isUnhandledEscape && hasUnappliedText) {
      event.preventDefault();
      event.stopPropagation();
      openModal();
    }
  };

  return (
    <>
      <Box data-ignore-editor-clicks="true" onKeyDown={handleKeyDown}>
        <FormulaPopoverLayout onBack={handleBack}>
          <FormulaDraftEditor
            rowRef={rowRef}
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
            expressionListContainer={expressionListContainer}
            onCancel={onCancel}
            setHasPendingPrompt={setHasPendingPrompt}
          />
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
