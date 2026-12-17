import { FilterPanel } from "metabase/querying/filters/components/FilterPanel";
import type { RequiredFilterState } from "metabase/querying/required-filter";
import { useSelector } from "metabase/redux";
import type { QueryBuilderMode } from "metabase/redux/store";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { getRequiredFilterState } from "../../../../../store/selectors";
import ViewTitleHeaderS from "../../ViewTitleHeader.module.css";

interface FilterHeaderProps {
  question: Question;
  expanded: boolean;
  updateQuestion: (question: Question, opts?: { run?: boolean }) => void;
  /** The required filter state of `question` when it is not the query builder's question. */
  requiredFilter?: RequiredFilterState;
}

export function QuestionFiltersHeader({
  question,
  expanded,
  updateQuestion,
  requiredFilter: requiredFilterProp,
}: FilterHeaderProps) {
  const query = question.query();
  const queryBuilderRequiredFilter = useSelector(getRequiredFilterState);
  const requiredFilter = requiredFilterProp ?? queryBuilderRequiredFilter;

  const handleChange = (query: Lib.Query) => {
    updateQuestion(question.setQuery(query), { run: true });
  };

  if (!expanded) {
    return null;
  }

  return (
    <FilterPanel
      query={query}
      requiredFilter={requiredFilter}
      onChange={handleChange}
      className={ViewTitleHeaderS.FilterPanel}
    />
  );
}

type RenderCheckOpts = {
  question: Question;
  queryBuilderMode: QueryBuilderMode;
};

const shouldRender = ({ question, queryBuilderMode }: RenderCheckOpts) => {
  const { isEditable, isNative } = Lib.queryDisplayInfo(question.query());
  return (
    queryBuilderMode === "view" &&
    !isNative &&
    isEditable &&
    !question.isArchived()
  );
};

QuestionFiltersHeader.shouldRender = shouldRender;
