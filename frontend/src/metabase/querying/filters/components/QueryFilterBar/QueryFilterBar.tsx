import { type Ref, useImperativeHandle } from "react";

import { FilterBar } from "metabase/filter-bar";
import { Box } from "metabase/ui";
import type * as Lib from "metabase-lib";

import type { FilterBarLocation } from "./analytics";
import { useQueryFilterBar } from "./use-query-filter-bar";

export type QueryFilterBarHandle = {
  focus: () => void;
  runAfterEditorExit: (action: () => void) => void;
};

type QueryFilterBarProps = {
  query: Lib.Query;
  stageIndex?: number;
  location: FilterBarLocation;
  autoFocus?: boolean;
  focusHotkey?: string;
  ref?: Ref<QueryFilterBarHandle>;
  onChange: (query: Lib.Query) => void;
};

export const QueryFilterBar = ({
  query,
  stageIndex,
  location,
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
    location,
    onChange,
  });

  useImperativeHandle(
    ref,
    () => ({
      focus: () => barRef.current?.focus(),
      runAfterEditorExit: (action) => {
        if (barRef.current) {
          barRef.current.runAfterEditorExit(action);
        } else {
          action();
        }
      },
    }),
    [barRef],
  );

  return (
    // the Bar asks before its own clicks discard a formula, so the formula's dialog ignores them
    <Box display="contents" data-ignore-editor-clicks="true">
      <FilterBar
        ref={barRef}
        defaultValue={defaultValue}
        adapter={adapter}
        autoFocus={autoFocus}
        focusHotkey={focusHotkey}
        onChange={handleChange}
      />
    </Box>
  );
};
