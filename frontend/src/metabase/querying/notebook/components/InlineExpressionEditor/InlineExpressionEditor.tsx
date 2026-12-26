import {
  type FocusEvent,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";

import { skipToken, useGetDatabaseQuery } from "metabase/api";
import {
  type FormulaDraft,
  FormulaDraftEditor,
  type FormulaDraftQuery,
  useFormulaDraft,
} from "metabase/querying/components/expressions/FormulaDraftEditor";
import { Box } from "metabase/ui";
import * as Lib from "metabase-lib";

import type { NotebookStepDraftPreview } from "../../types";
import { useNotebookEditor } from "../NotebookEditorProvider";

import { useAiFormulaGeneration } from "./use-ai-formula-generation";

type FormulaDraftOptions = Parameters<typeof useFormulaDraft>[0];

const EDITOR_INPUT_SELECTOR = "textarea, [contenteditable='true']";

export type InlineExpressionEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  expressionMode: Lib.ExpressionMode;
  expressionIndex?: number;
  clause: Lib.Expressionable | undefined;
  customName?: string;
  initialExpressionClause?: Lib.DefinedClauseName;
  isClauseRemoved: boolean;
  availableColumns: Lib.ColumnMetadata[];
  availableMetrics?: Lib.MetricMetadata[];
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
  previewClauseType: Lib.ClauseType;
  getDraftQuery: FormulaDraftOptions["getDraftQuery"];
  updateQuery: (query: Lib.Query) => Promise<void>;
  onDraftNameChange?: (name: string | undefined) => void;
};

export function InlineExpressionEditor({
  query,
  stageIndex,
  expressionMode,
  expressionIndex,
  clause,
  customName,
  initialExpressionClause,
  isClauseRemoved,
  availableColumns,
  availableMetrics,
  reportTimezone,
  draftPreview,
  previewClauseType,
  getDraftQuery,
  updateQuery,
  onDraftNameChange,
}: InlineExpressionEditorProps) {
  const {
    activeEditor,
    focusRequest,
    closeEditor,
    runAfterDiscard,
    setIsDirty,
    sidePanelContainer,
  } = useNotebookEditor();
  const databaseId = Lib.databaseID(query);
  const { data: database } = useGetDatabaseQuery(
    databaseId != null ? { id: databaseId } : skipToken,
  );

  const preview = useMemo(
    () =>
      draftPreview != null
        ? { draftPreview, clauseType: previewClauseType }
        : undefined,
    [draftPreview, previewClauseType],
  );
  const handleApply = useCallback(
    (_draft: FormulaDraft, { query }: FormulaDraftQuery) => updateQuery(query),
    [updateQuery],
  );

  const draft = useFormulaDraft({
    query,
    stageIndex,
    expressionMode,
    expressionIndex,
    initialClause: clause,
    customName,
    availableColumns,
    availableMetrics,
    database,
    getDraftQuery,
    preview,
    onApply: handleApply,
    onClose: closeEditor,
  });

  useEffect(() => {
    if (isClauseRemoved && !draft.isApplying) {
      closeEditor();
    }
  }, [isClauseRemoved, draft.isApplying, closeEditor]);

  const aiGeneration = useAiFormulaGeneration({
    query,
    stageIndex,
    expressionMode,
    availableColumns,
  });

  const [hasPendingPrompt, setHasPendingPrompt] = useState(false);
  const hasUnappliedName = customName !== undefined;
  const isDirty = draft.isDirty || hasUnappliedName || hasPendingPrompt;
  useEffect(() => setIsDirty(isDirty), [isDirty, setIsDirty]);
  useEffect(() => {
    onDraftNameChange?.(draft.draftName);
    return () => onDraftNameChange?.(undefined);
  }, [draft.draftName, onDraftNameChange]);

  const containerRef = useRef<HTMLDivElement>(null);
  const lastFocusedRef = useRef<HTMLElement | null>(null);
  const handleFocus = (event: FocusEvent<HTMLElement>) => {
    lastFocusedRef.current = event.target;
  };
  const session = activeEditor?.session;
  useEffect(() => {
    if (focusRequest === null || focusRequest.session !== session) {
      return;
    }
    const lastFocused = lastFocusedRef.current;
    lastFocused?.focus();
    // an AI answer can unmount the prompt or Stop button while a dialog is open
    if (lastFocused === null || document.activeElement !== lastFocused) {
      containerRef.current
        ?.querySelector<HTMLElement>(EDITOR_INPUT_SELECTOR)
        ?.focus();
    }
  }, [focusRequest, session]);

  return (
    <Box ref={containerRef} display="contents" onFocus={handleFocus}>
      <FormulaDraftEditor
        draft={draft}
        query={query}
        stageIndex={stageIndex}
        expressionMode={expressionMode}
        availableColumns={availableColumns}
        availableMetrics={availableMetrics}
        database={database}
        reportTimezone={reportTimezone}
        initialExpressionClause={initialExpressionClause}
        askAi={{
          generation: aiGeneration,
          isNewClause: clause === undefined && !isClauseRemoved,
        }}
        expressionListContainer={sidePanelContainer}
        onCancel={closeEditor}
        onUnhandledEscape={() => runAfterDiscard(closeEditor)}
        setHasPendingPrompt={setHasPendingPrompt}
      />
    </Box>
  );
}
