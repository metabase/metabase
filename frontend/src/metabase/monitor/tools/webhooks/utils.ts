import type {
  QueryParam,
  UrlStateConfig,
} from "metabase/common/hooks/use-url-state";
import {
  getFirstParamValue,
  parsePage,
  parseSortColumn,
  parseSortDirection,
} from "metabase/common/hooks/use-url-state";

import {
  DEFAULT_SORT_COLUMN,
  DEFAULT_SORT_DIRECTION,
  LAST_DELIVERY_STATUS_VALUES,
  MOCK_MODES,
  SORT_COLUMN_VALUES,
} from "./constants";
import type { WebhookListParams, WebhooksUrlState } from "./types";

const parseActive = (param: QueryParam): boolean | null => {
  const value = getFirstParamValue(param);
  if (value === "true") {
    return true;
  }
  if (value === "false") {
    return false;
  }
  return null;
};

const parseOneOf = <T extends string>(
  param: QueryParam,
  values: readonly T[],
): T | null => {
  const value = getFirstParamValue(param);
  return values.find((candidate) => candidate === value) ?? null;
};

export const urlStateConfig: UrlStateConfig<WebhooksUrlState> = {
  parse: (query) => ({
    page: parsePage(query.page),
    query: getFirstParamValue(query.query)?.trim() ?? "",
    active: parseActive(query.active),
    last_delivery_status: parseOneOf(
      query.last_delivery_status,
      LAST_DELIVERY_STATUS_VALUES,
    ),
    sort_column: parseSortColumn(
      query.sort_column,
      SORT_COLUMN_VALUES,
      DEFAULT_SORT_COLUMN,
    ),
    sort_direction: parseSortDirection(
      query.sort_direction,
      DEFAULT_SORT_DIRECTION,
    ),
    mock: parseOneOf(query.mock, MOCK_MODES),
  }),
  serialize: (state) => ({
    page: state.page === 0 ? undefined : String(state.page),
    query: state.query || undefined,
    active: state.active === null ? undefined : String(state.active),
    last_delivery_status: state.last_delivery_status ?? undefined,
    sort_column:
      state.sort_column === DEFAULT_SORT_COLUMN ? undefined : state.sort_column,
    sort_direction:
      state.sort_direction === DEFAULT_SORT_DIRECTION
        ? undefined
        : state.sort_direction,
    mock: state.mock ?? undefined,
  }),
};

export const buildListParams = (
  state: WebhooksUrlState,
  pageSize: number,
): WebhookListParams => ({
  limit: pageSize,
  offset: state.page * pageSize,
  query: state.query || undefined,
  active: state.active ?? undefined,
  last_delivery_status: state.last_delivery_status ?? undefined,
  sort_column: state.sort_column,
  sort_direction: state.sort_direction,
});

export const hasActiveFilters = (state: WebhooksUrlState): boolean =>
  state.active !== null || state.last_delivery_status !== null;
