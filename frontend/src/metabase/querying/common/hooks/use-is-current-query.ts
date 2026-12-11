import { useMemo } from "react";
import { useLatest, useMountedState } from "react-use";

import type * as Lib from "metabase-lib";

/**
 * Returns a function that is true while the component is mounted and still renders with the same
 * `query` object and `stageIndex` as the render that made the function.
 */
export function useIsCurrentQuery(query: Lib.Query, stageIndex: number) {
  const version = useMemo(() => ({ query, stageIndex }), [query, stageIndex]);
  const latest = useLatest(version);
  const isMounted = useMountedState();

  return () => isMounted() && latest.current === version;
}
