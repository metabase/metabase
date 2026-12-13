import { useMemo } from "react";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { QueryFilterBar } from "metabase/querying/filters/components/QueryFilterBar";
import { NotebookCell } from "metabase/querying/notebook/components/NotebookCell";
import type { NotebookStepProps } from "metabase/querying/notebook/types";
import { Box } from "metabase/ui";

import S from "./FilterBarStep.module.css";

export const FilterBarStep = ({
  query,
  step: { stageIndex },
  color,
  isLastOpened,
  updateQuery,
}: NotebookStepProps) => {
  const stageIndexes = useMemo(() => [stageIndex], [stageIndex]);

  return (
    <ErrorBoundary>
      <NotebookCell color={color} p={0} data-testid="notebook-filter-bar">
        <Box className={S.bar} flex={1} miw={0}>
          <QueryFilterBar
            query={query}
            stageIndexes={stageIndexes}
            autoFocus={isLastOpened}
            onChange={updateQuery}
          />
        </Box>
      </NotebookCell>
    </ErrorBoundary>
  );
};
