import { useMemo } from "react";

import type * as Lib from "metabase-lib";

import { useStatsData } from "./use-stats-data";
import { getValueCountsQuery, parseValueCounts } from "./utils";

type UseValueCountsProps = {
  query: Lib.Query;
  stageIndex: number;
  column: Lib.ColumnMetadata | null;
};

export const useValueCounts = ({
  query,
  stageIndex,
  column,
}: UseValueCountsProps): ReadonlyMap<string, number> | null => {
  const statsQuery = useMemo(
    () => (column ? getValueCountsQuery(query, stageIndex, column) : null),
    [query, stageIndex, column],
  );
  const data = useStatsData(statsQuery);

  return useMemo(() => (data ? parseValueCounts(data.rows) : null), [data]);
};
