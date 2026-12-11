import { useMemo } from "react";
import { useLatest, useMountedState } from "react-use";

import type * as Lib from "metabase-lib";

/** Checks that a callback's query and stage have not changed and its owner is still mounted. */
export function useIsCurrentQuery(query: Lib.Query, stageIndex: number) {
  const version = useMemo(() => ({ query, stageIndex }), [query, stageIndex]);
  const latest = useLatest(version);
  const isMounted = useMountedState();

  return () => isMounted() && latest.current === version;
}
