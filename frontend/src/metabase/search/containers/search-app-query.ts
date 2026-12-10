import _ from "underscore";

import {
  filterEnabledSearchTypes,
  getFiltersFromLocation,
  getSearchTextFromLocation,
} from "metabase/common/search";
import {
  SearchContextTypes,
  SearchFilterKeys,
} from "metabase/common/search/constants";
import type { Location } from "metabase/router";
import type { SearchRequest } from "metabase-types/api";

import { PAGE_SIZE } from "./constants";

export const getPageFromLocation = (location: Location) => {
  const page = new URLSearchParams(location.search).get("page");
  const maybePage = page ? parseInt(page, 10) : 0;
  return maybePage || 0;
};

/**
 * The search the search page runs for `location`. The type filter sends the same request, so it reads the counts per
 * type from the cached response.
 */
export function getSearchAppQuery(location: Location): SearchRequest {
  const searchFilters = getFiltersFromLocation(location);
  const models = searchFilters[SearchFilterKeys.Type];
  const page = getPageFromLocation(location);

  // Unjustified type cast. FIXME
  return {
    q: getSearchTextFromLocation(location),
    ..._.omit(searchFilters, SearchFilterKeys.Type),
    models: !models
      ? undefined
      : filterEnabledSearchTypes(Array.isArray(models) ? models : [models]),
    limit: PAGE_SIZE,
    offset: PAGE_SIZE * page,
    context: SearchContextTypes.SEARCH_APP,
    include_dashboard_questions: true,
    include_model_counts: true,
  } as SearchRequest;
}
