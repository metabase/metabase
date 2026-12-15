import { useCallback, useMemo } from "react";

import * as Lib from "metabase-lib";

import type { FormulaDraft } from "../../../components/expressions/FormulaDraftEditor";
import type { NotebookStepDraftPreview } from "../../types";
import { InlineExpressionEditor } from "../InlineExpressionEditor";
import type { NotebookEditorTarget } from "../NotebookEditorProvider";

type CustomAggregationEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  target: NotebookEditorTarget;
  draftName: string | undefined;
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
  updateQuery: (query: Lib.Query) => Promise<void>;
};

export function CustomAggregationEditor({
  query,
  stageIndex,
  target,
  draftName,
  reportTimezone,
  draftPreview,
  updateQuery,
}: CustomAggregationEditorProps) {
  const aggregations = useMemo(
    () => Lib.aggregations(query, stageIndex),
    [query, stageIndex],
  );
  const aggregationIndex =
    target.type === "edit"
      ? aggregations.findIndex((clause) =>
          Lib.isSameClause(clause, target.clause),
        )
      : -1;
  const editedAggregation =
    aggregationIndex >= 0 ? aggregations[aggregationIndex] : undefined;
  const expressionIndex = aggregationIndex >= 0 ? aggregationIndex : undefined;
  const isClauseRemoved =
    target.type === "edit" && editedAggregation === undefined;
  const availableColumns = useMemo(
    () => Lib.aggregableColumns(query, stageIndex, expressionIndex),
    [query, stageIndex, expressionIndex],
  );
  const availableMetrics = useMemo(
    () => Lib.availableMetrics(query, stageIndex),
    [query, stageIndex],
  );

  const getDraftQuery = useCallback(
    (query: Lib.Query, { clause }: FormulaDraft) => {
      if (isClauseRemoved) {
        return undefined;
      }
      if (editedAggregation === undefined) {
        const namedClause =
          draftName !== undefined
            ? Lib.withExpressionName(clause, draftName)
            : clause;
        return { query: Lib.aggregate(query, stageIndex, namedClause) };
      }
      const { displayName, isNamed } = Lib.displayInfo(
        query,
        stageIndex,
        editedAggregation,
      );
      const nextClause = isNamed
        ? Lib.withExpressionName(clause, displayName)
        : clause;
      return {
        query: Lib.replaceClause(
          query,
          stageIndex,
          editedAggregation,
          nextClause,
        ),
      };
    },
    [isClauseRemoved, editedAggregation, draftName, stageIndex],
  );

  return (
    <InlineExpressionEditor
      query={query}
      stageIndex={stageIndex}
      expressionMode="aggregation"
      expressionIndex={expressionIndex}
      clause={editedAggregation}
      initialExpressionClause={
        target.type === "new" ? target.initialExpressionClause : undefined
      }
      isClauseRemoved={isClauseRemoved}
      availableColumns={availableColumns}
      availableMetrics={availableMetrics}
      reportTimezone={reportTimezone}
      draftPreview={draftPreview}
      previewClauseType="aggregation"
      hasAskAi
      hasUnappliedName={draftName !== undefined}
      getDraftQuery={getDraftQuery}
      updateQuery={updateQuery}
    />
  );
}
