import { useCallback, useMemo } from "react";

import * as Lib from "metabase-lib";

import type { FormulaDraft } from "../../../components/expressions/FormulaDraftEditor";
import type { NotebookStepDraftPreview } from "../../types";
import { InlineExpressionEditor } from "../InlineExpressionEditor";
import type { NotebookEditorTarget } from "../NotebookEditorProvider";

type CustomFilterEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  target: NotebookEditorTarget;
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
  updateQuery: (query: Lib.Query) => Promise<void>;
};

export function CustomFilterEditor({
  query,
  stageIndex,
  target,
  reportTimezone,
  draftPreview,
  updateQuery,
}: CustomFilterEditorProps) {
  const editedFilter = useMemo(
    () =>
      target.type === "edit"
        ? Lib.filters(query, stageIndex).find((clause) =>
            Lib.isSameClause(clause, target.clause),
          )
        : undefined,
    [query, stageIndex, target],
  );
  const isClauseRemoved = target.type === "edit" && editedFilter === undefined;
  const availableColumns = useMemo(
    () => Lib.expressionableColumns(query, stageIndex),
    [query, stageIndex],
  );

  const getDraftQuery = useCallback(
    (query: Lib.Query, { clause }: FormulaDraft) => {
      if (isClauseRemoved) {
        return undefined;
      }
      const nextQuery =
        editedFilter !== undefined
          ? Lib.replaceClause(query, stageIndex, editedFilter, clause)
          : Lib.filter(query, stageIndex, clause);
      return { query: nextQuery };
    },
    [isClauseRemoved, editedFilter, stageIndex],
  );

  return (
    <InlineExpressionEditor
      query={query}
      stageIndex={stageIndex}
      expressionMode="filter"
      clause={editedFilter}
      initialExpressionClause={
        target.type === "new" ? target.initialExpressionClause : undefined
      }
      isClauseRemoved={isClauseRemoved}
      availableColumns={availableColumns}
      reportTimezone={reportTimezone}
      draftPreview={draftPreview}
      previewClauseType="filters"
      hasAskAi
      getDraftQuery={getDraftQuery}
      updateQuery={updateQuery}
    />
  );
}
