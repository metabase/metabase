import { useEffect, useState } from "react";

import { cardApi, datasetApi } from "metabase/api";
import { type DispatchFn, useDispatch } from "metabase/redux";
import type { CardId, Dataset, DatasetQuery } from "metabase-types/api";

type AnalysisRunRequest = {
  cardId: CardId | undefined;
  datasetQuery: DatasetQuery | undefined;
};

type AnalysisRun = {
  dataset: Dataset | undefined;
  error: unknown;
  isRunning: boolean;
};

type RunState = AnalysisRun & {
  /** What was run. It changes only when a new run starts. */
  startedRequest: AnalysisRunRequest;
  /** The card and query the result is for. */
  request: AnalysisRunRequest;
};

const NO_RUN: AnalysisRun = {
  dataset: undefined,
  error: undefined,
  isRunning: false,
};

/**
 * Whether the result for `current` answers `next` too: they have the same
 * query, or the same card while one of their queries isn't built.
 */
function isAnsweredBy(next: AnalysisRunRequest, current: AnalysisRunRequest) {
  const isSameQuery =
    next.datasetQuery !== undefined &&
    next.datasetQuery === current.datasetQuery;
  const isSameCard =
    next.cardId !== undefined &&
    next.cardId === current.cardId &&
    (next.datasetQuery === undefined || current.datasetQuery === undefined);
  return isSameQuery || isSameCard;
}

/** The run for `next`: `run` when its result answers it, or a new one. */
function getRunFor(
  next: AnalysisRunRequest,
  run: RunState | undefined,
): RunState | undefined {
  if (next.cardId === undefined && next.datasetQuery === undefined) {
    return undefined;
  }
  if (run === undefined || !isAnsweredBy(next, run.request)) {
    return {
      ...NO_RUN,
      isRunning: true,
      startedRequest: next,
      request: next,
    };
  }
  const cardId = next.cardId ?? run.request.cardId;
  const datasetQuery = next.datasetQuery ?? run.request.datasetQuery;
  if (
    cardId === run.request.cardId &&
    datasetQuery === run.request.datasetQuery
  ) {
    return run;
  }
  return { ...run, request: { cardId, datasetQuery } };
}

function startRequest(
  dispatch: DispatchFn,
  { cardId, datasetQuery }: AnalysisRunRequest,
) {
  if (cardId !== undefined) {
    return dispatch(cardApi.endpoints.getCardQuery.initiate({ cardId }));
  }
  if (datasetQuery !== undefined) {
    return dispatch(datasetApi.endpoints.getAdhocQuery.initiate(datasetQuery));
  }
  return undefined;
}

/**
 * Runs the card when `cardId` is given, and `datasetQuery` otherwise. It runs
 * again only when the result it has doesn't answer the new request:
 * invalidating the card's tags doesn't, and neither does switching to the
 * card from its own query. `datasetQuery` is compared by identity.
 */
export function useAnalysisRun({
  cardId,
  datasetQuery,
}: AnalysisRunRequest): AnalysisRun {
  const dispatch = useDispatch();
  const [run, setRun] = useState<RunState>();

  // Updated while rendering, so that no render gives the last request's result
  // for a new one.
  const nextRun = getRunFor({ cardId, datasetQuery }, run);
  if (nextRun !== run) {
    setRun(nextRun);
  }

  const startedRequest = nextRun?.startedRequest;
  useEffect(() => {
    if (startedRequest === undefined) {
      return;
    }
    const promise = startRequest(dispatch, startedRequest);
    if (promise === undefined) {
      return;
    }
    const finish = (result: Pick<AnalysisRun, "dataset" | "error">) =>
      setRun(
        (run) =>
          run &&
          (run.startedRequest === startedRequest
            ? { ...run, ...result, isRunning: false }
            : run),
      );
    promise
      .unwrap()
      .then(
        (dataset) => finish({ dataset, error: undefined }),
        (error: unknown) => finish({ dataset: undefined, error }),
      )
      // Subscribed while it runs, so that invalidating the card's tags, as a
      // rename does, refetches the result instead of dropping it. Once the
      // result is in, invalidating doesn't run it again.
      .finally(() => promise.unsubscribe());
    return () => promise.abort();
  }, [dispatch, startedRequest]);

  if (nextRun === undefined) {
    return NO_RUN;
  }
  const { dataset, error, isRunning } = nextRun;
  return { dataset, error, isRunning };
}
