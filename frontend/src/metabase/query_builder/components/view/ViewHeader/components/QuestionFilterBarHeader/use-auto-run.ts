import { getRequiredFilterState } from "metabase/querying/required-filter";
import { useSelector } from "metabase/redux";
import type * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import {
  getFirstQueryResult,
  getOriginalQuestion,
} from "../../../../../store/selectors";

const FAST_RUN_MAX_MS = 2000;

type UseAutoRunOpts = {
  question: Question;
  updateQuestion: (question: Question, opts?: { run?: boolean }) => void;
};

export const useAutoRun = ({ question, updateQuestion }: UseAutoRunOpts) => {
  const result = useSelector(getFirstQueryResult);
  const originalQuestion = useSelector(getOriginalQuestion);

  const isFast =
    question.canAutoRun() &&
    !!result &&
    !result.error &&
    result.running_time < FAST_RUN_MAX_MS;

  const handleChange = (query: Lib.Query) => {
    const nextQuestion = question.setQuery(query);
    const clearsRequiredFilterViolation =
      getRequiredFilterState(question, originalQuestion).violation !== null &&
      getRequiredFilterState(nextQuestion, originalQuestion).violation === null;
    updateQuestion(nextQuestion, {
      run:
        isFast || (clearsRequiredFilterViolation && nextQuestion.canAutoRun()),
    });
  };

  return { handleChange };
};
