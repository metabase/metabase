import fetchMock from "fetch-mock";

import type {
  RunSegmentTestResponse,
  SegmentTest,
  SegmentTestId,
} from "metabase-types/api";

type ResponseOpts = {
  delay?: number;
};

export function setupListSegmentTestsEndpoint(
  tests: SegmentTest[],
  { delay }: ResponseOpts = {},
) {
  fetchMock.get("path:/api/ee/segment-test", tests, { delay });
}

export function setupListSegmentTestsEndpointError(message: string) {
  fetchMock.get("path:/api/ee/segment-test", { status: 500, body: message });
}

export function setupGetSegmentTestEndpoint(
  test: SegmentTest,
  { delay }: ResponseOpts = {},
) {
  fetchMock.get(`path:/api/ee/segment-test/${test.id}`, test, { delay });
}

export function setupGetSegmentTestEndpointError(
  testId: SegmentTestId,
  { status, message }: { status: number; message: string },
) {
  fetchMock.get(`path:/api/ee/segment-test/${testId}`, {
    status,
    body: message,
  });
}

export function setupRunSegmentTestEndpoint(
  testId: SegmentTestId,
  response: RunSegmentTestResponse,
) {
  fetchMock.post(`path:/api/ee/segment-test/${testId}/run`, response);
}

export function setupRunSegmentTestEndpointError(
  testId: SegmentTestId,
  { status, body }: { status: number; body: Record<string, unknown> },
) {
  fetchMock.post(`path:/api/ee/segment-test/${testId}/run`, { status, body });
}
