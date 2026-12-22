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
  return (
    <ErrorBoundary>
      <NotebookCell color={color} p={0} data-testid="notebook-filter-bar">
        <Box className={S.bar} flex={1} miw={0}>
          <QueryFilterBar
            query={query}
            stageIndex={stageIndex}
            location="notebook"
            autoFocus={isLastOpened}
            onChange={(query) => updateQuery(query, { keepOpen: true })}
          />
        </Box>
      </NotebookCell>
    </ErrorBoundary>
  );
};
