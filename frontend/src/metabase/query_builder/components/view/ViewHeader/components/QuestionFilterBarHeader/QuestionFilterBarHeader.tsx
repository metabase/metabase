import { QueryFilterBar } from "metabase/querying/filters/components/QueryFilterBar";
import { Box } from "metabase/ui";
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

  if (!expanded) {
    return null;
  }

  return (
    <Box
      className={ViewTitleHeaderS.FilterPanel}
      data-testid="qb-filters-panel"
    >
      <QueryFilterBar query={question.query()} onChange={handleChange} />
    </Box>
  );
};
