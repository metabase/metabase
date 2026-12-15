import { useCallback, useEffect, useMemo } from "react";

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
  /** The name that the user gave the draft. */
  customName?: string;
  initialClauseName?: Lib.DefinedClauseName;
  isClauseRemoved: boolean;
  availableColumns: Lib.ColumnMetadata[];
  availableMetrics?: Lib.MetricMetadata[];
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
  previewClauseType: Lib.ClauseType;
  hasExpressionList?: boolean;
  /** Offers Ask AI mode when the notebook has an AI formula generator. */
  hasAskAi?: boolean;
  /** The user named the draft, which counts as a change to discard. */
  hasNameChange?: boolean;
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
  initialClauseName,
  isClauseRemoved,
  availableColumns,
  availableMetrics,
  reportTimezone,
  draftPreview,
  previewClauseType,
  hasExpressionList = false,
  hasAskAi = false,
  hasNameChange = false,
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
    availableColumns,
  });

  const isDirty = draft.isDirty || hasNameChange;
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
      initialClauseName={initialClauseName}
      askAi={
        hasAskAi
          ? {
              generation: aiGeneration,
              isNewClause: clause === undefined && !isClauseRemoved,
            }
          : undefined
      }
      expressionListContainer={hasExpressionList ? sidePanelContainer : null}
      onCancel={closeEditor}
      onEscape={() => runAfterDiscard(closeEditor)}
    />
  );
}
