import { useEffect, useMemo, useRef, useState } from "react";

import type { FilterBarHandle, FilterTrees } from "metabase/filter-bar";
import { useSetting } from "metabase/settings";
import * as Lib from "metabase-lib";

import { createQueryAdapter } from "./adapter";
import { queryToTrees } from "./query-to-trees";
import { treesToQuery } from "./trees-to-query";

const isSameQuery = (left: Lib.Query, right: Lib.Query) =>
  left === right ||
  Lib.areQueriesEqual(
    Lib.toJsQuery(Lib.dropEmptyStages(left)),
    Lib.toJsQuery(Lib.dropEmptyStages(right)),
  );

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
  const dateFormatting = useSetting("custom-formatting")?.["type/Temporal"];
  const adapter = useMemo(
    () => createQueryAdapter(query, stageIndexes, dateFormatting),
    [query, stageIndexes, dateFormatting],
  );

  useEffect(() => {
    if (!isSameQuery(query, syncedQueryRef.current)) {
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
