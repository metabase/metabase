import { useCallback, useMemo } from "react";

import * as Lib from "metabase-lib";

import type { FormulaDraft } from "../../../components/expressions/FormulaDraftEditor";
import type { NotebookStepDraftPreview } from "../../types";
import { InlineExpressionEditor } from "../InlineExpressionEditor";

type CustomAggregationEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  aggregation: Lib.Expressionable;
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
  updateQuery: (query: Lib.Query) => Promise<void>;
};

export function CustomAggregationEditor({
  query,
  stageIndex,
  aggregation,
  reportTimezone,
  draftPreview,
  updateQuery,
}: CustomAggregationEditorProps) {
  const aggregations = useMemo(
    () => Lib.aggregations(query, stageIndex),
    [query, stageIndex],
  );
  const aggregationIndex = aggregations.findIndex((clause) =>
    Lib.isSameClause(clause, aggregation),
  );
  const editedAggregation =
    aggregationIndex >= 0 ? aggregations[aggregationIndex] : undefined;
  const expressionIndex = aggregationIndex >= 0 ? aggregationIndex : undefined;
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
      if (editedAggregation === undefined) {
        return undefined;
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
    [editedAggregation, stageIndex],
  );

  return (
    <InlineExpressionEditor
      query={query}
      stageIndex={stageIndex}
      expressionMode="aggregation"
      expressionIndex={expressionIndex}
      clause={editedAggregation}
      isClauseRemoved={editedAggregation === undefined}
      availableColumns={availableColumns}
      availableMetrics={availableMetrics}
      reportTimezone={reportTimezone}
      draftPreview={draftPreview}
      previewClauseType="aggregation"
      getDraftQuery={getDraftQuery}
      updateQuery={updateQuery}
    />
  );
}
