import { type Ref, useImperativeHandle } from "react";

import { FilterBar } from "metabase/filter-bar";
import type * as Lib from "metabase-lib";

import type { CustomExpressionHost } from "./CustomExpression";
import type { FilterBarLocation } from "./analytics";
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
  customExpressionHost?: CustomExpressionHost;
  ref?: Ref<QueryFilterBarHandle>;
  onChange: (query: Lib.Query) => void;
};

export const QueryFilterBar = ({
  query,
  stageIndex,
  location,
  autoFocus,
  focusHotkey,
  customExpressionHost,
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
    customExpressionHost,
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
