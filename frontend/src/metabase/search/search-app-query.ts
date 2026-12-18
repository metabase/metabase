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

import { PAGE_SIZE } from "./containers/constants";

export const getPageFromLocation = (location: Location) => {
  const page = new URLSearchParams(location.search).get("page");
  const maybePage = page ? parseInt(page, 10) : 0;
  return maybePage || 0;
};

export function getSearchAppQuery(location: Location): SearchRequest {
  const searchFilters = getFiltersFromLocation(location);
  const types = searchFilters[SearchFilterKeys.Type];
  const models = types
    ? filterEnabledSearchTypes(Array.isArray(types) ? types : [types])
    : [];
  const page = getPageFromLocation(location);

  // The router supplies filter values as strings. The API decodes them from query parameters.
  return {
    q: getSearchTextFromLocation(location),
    ..._.omit(searchFilters, SearchFilterKeys.Type),
    models: models.length ? models : undefined,
    limit: PAGE_SIZE,
    offset: PAGE_SIZE * page,
    context: SearchContextTypes.SEARCH_APP,
    include_dashboard_questions: true,
    include_model_counts: models.length ? undefined : true,
  } as SearchRequest;
}

export function getTypesQuery(location: Location): SearchRequest {
  const page = getSearchAppQuery(location);
  if (!page.models?.length) {
    return page;
  }
  return {
    ..._.omit(page, "models", "limit", "offset", "include_model_counts"),
    context: "type-filter",
  };
}
