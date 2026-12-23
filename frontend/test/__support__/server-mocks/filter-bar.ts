import fetchMock, { type RouteResponse } from "fetch-mock";

import type { AskAiFiltersResponse } from "metabase-types/api";

const ASK_AI_FILTERS_ROUTE_NAME = "ask-ai-filters";

export function setupAskAiFiltersEndpoint(
  response: RouteResponse = { filters: [] } satisfies AskAiFiltersResponse,
) {
  fetchMock.removeRoute(ASK_AI_FILTERS_ROUTE_NAME);
  fetchMock.post("path:/api/filter-bar/ask-ai", response, {
    name: ASK_AI_FILTERS_ROUTE_NAME,
  });
}
