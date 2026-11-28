import { useEffect, useMemo, useRef, useState } from "react";

import type { FilterBarHandle, FilterStages } from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import { createQueryAdapter } from "./adapter";
import { queryToStages } from "./query-to-stages";
import { stagesToQuery } from "./stages-to-query";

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
  const [defaultValue] = useState(() => queryToStages(query));
  const adapter = useMemo(() => createQueryAdapter(query), [query]);

  useEffect(() => {
    const syncedQuery = syncedQueryRef.current;
    const isSameQuery =
      query === syncedQuery ||
      Lib.areQueriesEqual(Lib.toJsQuery(query), Lib.toJsQuery(syncedQuery));
    if (!isSameQuery) {
      syncedQueryRef.current = query;
      ref.current?.setValue(queryToStages(query));
    }
  }, [query]);

  const handleChange = (stages: FilterStages<Lib.FilterClause>) => {
    const nextQuery = stagesToQuery(query, stages);
    syncedQueryRef.current = nextQuery;
    onChange(nextQuery);
  };

  return { ref, defaultValue, adapter, handleChange };
};
