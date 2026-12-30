import { useEffect, useMemo, useRef, useState } from "react";

import type { FilterBarHandle, FilterTrees } from "metabase/filter-bar";
import { useSetting } from "metabase/settings";
import * as Lib from "metabase-lib";

import type { CustomExpressionHost } from "./CustomExpression";
import { createQueryAdapter } from "./adapter";
import {
  type FilterBarLocation,
  trackFilterBarChange,
  trackFilterBarCustomExpressionCreated,
} from "./analytics";
import { queryToTrees } from "./query-to-trees";
import { treesToQuery } from "./trees-to-query";
import { isSameQuery } from "./utils";

type UseQueryFilterBarProps = {
  query: Lib.Query;
  stageIndex?: number;
  location: FilterBarLocation;
  customExpressionHost?: CustomExpressionHost;
  onChange: (query: Lib.Query) => void;
};

export const useQueryFilterBar = ({
  query,
  stageIndex,
  location,
  customExpressionHost,
  onChange,
}: UseQueryFilterBarProps) => {
  const stageIndexes = useMemo(
    () => (stageIndex === undefined ? Lib.stageIndexes(query) : [stageIndex]),
    [query, stageIndex],
  );
  const ref = useRef<FilterBarHandle<Lib.FilterClause>>(null);
  const syncedQueryRef = useRef(query);
  const [defaultValue] = useState(() => queryToTrees(query, stageIndexes));
  const treesRef = useRef(defaultValue);
  const dateFormatting = useSetting("custom-formatting")?.["type/Temporal"];
  const adapter = useMemo(
    () =>
      createQueryAdapter(query, stageIndexes, dateFormatting, {
        onCustomExpressionCreate: () =>
          trackFilterBarCustomExpressionCreated(location),
        customExpressionHost,
      }),
    [query, stageIndexes, dateFormatting, location, customExpressionHost],
  );

  useEffect(() => {
    if (isSameQuery(query, syncedQueryRef.current)) {
      return;
    }
    syncedQueryRef.current = query;
    // new trees would take the place of the filter from an open formula
    const keepsTrees =
      ref.current?.hasInlineEditor() &&
      isSameQuery(treesToQuery(query, stageIndexes, treesRef.current), query);
    if (!keepsTrees) {
      treesRef.current = queryToTrees(query, stageIndexes);
      ref.current?.setValue(treesRef.current);
    }
  }, [query, stageIndexes]);

  const handleChange = (trees: FilterTrees<Lib.FilterClause>) => {
    const nextQuery = treesToQuery(query, stageIndexes, trees);
    trackFilterBarChange({
      previousTrees: treesRef.current,
      trees,
      adapter,
      location,
    });
    treesRef.current = trees;
    syncedQueryRef.current = nextQuery;
    onChange(nextQuery);
  };

  return { ref, defaultValue, adapter, handleChange };
};
