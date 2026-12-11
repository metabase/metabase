import fetchMock from "fetch-mock";

import type {
  DataTestRunDetail,
  DataTestRunId,
  ListDataTestRunsResponse,
} from "metabase-types/api";

import type { MockResponse } from "./types";

export function setupListDataTestRunsEndpoint(
  response: ListDataTestRunsResponse,
) {
  fetchMock.get("path:/api/ee/data-test-run", response);
}

function getDataTestRunRouteName(runId: DataTestRunId) {
  return `get-data-test-run-${runId}`;
}

export function setupGetDataTestRunEndpoint(
  run: DataTestRunDetail,
  response: MockResponse<DataTestRunDetail> = run,
  { delay }: { delay?: number } = {},
) {
  const name = getDataTestRunRouteName(run.id);
  fetchMock.removeRoute(name);
  fetchMock.get(`path:/api/ee/data-test-run/${run.id}`, response, {
    name,
    ...(delay != null ? { delay } : {}),
  });
}

export function setupGetDataTestRunEndpointWithError(
  runId: DataTestRunId,
  { status, body }: { status: number; body?: unknown },
) {
  const name = getDataTestRunRouteName(runId);
  fetchMock.removeRoute(name);
  fetchMock.get(
    `path:/api/ee/data-test-run/${runId}`,
    { status, body },
    { name },
  );
}
