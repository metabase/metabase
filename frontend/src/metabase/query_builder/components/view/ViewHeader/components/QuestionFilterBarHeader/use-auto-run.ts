import { useDebouncedCallback } from "@mantine/hooks";
import { useState } from "react";

import { useSelector } from "metabase/redux";
import type * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { getFirstQueryResult } from "../../../../../store/selectors";

const FAST_RUN_MAX_MS = 2000;
const AUTO_RUN_DELAY_MS = 300;

type UseAutoRunOpts = {
  question: Question;
  updateQuestion: (question: Question, opts?: { run?: boolean }) => void;
};

export const useAutoRun = ({ question, updateQuestion }: UseAutoRunOpts) => {
  const result = useSelector(getFirstQueryResult);
  const [pendingQuery, setPendingQuery] = useState<Lib.Query | null>(null);

  const isFast =
    question.canAutoRun() &&
    !!result &&
    !result.error &&
    result.running_time < FAST_RUN_MAX_MS;

  const debounce = useDebouncedCallback((callback: () => void) => callback(), {
    delay: AUTO_RUN_DELAY_MS,
    flushOnUnmount: true,
  });

  const handleChange = (query: Lib.Query) => {
    setPendingQuery(query);
    debounce(() => {
      setPendingQuery(null);
      updateQuestion(question.setQuery(query), { run: isFast });
    });

    if (!isFast) {
      debounce.flush();
    }
  };

  return { query: pendingQuery ?? question.query(), handleChange };
};
