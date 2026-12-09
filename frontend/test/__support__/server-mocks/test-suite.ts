import fetchMock from "fetch-mock";

import type {
  RunTestSuiteResponse,
  TestSuite,
  TestSuiteId,
  TestSuiteRun,
} from "metabase-types/api";
import { createMockListTestSuiteRunsResponse } from "metabase-types/api/mocks";

export function setupListTestSuitesEndpoint(suites: TestSuite[]) {
  fetchMock.get("path:/api/ee/test-suite", suites);
}

export function setupGetTestSuiteEndpoint(suite: TestSuite) {
  fetchMock.get(`path:/api/ee/test-suite/${suite.id}`, suite);
}

export function setupListTestSuiteRunsEndpoint(
  suiteId: TestSuiteId,
  runs: TestSuiteRun[],
) {
  fetchMock.get(
    `path:/api/ee/test-suite/${suiteId}/runs`,
    createMockListTestSuiteRunsResponse(runs),
  );
}

export function setupGetTestSuiteRunEndpoint(run: TestSuiteRun) {
  fetchMock.get(`path:/api/ee/test-suite/${run.suite_id}/runs/${run.id}`, run);
}

export function setupRunTestSuiteEndpoint(response: RunTestSuiteResponse) {
  fetchMock.post(`path:/api/ee/test-suite/${response.suite_id}/run`, response);
}

export function setupRunTestSuiteEndpointError(
  suiteId: TestSuiteId,
  status: number,
  body: unknown,
) {
  fetchMock.post(`path:/api/ee/test-suite/${suiteId}/run`, { status, body });
}
