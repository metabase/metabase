import { useCallback, useMemo } from "react";

import * as Lib from "metabase-lib";

import type { FormulaDraft } from "../../../components/expressions/FormulaDraftEditor";
import type { NotebookStepDraftPreview } from "../../types";
import { InlineExpressionEditor } from "../InlineExpressionEditor";

type CustomFilterEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  filter: Lib.Expressionable;
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
  updateQuery: (query: Lib.Query) => Promise<void>;
};

export function CustomFilterEditor({
  query,
  stageIndex,
  filter,
  reportTimezone,
  draftPreview,
  updateQuery,
}: CustomFilterEditorProps) {
  const editedFilter = useMemo(
    () =>
      Lib.filters(query, stageIndex).find((clause) =>
        Lib.isSameClause(clause, filter),
      ),
    [query, stageIndex, filter],
  );
  const availableColumns = useMemo(
    () => Lib.expressionableColumns(query, stageIndex),
    [query, stageIndex],
  );

  const getDraftQuery = useCallback(
    (query: Lib.Query, { clause }: FormulaDraft) =>
      editedFilter !== undefined
        ? { query: Lib.replaceClause(query, stageIndex, editedFilter, clause) }
        : undefined,
    [editedFilter, stageIndex],
  );

  return (
    <InlineExpressionEditor
      query={query}
      stageIndex={stageIndex}
      expressionMode="filter"
      clause={editedFilter}
      isClauseRemoved={editedFilter === undefined}
      availableColumns={availableColumns}
      reportTimezone={reportTimezone}
      draftPreview={draftPreview}
      previewClauseType="filters"
      getDraftQuery={getDraftQuery}
      updateQuery={updateQuery}
    />
  );
}
