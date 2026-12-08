import fetchMock from "fetch-mock";

import type { TestFixture } from "metabase-types/api";

export function setupListTestFixturesEndpoint(fixtures: TestFixture[]) {
  fetchMock.get("path:/api/ee/test-fixture", fixtures);
}

export function setupListTestFixturesEndpointError(status: number) {
  fetchMock.get("path:/api/ee/test-fixture", { status });
}
