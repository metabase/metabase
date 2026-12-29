import { type Ref, useImperativeHandle } from "react";

import { FilterBar } from "metabase/filter-bar";
import type * as Lib from "metabase-lib";

import type { FilterBarLocation } from "./analytics";
import { SlowRunContext } from "./stats/StatsContext";
import { useQueryFilterBar } from "./use-query-filter-bar";

export type QueryFilterBarHandle = {
  focus: () => void;
};

type QueryFilterBarProps = {
  query: Lib.Query;
  stageIndex?: number;
  location: FilterBarLocation;
  autoFocus?: boolean;
  focusHotkey?: string;
  /** The last run took 2 s or more, or the current run has been going that long, so popovers don't ask for new stats */
  isSlowRun?: boolean;
  ref?: Ref<QueryFilterBarHandle>;
  onChange: (query: Lib.Query) => void;
};

export const QueryFilterBar = ({
  query,
  stageIndex,
  location,
  autoFocus,
  focusHotkey,
  isSlowRun = false,
  ref,
  onChange,
}: QueryFilterBarProps) => {
  const {
    ref: barRef,
    defaultValue,
    adapter,
    handleChange,
  } = useQueryFilterBar({
    query,
    stageIndex,
    location,
    onChange,
  });

  useImperativeHandle(ref, () => ({ focus: () => barRef.current?.focus() }), [
    barRef,
  ]);

  return (
    <SlowRunContext value={isSlowRun}>
      <FilterBar
        ref={barRef}
        defaultValue={defaultValue}
        adapter={adapter}
        autoFocus={autoFocus}
        focusHotkey={focusHotkey}
        onChange={handleChange}
      />
    </SlowRunContext>
  );
};
