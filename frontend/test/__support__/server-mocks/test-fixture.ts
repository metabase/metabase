import fetchMock from "fetch-mock";

import type { TestFixture, TestFixtureId } from "metabase-types/api";

export function setupListTestFixturesEndpoint(fixtures: TestFixture[]) {
  fetchMock.get("path:/api/ee/test-fixture", fixtures);
}

export function setupListTestFixturesEndpointError(status: number) {
  fetchMock.get("path:/api/ee/test-fixture", { status });
}

export function setupGetTestFixtureEndpoint(fixture: TestFixture) {
  fetchMock.get(`path:/api/ee/test-fixture/${fixture.id}`, fixture);
}

export function setupGetTestFixtureEndpointError(
  fixtureId: TestFixtureId,
  status: number,
  body: string,
) {
  fetchMock.get(`path:/api/ee/test-fixture/${fixtureId}`, { status, body });
}
