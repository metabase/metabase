import { useState } from "react";
import { useCustomCompareEffect } from "react-use";

import { useLazyGetAdhocStatsQueryQuery } from "metabase/api";
import * as Lib from "metabase-lib";
import type { DatasetData } from "metabase-types/api";

import { isSameQuery } from "../utils";

import { useIsSlowRun, useRetainStats } from "./StatsContext";

export const STATS_TIMEOUT_MS = 2000;

export const useStatsData = (
  statsQuery: Lib.Query | null,
): DatasetData | null => {
  const [fetchStats, { currentData: dataset }] =
    useLazyGetAdhocStatsQueryQuery();
  const retainStats = useRetainStats();
  const isSlowRun = useIsSlowRun();
  const [isSkipped, setIsSkipped] = useState(false);

  const canAutoRun =
    statsQuery && Lib.databaseDisplayInfo(statsQuery)?.autoRunQueries;
  const runnableQuery = canAutoRun ? statsQuery : null;

  useCustomCompareEffect<
    [Lib.Query | null, typeof fetchStats, typeof retainStats]
  >(
    () => {
      // a slow run only stops new requests: stats already shown stay
      setIsSkipped(isSlowRun);
      if (!runnableQuery || isSlowRun) {
        return;
      }
      const jsQuery = Lib.toJsQuery(runnableQuery);
      const request = fetchStats(jsQuery, true);
      retainStats(jsQuery);
      const timeoutId = setTimeout(() => request.abort(), STATS_TIMEOUT_MS);
      return () => {
        clearTimeout(timeoutId);
        request.abort();
      };
    },
    [runnableQuery, fetchStats, retainStats],
    ([prevQuery], [nextQuery]) => isSameQuery(prevQuery, nextQuery),
  );

  return runnableQuery && !isSkipped && dataset && !dataset.error
    ? dataset.data
    : null;
};
