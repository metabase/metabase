import { QueryFilterBar } from "metabase/querying/filters/components/QueryFilterBar";
import { Box } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import ViewTitleHeaderS from "../../ViewTitleHeader.module.css";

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
  const handleChange = (query: Lib.Query) => {
    updateQuestion(question.setQuery(query), { run: true });
  };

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
