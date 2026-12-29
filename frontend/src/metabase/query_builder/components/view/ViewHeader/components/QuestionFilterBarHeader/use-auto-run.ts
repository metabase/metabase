import { useSelector } from "metabase/redux";
import type * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { getFirstQueryResult } from "../../../../../store/selectors";

const FAST_RUN_MAX_MS = 2000;

type UseAutoRunOpts = {
  question: Question;
  updateQuestion: (question: Question, opts?: { run?: boolean }) => void;
};

export const useAutoRun = ({ question, updateQuestion }: UseAutoRunOpts) => {
  const result = useSelector(getFirstQueryResult);

  const isFast =
    question.canAutoRun() &&
    !!result &&
    !result.error &&
    result.running_time < FAST_RUN_MAX_MS;

  const handleChange = (query: Lib.Query) => {
    updateQuestion(question.setQuery(query), { run: isFast });
  };

  return { handleChange };
};
