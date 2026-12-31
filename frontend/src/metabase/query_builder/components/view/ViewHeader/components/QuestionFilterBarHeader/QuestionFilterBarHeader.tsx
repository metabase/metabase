import cx from "classnames";
import { type Ref, useMemo } from "react";

import { MissingRequiredFilterPopover } from "metabase/querying/filters/components/MissingRequiredFilterPopover";
import {
  QueryFilterBar,
  type QueryFilterBarHandle,
} from "metabase/querying/filters/components/QueryFilterBar";
import type { RequiredFilterState } from "metabase/querying/required-filter";
import { useSelector } from "metabase/redux";
import { Box, Flex } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { getPreExistingQuestionId } from "../../../../../store/selectors";
import ViewTitleHeaderS from "../../ViewTitleHeader.module.css";

import S from "./QuestionFilterBarHeader.module.css";
import { useAutoRun } from "./use-auto-run";

type QuestionFilterBarHeaderProps = {
  question: Question;
  expanded: boolean;
  filterBarRef?: Ref<QueryFilterBarHandle>;
  requiredFilter?: RequiredFilterState;
  isRequiredFilterPickerOpen?: boolean;
  onRequiredFilterPickerOpenChange?: (opened: boolean) => void;
  updateQuestion: (question: Question, opts?: { run?: boolean }) => void;
};

export const QuestionFilterBarHeader = ({
  question,
  expanded,
  filterBarRef,
  requiredFilter,
  isRequiredFilterPickerOpen,
  onRequiredFilterPickerOpenChange,
  updateQuestion,
}: QuestionFilterBarHeaderProps) => {
  const { handleChange } = useAutoRun({ question, updateQuestion });
  const editedQuestionId = useSelector(getPreExistingQuestionId);
  const rawQuery = question.query();
  const query = useMemo(() => {
    return question.display() === "pivot"
      ? rawQuery
      : Lib.ensureFilterStage(rawQuery);
  }, [question, rawQuery]);
  const missingRequiredFilter = requiredFilter?.violation ?? null;

  if (!expanded) {
    return null;
  }

  const handleAddRequiredFilter = (filter: Lib.Filterable) => {
    const nextQuery = Lib.dropEmptyStages(Lib.filter(rawQuery, 0, filter));
    updateQuestion(question.setQuery(nextQuery), { run: true });
  };

  return (
    <Flex
      className={cx(ViewTitleHeaderS.FilterPanel, S.root, {
        [S.withLeadingPill]: missingRequiredFilter != null,
      })}
      bg="background_page-secondary"
      align="center"
      data-testid="qb-filters-panel"
    >
      {missingRequiredFilter != null && (
        <Box className={S.leadingPill}>
          <MissingRequiredFilterPopover
            query={rawQuery}
            violation={missingRequiredFilter}
            opened={isRequiredFilterPickerOpen}
            onOpenChange={onRequiredFilterPickerOpenChange}
            onAddFilter={handleAddRequiredFilter}
          />
        </Box>
      )}
      <Box flex={1} miw={0}>
        <QueryFilterBar
          ref={filterBarRef}
          query={query}
          location="question_header"
          focusHotkey="F"
          requiredFilter={requiredFilter}
          editedQuestionId={editedQuestionId}
          onChange={handleChange}
        />
      </Box>
    </Flex>
  );
};
