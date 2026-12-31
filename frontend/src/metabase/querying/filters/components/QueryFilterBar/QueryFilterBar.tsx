import { type Ref, useImperativeHandle, useMemo } from "react";

import { FilterBar } from "metabase/filter-bar";
import type { RequiredFilterState } from "metabase/querying/required-filter";
import type * as Lib from "metabase-lib";
import type { CardId } from "metabase-types/api";

import type { FilterBarLocation } from "./analytics";
import { StatsRequiredFilterContext } from "./stats/required-filter-context";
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
  requiredFilter?: RequiredFilterState;
  editedQuestionId?: CardId;
  ref?: Ref<QueryFilterBarHandle>;
  onChange: (query: Lib.Query) => void;
};

export const QueryFilterBar = ({
  query,
  stageIndex,
  location,
  autoFocus,
  focusHotkey,
  requiredFilter,
  editedQuestionId,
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
    requiredFilter,
    onChange,
  });

  useImperativeHandle(ref, () => ({ focus: () => barRef.current?.focus() }), [
    barRef,
  ]);

  const isEnforced = requiredFilter?.isEnforced ?? false;
  const statsRequiredFilter = useMemo(
    () => ({ isEnforced, editedQuestionId }),
    [isEnforced, editedQuestionId],
  );

  return (
    <StatsRequiredFilterContext value={statsRequiredFilter}>
      <FilterBar
        ref={barRef}
        defaultValue={defaultValue}
        adapter={adapter}
        autoFocus={autoFocus}
        focusHotkey={focusHotkey}
        onChange={handleChange}
      />
    </StatsRequiredFilterContext>
  );
};
