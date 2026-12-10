import { FilterBar } from "metabase/filter-bar";
import type * as Lib from "metabase-lib";

import { useQueryFilterBar } from "./use-query-filter-bar";

type QueryFilterBarProps = {
  query: Lib.Query;
  stageIndexes: number[];
  autoFocus?: boolean;
  onChange: (query: Lib.Query) => void;
};

export const QueryFilterBar = ({
  query,
  stageIndexes,
  autoFocus,
  onChange,
}: QueryFilterBarProps) => {
  const { ref, defaultValue, adapter, handleChange } = useQueryFilterBar({
    query,
    stageIndexes,
    onChange,
  });

  return (
    <FilterBar
      ref={ref}
      defaultValue={defaultValue}
      adapter={adapter}
      autoFocus={autoFocus}
      onChange={handleChange}
    />
  );
};
