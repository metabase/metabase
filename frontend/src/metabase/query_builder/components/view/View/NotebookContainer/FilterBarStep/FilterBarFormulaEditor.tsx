import { useEffect, useMemo } from "react";
import { useMount, usePrevious } from "react-use";

import type { CustomExpressionEditorProps } from "metabase/querying/filters/components/QueryFilterBar";
import { InlineExpressionEditor } from "metabase/querying/notebook/components/InlineExpressionEditor";
import {
  useNotebookEditor,
  useStepEditor,
} from "metabase/querying/notebook/components/NotebookEditorProvider";
import type {
  NotebookStep,
  NotebookStepProps,
} from "metabase/querying/notebook/types";
import * as Lib from "metabase-lib";

type FilterBarFormulaEditorProps = CustomExpressionEditorProps &
  Pick<NotebookStepProps, "reportTimezone" | "draftPreview"> & {
    stepId: NotebookStep["id"];
  };

/**
 * Opens as the inline editor of the notebook, so the notebook asks before another editor
 * or a change of the steps discards the formula.
 */
export const FilterBarFormulaEditor = ({
  query,
  stageIndex,
  clause,
  getDraftQuery,
  onApply,
  onClose,
  stepId,
  reportTimezone,
  draftPreview,
}: FilterBarFormulaEditorProps) => {
  const { openEditor } = useNotebookEditor();
  const isActive = useStepEditor(stepId).editor !== null;
  const wasActive = usePrevious(isActive);
  const availableColumns = useMemo(
    () => Lib.expressionableColumns(query, stageIndex),
    [query, stageIndex],
  );

  useMount(() =>
    openEditor(stepId, { type: "new", filterStageIndex: stageIndex }),
  );
  useEffect(() => {
    if (wasActive && !isActive) {
      onClose();
    }
  }, [wasActive, isActive, onClose]);

  if (!isActive) {
    return null;
  }

  return (
    <InlineExpressionEditor
      query={query}
      stageIndex={stageIndex}
      expressionMode="filter"
      clause={clause}
      isClauseRemoved={false}
      availableColumns={availableColumns}
      reportTimezone={reportTimezone}
      draftPreview={draftPreview}
      previewClauseType="filters"
      getDraftQuery={getDraftQuery}
      onApply={onApply}
    />
  );
};
