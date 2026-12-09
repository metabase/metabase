import { useEffect, useMemo, useRef, useState } from "react";

import type { FilterBarHandle, FilterTrees } from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import { createQueryAdapter } from "./adapter";
import { queryToTrees } from "./query-to-trees";
import { treesToQuery } from "./trees-to-query";

type UseQueryFilterBarProps = {
  query: Lib.Query;
  onChange: (query: Lib.Query) => void;
};

export const useQueryFilterBar = ({
  query,
  onChange,
}: UseQueryFilterBarProps) => {
  const ref = useRef<FilterBarHandle<Lib.FilterClause>>(null);
  const syncedQueryRef = useRef(query);
  const [defaultValue] = useState(() => queryToTrees(query));
  const adapter = useMemo(() => createQueryAdapter(query), [query]);

  useEffect(() => {
    const syncedQuery = syncedQueryRef.current;
    const isSameQuery =
      query === syncedQuery ||
      Lib.areQueriesEqual(Lib.toJsQuery(query), Lib.toJsQuery(syncedQuery));
    if (!isSameQuery) {
      syncedQueryRef.current = query;
      ref.current?.setValue(queryToTrees(query));
    }
  }, [query]);

  const handleChange = (trees: FilterTrees<Lib.FilterClause>) => {
    const nextQuery = treesToQuery(query, trees);
    syncedQueryRef.current = nextQuery;
    onChange(nextQuery);
  };

  return { ref, defaultValue, adapter, handleChange };
};
