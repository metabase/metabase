import { useState } from "react";

import { type skipToken, useSearchQuery } from "metabase/api";
import type { SearchRequest } from "metabase-types/api";

type UseSettledSearchOpts = {
  skip?: boolean;
  refetchOnMountOrArgChange?: boolean;
};

/**
 * Runs a search, and returns the outcome of the last one to finish: either its
 * `data` or its `error`, never both. That outcome stays while a new search runs
 * (`isFetching`), so results from before a failure don't come back with it.
 * `isLoading` is only true before any search has finished.
 */
export function useSettledSearch(
  request: SearchRequest | typeof skipToken,
  options?: UseSettledSearchOpts,
) {
  const { data, error, isFetching, isLoading } = useSearchQuery(
    request,
    options,
  );

  // The query drops its error as soon as the arguments change, but keeps `data`.
  const [lastError, setLastError] = useState<unknown>();
  const settledError: unknown = isFetching ? lastError : error;
  if (settledError !== lastError) {
    setLastError(settledError);
  }
  const hasFailed = settledError != null;

  return {
    data: hasFailed ? undefined : data,
    error: settledError,
    isFetching,
    isLoading: isLoading && !hasFailed,
  };
}
