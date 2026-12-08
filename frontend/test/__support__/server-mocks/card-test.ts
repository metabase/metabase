import fetchMock from "fetch-mock";

import type {
  CardTest,
  CardTestId,
  RunCardTestResponse,
} from "metabase-types/api";

type ResponseOpts = {
  delay?: number;
};

export function setupListCardTestsEndpoint(
  tests: CardTest[],
  { delay }: ResponseOpts = {},
) {
  fetchMock.get("path:/api/ee/card-test", tests, { delay });
}

export function setupListCardTestsEndpointError(message: string) {
  fetchMock.get("path:/api/ee/card-test", { status: 500, body: message });
}

export function setupGetCardTestEndpoint(
  test: CardTest,
  { delay }: ResponseOpts = {},
) {
  fetchMock.get(`path:/api/ee/card-test/${test.id}`, test, { delay });
}

export function setupGetCardTestEndpointError(
  testId: CardTestId,
  { status, message }: { status: number; message: string },
) {
  fetchMock.get(`path:/api/ee/card-test/${testId}`, { status, body: message });
}

export function setupRunCardTestEndpoint(
  testId: CardTestId,
  response: RunCardTestResponse,
) {
  fetchMock.post(`path:/api/ee/card-test/${testId}/run`, response);
}

export function setupGetCardTestEndpointWithResponse(
  testId: CardTestId,
  getTest: () => CardTest,
) {
  fetchMock.get(`path:/api/ee/card-test/${testId}`, () => getTest());
}

export function setupRunCardTestEndpointError(
  testId: CardTestId,
  { status, body }: { status: number; body: Record<string, unknown> },
) {
  fetchMock.post(`path:/api/ee/card-test/${testId}/run`, { status, body });
}
