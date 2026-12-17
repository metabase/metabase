import { useCallback, useEffect, useMemo, useState } from "react";

import { skipToken, useGetDatabaseQuery } from "metabase/api";
import {
  type FormulaDraft,
  FormulaDraftEditor,
  type FormulaDraftQuery,
  useFormulaDraft,
} from "metabase/querying/components/expressions/FormulaDraftEditor";
import * as Lib from "metabase-lib";

import type { NotebookStepDraftPreview } from "../../types";
import { useNotebookEditor } from "../NotebookEditorProvider";

import { useAiFormulaGeneration } from "./use-ai-formula-generation";

type FormulaDraftOptions = Parameters<typeof useFormulaDraft>[0];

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
  hasExpressionList?: boolean;
  hasUnappliedName?: boolean;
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
  hasExpressionList = false,
  hasUnappliedName = false,
  getDraftQuery,
  updateQuery,
  onDraftNameChange,
}: InlineExpressionEditorProps) {
  const { closeEditor, runAfterDiscard, setIsDirty, sidePanelContainer } =
    useNotebookEditor();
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
  const isDirty = draft.isDirty || hasUnappliedName || hasPendingPrompt;
  useEffect(() => setIsDirty(isDirty), [isDirty, setIsDirty]);
  useEffect(() => {
    onDraftNameChange?.(draft.draftName);
    return () => onDraftNameChange?.(undefined);
  }, [draft.draftName, onDraftNameChange]);

  return (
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
      expressionListContainer={hasExpressionList ? sidePanelContainer : null}
      onCancel={closeEditor}
      onUnhandledEscape={() => runAfterDiscard(closeEditor)}
      onPendingPromptChange={setHasPendingPrompt}
    />
  );
}
