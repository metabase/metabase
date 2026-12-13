import { useEffect, useMemo, useRef, useState } from "react";

import type { FilterBarHandle, FilterTrees } from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import { createQueryAdapter } from "./adapter";
import { queryToTrees, toComparableQuery } from "./query-to-trees";
import { treesToQuery } from "./trees-to-query";

type UseQueryFilterBarProps = {
  query: Lib.Query;
  stageIndex?: number;
  onChange: (query: Lib.Query) => void;
};

export const useQueryFilterBar = ({
  query,
  stageIndex,
  onChange,
}: UseQueryFilterBarProps) => {
  const stageIndexes = useMemo(
    () => (stageIndex === undefined ? Lib.stageIndexes(query) : [stageIndex]),
    [query, stageIndex],
  );
  const ref = useRef<FilterBarHandle<Lib.FilterClause>>(null);
  const syncedQueryRef = useRef(query);
  const [defaultValue] = useState(() => queryToTrees(query, stageIndexes));
  const adapter = useMemo(
    () => createQueryAdapter(query, stageIndexes),
    [query, stageIndexes],
  );

  useEffect(() => {
    const syncedQuery = syncedQueryRef.current;
    const isSameQuery =
      query === syncedQuery ||
      Lib.areQueriesEqual(
        toComparableQuery(query),
        toComparableQuery(syncedQuery),
      );
    if (!isSameQuery) {
      syncedQueryRef.current = query;
      ref.current?.setValue(queryToTrees(query, stageIndexes));
    }
  }, [query, stageIndexes]);

  const handleChange = (trees: FilterTrees<Lib.FilterClause>) => {
    const nextQuery = treesToQuery(query, stageIndexes, trees);
    syncedQueryRef.current = nextQuery;
    onChange(nextQuery);
  };

  return { ref, defaultValue, adapter, handleChange };
};
