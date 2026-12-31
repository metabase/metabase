import { useEffect, useState } from "react";

import { useSelector } from "metabase/redux";
import type * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import {
  getFirstQueryResult,
  getIsRunning,
  getQueryStartTime,
} from "../../../../../store/selectors";

const FAST_RUN_MAX_MS = 2000;

/** True once the current run of the question has been going for `FAST_RUN_MAX_MS` */
const useIsLongRunInProgress = () => {
  const isRunning = useSelector(getIsRunning);
  const queryStartTime = useSelector(getQueryStartTime);
  const [longRunStartTime, setLongRunStartTime] = useState<number | null>(null);

  useEffect(() => {
    if (!isRunning || queryStartTime == null) {
      return;
    }
    const elapsedMs = performance.now() - queryStartTime;
    const timeoutId = setTimeout(
      () => setLongRunStartTime(queryStartTime),
      Math.max(FAST_RUN_MAX_MS - elapsedMs, 0),
    );
    return () => clearTimeout(timeoutId);
  }, [isRunning, queryStartTime]);

  return (
    isRunning && queryStartTime != null && longRunStartTime === queryStartTime
  );
};

type UseAutoRunOpts = {
  question: Question;
  updateQuestion: (question: Question, opts?: { run?: boolean }) => void;
};

/**
 * Applies filter changes to the question and reruns it only when it is known to be fast.
 * `isSlowRun`: the last run took `FAST_RUN_MAX_MS` or more, or the current run has been going that long.
 */
export const useAutoRun = ({ question, updateQuestion }: UseAutoRunOpts) => {
  const result = useSelector(getFirstQueryResult);
  const isLongRunInProgress = useIsLongRunInProgress();

  const isSlowRun =
    isLongRunInProgress || (!!result && result.running_time >= FAST_RUN_MAX_MS);
  const isFast =
    question.canAutoRun() && !!result && !result.error && !isSlowRun;

  const handleChange = (query: Lib.Query) => {
    updateQuestion(question.setQuery(query), { run: isFast });
  };

  return { isSlowRun, handleChange };
};
