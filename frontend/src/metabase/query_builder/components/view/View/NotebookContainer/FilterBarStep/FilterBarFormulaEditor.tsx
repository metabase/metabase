import { useImperativeHandle, useMemo, useState } from "react";
import { useMount, useUnmount } from "react-use";

import type { CustomExpressionEditorProps } from "metabase/querying/filters/components/QueryFilterBar";
import { InlineExpressionEditor } from "metabase/querying/notebook/components/InlineExpressionEditor";
import {
  type NotebookEditorTarget,
  useNotebookEditor,
} from "metabase/querying/notebook/components/NotebookEditorProvider";
import type {
  NotebookStep,
  NotebookStepDraftPreview,
} from "metabase/querying/notebook/types";
import * as Lib from "metabase-lib";

import { useProviderSessionSync } from "./use-provider-session-sync";

type FilterBarFormulaEditorProps = CustomExpressionEditorProps & {
  stepId: NotebookStep["id"];
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
};

/**
 * The Bar's formula editor below the bar. It opens as the notebook's inline editor, so
 * the notebook asks before another editor or a step change discards its draft.
 */
export const FilterBarFormulaEditor = ({
  query,
  stageIndex,
  clause,
  ownerFilter,
  getDraftQuery,
  onApply,
  onClose,
  exitGuard,
  stepId,
  reportTimezone,
  draftPreview,
}: FilterBarFormulaEditorProps) => {
  const { activeEditor, isDirty, openEditor, closeEditor, runAfterDiscard } =
    useNotebookEditor();
  // removing a step that removes the owner filter asks first, also for a nested filter
  const [target] = useState<NotebookEditorTarget>(() =>
    ownerFilter ? { type: "edit", clause: ownerFilter } : { type: "new" },
  );
  const isActive = activeEditor?.target === target;
  const availableColumns = useMemo(
    () => Lib.expressionableColumns(query, stageIndex),
    [query, stageIndex],
  );

  useMount(() => openEditor(stepId, target));
  useProviderSessionSync({ target, onClose });
  useUnmount(() => {
    if (isActive) {
      closeEditor();
    }
  });
  useImperativeHandle(
    exitGuard,
    () =>
      (exit, { ask }) => {
        if (ask || !isDirty) {
          runAfterDiscard(exit);
        }
      },
    [isDirty, runAfterDiscard],
  );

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
      onApply={(draft) => onApply(draft.clause)}
    />
  );
};
