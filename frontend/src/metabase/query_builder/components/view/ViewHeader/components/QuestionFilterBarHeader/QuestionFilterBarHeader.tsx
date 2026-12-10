import { useMemo } from "react";

import { QueryFilterBar } from "metabase/querying/filters/components/QueryFilterBar";
import { Box } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import ViewTitleHeaderS from "../../ViewTitleHeader.module.css";

import { useAutoRun } from "./use-auto-run";

type QuestionFilterBarHeaderProps = {
  question: Question;
  expanded: boolean;
  updateQuestion: (question: Question, opts?: { run?: boolean }) => void;
};

export const QuestionFilterBarHeader = ({
  question,
  expanded,
  updateQuestion,
}: QuestionFilterBarHeaderProps) => {
  const { handleChange } = useAutoRun({ question, updateQuestion });
  const query = useMemo(
    () => Lib.ensureFilterStage(question.query()),
    [question],
  );
  const stageIndexes = useMemo(() => Lib.stageIndexes(query), [query]);

  if (!expanded) {
    return null;
  }

  return (
    <Box
      className={ViewTitleHeaderS.FilterPanel}
      bg="background_page-secondary"
      data-testid="qb-filters-panel"
    >
      <QueryFilterBar
        query={query}
        stageIndexes={stageIndexes}
        onChange={handleChange}
      />
    </Box>
  );
};
