import { useCallback, useMemo } from "react";

import * as Lib from "metabase-lib";

import { isDefaultFormulaName } from "../../../components/FormulaEditor/utils";
import type { FormulaDraft } from "../../../components/expressions/FormulaDraftEditor";
import type { NotebookStepDraftPreview } from "../../types";
import { InlineExpressionEditor } from "../InlineExpressionEditor";
import type { NotebookEditorTarget } from "../NotebookEditorProvider";

import { getExpressionDraftQuery } from "./utils";

type CustomColumnEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  target: NotebookEditorTarget;
  customName?: string;
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
  updateQuery: (query: Lib.Query) => Promise<void>;
  onDraftNameChange: (name: string | undefined) => void;
};

export function CustomColumnEditor({
  query,
  stageIndex,
  target,
  customName,
  reportTimezone,
  draftPreview,
  updateQuery,
  onDraftNameChange,
}: CustomColumnEditorProps) {
  const expression = useMemo(() => {
    if (target.type !== "edit") {
      return undefined;
    }
    return Lib.expressions(query, stageIndex)
      .map((clause, index) => ({ clause, index }))
      .find(({ clause }) => Lib.isSameClause(clause, target.clause));
  }, [query, stageIndex, target]);
  const editedClause = expression?.clause;
  const expressionIndex = expression?.index;
  const availableColumns = useMemo(
    () => Lib.expressionableColumns(query, stageIndex, expressionIndex),
    [query, stageIndex, expressionIndex],
  );

  const isClauseRemoved = target.type === "edit" && editedClause === undefined;

  const getDraftQuery = useCallback(
    (query: Lib.Query, draft: FormulaDraft, initialFormula?: string) => {
      if (isClauseRemoved) {
        return undefined;
      }
      const hasCustomName =
        editedClause !== undefined &&
        initialFormula !== undefined &&
        !isDefaultFormulaName(
          Lib.displayInfo(query, stageIndex, editedClause).displayName,
          initialFormula,
        );
      return getExpressionDraftQuery(
        query,
        stageIndex,
        editedClause,
        draft,
        hasCustomName,
        customName ?? draft.suggestedName,
      );
    },
    [isClauseRemoved, editedClause, stageIndex, customName],
  );

  return (
    <InlineExpressionEditor
      query={query}
      stageIndex={stageIndex}
      expressionMode="expression"
      expressionIndex={expressionIndex}
      clause={editedClause}
      customName={customName}
      isClauseRemoved={isClauseRemoved}
      availableColumns={availableColumns}
      reportTimezone={reportTimezone}
      draftPreview={draftPreview}
      previewClauseType="expressions"
      hasExpressionList
      hasAskAi
      hasUnappliedName={customName !== undefined}
      getDraftQuery={getDraftQuery}
      updateQuery={updateQuery}
      onDraftNameChange={onDraftNameChange}
    />
  );
}
