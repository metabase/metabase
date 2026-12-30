import fetchMock, { type RouteResponse } from "fetch-mock";

import type { GenerateCustomExpressionResponse } from "metabase-types/api";

const GENERATE_CUSTOM_EXPRESSION_ROUTE_NAME = "generate-custom-expression";

export function setupGenerateCustomExpressionEndpoint(
  response: RouteResponse = {
    expression: "Average([Total])",
    name: "Average total",
  } satisfies GenerateCustomExpressionResponse,
) {
  fetchMock.removeRoute(GENERATE_CUSTOM_EXPRESSION_ROUTE_NAME);
  fetchMock.post("path:/api/custom-expression/generate", response, {
    name: GENERATE_CUSTOM_EXPRESSION_ROUTE_NAME,
  });
}
