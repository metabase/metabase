import { useEffect, useMemo, useRef, useState } from "react";

import type {
  FilterBarHandle,
  FilterTree,
  FilterTrees,
} from "metabase/filter-bar";
import { useSetting } from "metabase/settings";
import * as Lib from "metabase-lib";

import { type QueryAdapterOptions, createQueryAdapter } from "./adapter";
import {
  type FilterBarLocation,
  trackFilterBarChange,
  trackFilterBarCustomExpressionCreated,
} from "./analytics";
import { queryToTrees } from "./query-to-trees";
import { getTopLevelTrees, treesToQuery } from "./trees-to-query";
import { isSameQuery } from "./utils";

type UseQueryFilterBarProps = {
  query: Lib.Query;
  stageIndex?: number;
  location: FilterBarLocation;
  renderCustomExpressionEditor?: QueryAdapterOptions["renderCustomExpressionEditor"];
  onChange: (query: Lib.Query) => void;
};

const hasFilter = (
  tree: FilterTree<Lib.FilterClause>,
  filter: Lib.FilterClause,
): boolean =>
  tree.type === "leaf"
    ? tree.filter === filter
    : tree.children.some((child) => hasFilter(child, filter));

export const useQueryFilterBar = ({
  query,
  stageIndex,
  location,
  renderCustomExpressionEditor,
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
        findOwnerFilter: (treeIndex, filter) => {
          const tree = treesRef.current.at(treeIndex);
          const index = tree
            ? getTopLevelTrees(tree).findIndex((child) =>
                hasFilter(child, filter),
              )
            : -1;
          return index >= 0
            ? Lib.filters(query, stageIndexes[treeIndex]).at(index)
            : undefined;
        },
        renderCustomExpressionEditor,
      }),
    [
      query,
      stageIndexes,
      dateFormatting,
      location,
      renderCustomExpressionEditor,
    ],
  );

  useEffect(() => {
    if (isSameQuery(query, syncedQueryRef.current)) {
      return;
    }
    syncedQueryRef.current = query;
    // a change elsewhere in the query keeps the Bar's filters, and so an open editor's target
    const hasSameFilters =
      treesRef.current.length <= stageIndexes.length &&
      isSameQuery(treesToQuery(query, stageIndexes, treesRef.current), query);
    if (!hasSameFilters) {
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
