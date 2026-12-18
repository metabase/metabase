import { type Ref, useImperativeHandle } from "react";

import { FilterBar } from "metabase/filter-bar";
import type * as Lib from "metabase-lib";

import { useQueryFilterBar } from "./use-query-filter-bar";

export type QueryFilterBarHandle = {
  focus: () => void;
};

type QueryFilterBarProps = {
  query: Lib.Query;
  stageIndex?: number;
  autoFocus?: boolean;
  focusHotkey?: string;
  ref?: Ref<QueryFilterBarHandle>;
  onChange: (query: Lib.Query) => void;
};

export const QueryFilterBar = ({
  query,
  stageIndex,
  autoFocus,
  focusHotkey,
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
    onChange,
  });

  useImperativeHandle(ref, () => ({ focus: () => barRef.current?.focus() }), [
    barRef,
  ]);

  return (
    <FilterBar
      ref={barRef}
      defaultValue={defaultValue}
      adapter={adapter}
      autoFocus={autoFocus}
      focusHotkey={focusHotkey}
      onChange={handleChange}
    />
  );
};
