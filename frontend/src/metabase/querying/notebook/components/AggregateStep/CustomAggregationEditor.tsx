import { useCallback, useMemo } from "react";

import * as Lib from "metabase-lib";

import type { FormulaDraft } from "../../../components/expressions/FormulaDraftEditor";
import type { NotebookStepDraftPreview } from "../../types";
import { InlineExpressionEditor } from "../InlineExpressionEditor";
import {
  type NotebookEditorTarget,
  getTargetClause,
} from "../NotebookEditorProvider";

type CustomAggregationEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  target: NotebookEditorTarget;
  draftName: string | undefined;
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
  updateQuery: (query: Lib.Query) => Promise<boolean>;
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
  const {
    clause: editedAggregation,
    index: expressionIndex,
    initialExpressionClause,
    isClauseRemoved,
  } = getTargetClause(aggregations, target);
  const availableColumns = useMemo(
    () => Lib.aggregableColumns(query, stageIndex, expressionIndex),
    [query, stageIndex, expressionIndex],
  );
  const availableMetrics = useMemo(
    () => Lib.availableMetrics(query, stageIndex),
    [query, stageIndex],
  );

  const getDraftQuery = useCallback(
    (query: Lib.Query, { clause, suggestedName }: FormulaDraft) => {
      if (isClauseRemoved) {
        return undefined;
      }
      if (editedAggregation === undefined) {
        const name = draftName ?? suggestedName;
        const namedClause =
          name !== undefined ? Lib.withExpressionName(clause, name) : clause;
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
      customName={draftName}
      initialExpressionClause={initialExpressionClause}
      isClauseRemoved={isClauseRemoved}
      availableColumns={availableColumns}
      availableMetrics={availableMetrics}
      reportTimezone={reportTimezone}
      draftPreview={draftPreview}
      previewClauseType="aggregation"
      getDraftQuery={getDraftQuery}
      onApply={(_draft, { query }) => updateQuery(query)}
    />
  );
}
