import { useEffect, useMemo, useRef, useState } from "react";

import { skipToken, useGetDatabaseQuery } from "metabase/api";
import { useAiFormulaGeneration } from "metabase/querying/components/expressions/AiFormulaGenerator";
import {
  FormulaDraftEditor,
  useFormulaDraft,
} from "metabase/querying/components/expressions/FormulaDraftEditor";
import {
  getNotebookLocation,
  trackChangesDiscarded,
} from "metabase/querying/components/expressions/FormulaDraftEditor/analytics";
import * as Lib from "metabase-lib";

import type { NotebookStepDraftPreview } from "../../types";
import { useNotebookEditor } from "../NotebookEditorProvider";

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
  onApply: FormulaDraftOptions["onApply"];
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
  onApply,
  onDraftNameChange,
}: InlineExpressionEditorProps) {
  const {
    activeEditor,
    focusRequest,
    closeEditor,
    runAfterDiscard,
    setIsDirty,
    registerDiscardListener,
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

  const location = getNotebookLocation(expressionMode);
  const draft = useFormulaDraft({
    location,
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
    onApply,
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
  const { isNewClause } = draft;
  useEffect(
    () =>
      registerDiscardListener(() =>
        trackChangesDiscarded(location, isNewClause),
      ),
    [registerDiscardListener, location, isNewClause],
  );
  useEffect(() => {
    onDraftNameChange?.(draft.draftName);
    return () => onDraftNameChange?.(undefined);
  }, [draft.draftName, onDraftNameChange]);

  const inputRowRef = useRef<HTMLDivElement>(null);
  const session = activeEditor?.session;
  useEffect(() => {
    if (focusRequest !== null && focusRequest.session === session) {
      inputRowRef.current
        ?.querySelector<HTMLElement>(EDITOR_INPUT_SELECTOR)
        ?.focus();
    }
  }, [focusRequest, session]);

  return (
    <FormulaDraftEditor
      rowRef={inputRowRef}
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
  );
}
