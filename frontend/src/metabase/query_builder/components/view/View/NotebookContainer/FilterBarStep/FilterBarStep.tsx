import { useCallback, useState } from "react";
import { createPortal } from "react-dom";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import {
  type CustomExpressionEditorProps,
  QueryFilterBar,
} from "metabase/querying/filters/components/QueryFilterBar";
import { NotebookCell } from "metabase/querying/notebook/components/NotebookCell";
import type { NotebookStepProps } from "metabase/querying/notebook/types";
import { Box } from "metabase/ui";

import { FilterBarFormulaEditor } from "./FilterBarFormulaEditor";
import S from "./FilterBarStep.module.css";

export const FilterBarStep = ({
  query,
  step: { id: stepId, stageIndex },
  color,
  isLastOpened,
  reportTimezone,
  draftPreview,
  updateQuery,
}: NotebookStepProps) => {
  const [editorSlot, setEditorSlot] = useState<HTMLDivElement | null>(null);
  const renderCustomExpressionEditor = useCallback(
    (props: CustomExpressionEditorProps) =>
      editorSlot &&
      createPortal(
        <FilterBarFormulaEditor
          {...props}
          stepId={stepId}
          reportTimezone={reportTimezone}
          draftPreview={draftPreview}
        />,
        editorSlot,
      ),
    [editorSlot, stepId, reportTimezone, draftPreview],
  );

  return (
    <ErrorBoundary>
      <NotebookCell color={color} p={0} data-testid="notebook-filter-bar">
        <Box className={S.bar} flex={1} miw={0}>
          <QueryFilterBar
            query={query}
            stageIndex={stageIndex}
            location="notebook"
            autoFocus={isLastOpened}
            renderCustomExpressionEditor={renderCustomExpressionEditor}
            onChange={(query) => updateQuery(query, { keepOpen: true })}
          />
        </Box>
      </NotebookCell>
      <Box ref={setEditorSlot} />
    </ErrorBoundary>
  );
};
