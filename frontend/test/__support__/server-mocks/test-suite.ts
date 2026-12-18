import fetchMock from "fetch-mock";

import type {
  CreateTestSuiteRequest,
  RunTestSuiteResponse,
  TestSuite,
  TestSuiteId,
  TestSuiteRun,
  UpdateTestSuiteRequest,
} from "metabase-types/api";
import { createMockListTestSuiteRunsResponse } from "metabase-types/api/mocks";

export function setupListTestSuitesEndpoint(suites: TestSuite[]) {
  fetchMock.get("path:/api/ee/test-suite", suites);
}

export function setupGetTestSuiteEndpoint(suite: TestSuite) {
  const name = `get-test-suite-${suite.id}`;
  fetchMock.removeRoute(name);
  fetchMock.get(`path:/api/ee/test-suite/${suite.id}`, suite, { name });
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
  const name = `get-test-suite-run-${run.id}`;
  fetchMock.removeRoute(name);
  fetchMock.get(`path:/api/ee/test-suite/${run.suite_id}/runs/${run.id}`, run, {
    name,
  });
}

export function setupGetTestSuiteRunEndpointError(
  run: Pick<TestSuiteRun, "id" | "suite_id">,
  status: number,
  body: unknown,
) {
  const name = `get-test-suite-run-${run.id}`;
  fetchMock.removeRoute(name);
  fetchMock.get(
    `path:/api/ee/test-suite/${run.suite_id}/runs/${run.id}`,
    { status, body },
    { name },
  );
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

export function setupCreateTestSuiteEndpoint(
  suite: TestSuite,
  body?: CreateTestSuiteRequest,
) {
  fetchMock.post("path:/api/ee/test-suite", suite, { body });
}

export function setupCreateTestSuiteEndpointError(
  status: number,
  body: unknown,
) {
  fetchMock.post("path:/api/ee/test-suite", { status, body });
}

export function setupUpdateTestSuiteEndpoint(
  suite: TestSuite,
  body?: Omit<UpdateTestSuiteRequest, "id">,
) {
  fetchMock.put(`path:/api/ee/test-suite/${suite.id}`, suite, { body });
}

export function setupUpdateTestSuiteEndpointError(
  suiteId: TestSuiteId,
  status: number,
  body: unknown,
) {
  fetchMock.put(`path:/api/ee/test-suite/${suiteId}`, { status, body });
}

export function setupDeleteTestSuiteEndpoint(suiteId: TestSuiteId) {
  fetchMock.delete(`path:/api/ee/test-suite/${suiteId}`, { status: 204 });
}

export function setupDeleteTestSuiteEndpointError(
  suiteId: TestSuiteId,
  status: number,
  body: unknown,
) {
  fetchMock.delete(`path:/api/ee/test-suite/${suiteId}`, { status, body });
}
