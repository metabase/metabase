import cx from "classnames";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { MissingRequiredFilterPopover } from "metabase/querying/filters/components/MissingRequiredFilterPopover";
import { QueryFilterBar } from "metabase/querying/filters/components/QueryFilterBar";
import { NotebookCell } from "metabase/querying/notebook/components/NotebookCell";
import type { NotebookStepProps } from "metabase/querying/notebook/types";
import { useSelector } from "metabase/redux";
import { Box, Flex } from "metabase/ui";
import * as Lib from "metabase-lib";

import {
  getPreExistingQuestionId,
  getRequiredFilterState,
} from "../../../../store/selectors";

import S from "./FilterBarStep.module.css";

export const FilterBarStep = ({
  query,
  step: { stageIndex },
  color,
  isLastOpened,
  readOnly,
  updateQuery,
}: NotebookStepProps) => {
  const requiredFilter = useSelector(getRequiredFilterState);
  const editedQuestionId = useSelector(getPreExistingQuestionId);
  const missingRequiredFilter =
    stageIndex === 0 && !readOnly ? (requiredFilter?.violation ?? null) : null;

  return (
    <ErrorBoundary>
      <NotebookCell color={color} p={0} data-testid="notebook-filter-bar">
        <Flex
          className={cx(S.bar, {
            [S.withLeadingPill]: missingRequiredFilter != null,
          })}
          align="center"
          flex={1}
          miw={0}
        >
          {missingRequiredFilter != null && (
            <Box className={S.leadingPill}>
              <MissingRequiredFilterPopover
                query={query}
                violation={missingRequiredFilter}
                onAddFilter={(filter) =>
                  updateQuery(
                    Lib.dropEmptyStages(Lib.filter(query, stageIndex, filter)),
                    { keepOpen: true },
                  )
                }
              />
            </Box>
          )}
          <Box flex={1} miw={0}>
            <QueryFilterBar
              query={query}
              stageIndex={stageIndex}
              location="notebook"
              autoFocus={isLastOpened && missingRequiredFilter == null}
              requiredFilter={requiredFilter}
              editedQuestionId={editedQuestionId}
              onChange={(query) => updateQuery(query, { keepOpen: true })}
            />
          </Box>
        </Flex>
      </NotebookCell>
    </ErrorBoundary>
  );
};
