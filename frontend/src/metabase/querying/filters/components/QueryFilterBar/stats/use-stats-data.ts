import { useCustomCompareEffect } from "react-use";

import { useLazyGetAdhocStatsQueryQuery } from "metabase/api";
import * as Lib from "metabase-lib";
import type { CardId, DatasetData } from "metabase-types/api";

import { isSameQuery } from "../utils";

import { useRetainStats } from "./StatsContext";
import { useStatsRequiredFilter } from "./required-filter-context";

export const STATS_TIMEOUT_MS = 2000;

export const useStatsData = (
  statsQuery: Lib.Query | null,
): DatasetData | null => {
  const [fetchStats, { currentData: dataset }] =
    useLazyGetAdhocStatsQueryQuery();
  const retainStats = useRetainStats();
  const { isEnforced, editedQuestionId } = useStatsRequiredFilter();

  const canAutoRun =
    statsQuery && Lib.databaseDisplayInfo(statsQuery)?.autoRunQueries;
  const isBlockedByRequiredFilter =
    statsQuery !== null &&
    isEnforced &&
    Lib.requiredFilterViolation(statsQuery) != null;
  const runnableQuery =
    canAutoRun && !isBlockedByRequiredFilter ? statsQuery : null;

  useCustomCompareEffect<
    [
      Lib.Query | null,
      CardId | undefined,
      typeof fetchStats,
      typeof retainStats,
    ]
  >(
    () => {
      if (!runnableQuery) {
        return;
      }
      const jsQuery = Lib.toJsQuery(runnableQuery);
      const requestArgs =
        editedQuestionId !== undefined
          ? { ...jsQuery, question_id: editedQuestionId }
          : jsQuery;
      const request = fetchStats(requestArgs, true);
      retainStats(requestArgs);
      const timeoutId = setTimeout(() => request.abort(), STATS_TIMEOUT_MS);
      return () => {
        clearTimeout(timeoutId);
        request.abort();
      };
    },
    [runnableQuery, editedQuestionId, fetchStats, retainStats],
    ([prevQuery, prevEditedId], [nextQuery, nextEditedId]) =>
      prevEditedId === nextEditedId && isSameQuery(prevQuery, nextQuery),
  );

  return runnableQuery && dataset && !dataset.error ? dataset.data : null;
};
