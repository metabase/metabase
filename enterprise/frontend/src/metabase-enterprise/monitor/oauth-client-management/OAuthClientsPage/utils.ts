import type {
  QueryParam,
  UrlStateConfig,
} from "metabase/common/hooks/use-url-state";
import {
  getFirstParamValue,
  parsePage,
  parseQuery,
  parseSortColumn,
  parseSortDirection,
} from "metabase/common/hooks/use-url-state";
import {
  OAUTH_CLIENT_STATUSES,
  type OAuthClientListParams,
} from "metabase-types/api";

import {
  DEFAULT_SORT_COLUMN,
  DEFAULT_SORT_DIRECTION,
  DEFAULT_TAB,
  TAB_SORT_COLUMNS,
} from "./constants";
import type { OAuthClientsTab, OAuthClientsUrlState } from "./types";

const isTab = (value: string): value is OAuthClientsTab =>
  OAUTH_CLIENT_STATUSES.some((status) => status === value);

const parseTab = (param: QueryParam): OAuthClientsTab => {
  const value = getFirstParamValue(param);
  return typeof value === "string" && isTab(value) ? value : DEFAULT_TAB;
};

export const urlStateConfig: UrlStateConfig<OAuthClientsUrlState> = {
  parse: (query) => {
    const tab = parseTab(query.tab);
    return {
      page: parsePage(query.page),
      query: parseQuery(query.query),
      tab,
      sort_column: parseSortColumn(
        query.sort_column,
        TAB_SORT_COLUMNS[tab],
        DEFAULT_SORT_COLUMN,
      ),
      sort_direction: parseSortDirection(
        query.sort_direction,
        DEFAULT_SORT_DIRECTION,
      ),
    };
  },
  serialize: (state) => ({
    page: state.page === 0 ? undefined : String(state.page),
    query: state.query || undefined,
    tab: state.tab === DEFAULT_TAB ? undefined : state.tab,
    sort_column:
      state.sort_column === DEFAULT_SORT_COLUMN ? undefined : state.sort_column,
    sort_direction:
      state.sort_direction === DEFAULT_SORT_DIRECTION
        ? undefined
        : state.sort_direction,
  }),
};

export const buildListParams = (
  state: OAuthClientsUrlState,
  pageSize: number,
): OAuthClientListParams => ({
  limit: pageSize,
  offset: state.page * pageSize,
  status: state.tab,
  // the endpoint rejects a blank query
  query: state.query.trim() || undefined,
  "sort-column": state.sort_column,
  "sort-direction": state.sort_direction,
});
