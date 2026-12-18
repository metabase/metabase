import _ from "underscore";

import { SearchFilterKeys } from "metabase/common/search/constants";
import type { URLSearchFilterQueryParams } from "metabase/common/search/types";
import type { Location } from "metabase/router";
import { type SearchQuery, parseSearchQuery } from "metabase/utils/browser";

const LEGACY_CURATED_FILTER_KEY = "verified";

export function isSearchPageLocation(location?: Location): boolean {
  return location ? /^\/?search$/.test(location.pathname) : false;
}

export function getSearchTextFromLocation(location: Location): string {
  if (isSearchPageLocation(location)) {
    return new URLSearchParams(location.search).get("q") || "";
  }
  return "";
}

function withLegacyCuratedFilter({
  [LEGACY_CURATED_FILTER_KEY]: legacyCurated,
  ...query
}: SearchQuery): SearchQuery {
  return legacyCurated != null && query[SearchFilterKeys.Curated] == null
    ? { ...query, [SearchFilterKeys.Curated]: legacyCurated }
    : query;
}

export function getFiltersFromLocation(
  location: Location,
): URLSearchFilterQueryParams {
  if (isSearchPageLocation(location)) {
    return _.pick(
      withLegacyCuratedFilter(parseSearchQuery(location.search)),
      Object.values(SearchFilterKeys),
    );
  }
  return {};
}
