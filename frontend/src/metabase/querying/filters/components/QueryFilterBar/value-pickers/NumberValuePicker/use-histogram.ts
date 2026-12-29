import { useMemo } from "react";

import * as Lib from "metabase-lib";

import { useStatsData } from "../../stats/use-stats-data";

import {
  type Histogram,
  getHistogramQuery,
  getRangeQuery,
  parseHistogramCounts,
  parseRange,
} from "./histogram";

type UseHistogramProps = {
  query: Lib.Query;
  stageIndex: number;
  column: Lib.ColumnMetadata;
};

export const useHistogram = ({
  query,
  stageIndex,
  column,
}: UseHistogramProps): Histogram | null => {
  const rangeQuery = useMemo(
    () => getRangeQuery(query, stageIndex, column),
    [query, stageIndex, column],
  );
  const rangeData = useStatsData(rangeQuery);
  const range = useMemo(
    () =>
      rangeData ? parseRange(rangeData.rows, Lib.isInteger(column)) : null,
    [rangeData, column],
  );

  const histogramQuery = useMemo(
    () => (range ? getHistogramQuery(query, stageIndex, column, range) : null),
    [query, stageIndex, column, range],
  );
  const histogramData = useStatsData(histogramQuery);
  const counts = useMemo(
    () => (histogramData ? parseHistogramCounts(histogramData.rows) : []),
    [histogramData],
  );

  return useMemo(() => (range ? { ...range, counts } : null), [range, counts]);
};
