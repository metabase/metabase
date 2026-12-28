import { useState } from "react";
import { useDebounce } from "react-use";

import { skipToken, useSearchQuery } from "metabase/api";
import {
  DEFAULT_SEARCH_LIMIT,
  SEARCH_DEBOUNCE_DURATION,
} from "metabase/utils/constants";
import type { SearchContext, SearchModel } from "metabase-types/api";

type UseDebouncedSearchOpts = {
  searchText?: string;
  models?: SearchModel[];
  context: SearchContext;
};

export function useDebouncedSearch({
  searchText,
  models,
  context,
}: UseDebouncedSearchOpts) {
  const [debouncedSearchText, setDebouncedSearchText] = useState<string>();
  useDebounce(
    () => setDebouncedSearchText(searchText),
    SEARCH_DEBOUNCE_DURATION,
    [searchText],
  );

  // `currentData` and `isFetching` describe the current search only, so the
  // results of an earlier search, or the error of an earlier attempt, never
  // show (or stay selectable) while a new request runs or after it fails.
  const {
    currentData: response,
    error,
    isFetching,
  } = useSearchQuery(
    debouncedSearchText
      ? {
          q: debouncedSearchText,
          limit: DEFAULT_SEARCH_LIMIT,
          context,
          models,
        }
      : skipToken,
    { refetchOnMountOrArgChange: true },
  );

  return {
    // A failed refetch of the same search keeps its earlier results.
    results: error != null ? [] : (response?.data ?? []),
    total: response?.total ?? 0,
    isTotalCapped: response?.total_capped ?? false,
    error,
    isLoading: isFetching || searchText !== debouncedSearchText,
  };
}
