import fetchMock from "fetch-mock";

import type {
  CreateTestFixtureRequest,
  TestFixture,
  TestFixtureId,
  TestFixtureTests,
  UpdateTestFixtureRequest,
} from "metabase-types/api";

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

export function setupListTestFixtureTestsEndpoint(
  fixtureId: TestFixtureId,
  tests: TestFixtureTests,
) {
  fetchMock.get(`path:/api/ee/test-fixture/${fixtureId}/tests`, tests);
}

export function setupListTestFixtureTestsEndpointError(
  fixtureId: TestFixtureId,
  status: number,
) {
  fetchMock.get(`path:/api/ee/test-fixture/${fixtureId}/tests`, { status });
}

export function setupCreateTestFixtureEndpoint(
  body: CreateTestFixtureRequest,
  fixture: TestFixture,
) {
  fetchMock.post("path:/api/ee/test-fixture", fixture, {
    name: "create-test-fixture",
    body,
  });
}

export function setupCreateTestFixtureEndpointError(message: string) {
  fetchMock.post("path:/api/ee/test-fixture", {
    status: 400,
    body: { message },
  });
}

export function setupUpdateTestFixtureEndpoint(
  { id, ...body }: UpdateTestFixtureRequest,
  fixture: TestFixture,
) {
  fetchMock.put(`path:/api/ee/test-fixture/${id}`, fixture, {
    name: "update-test-fixture",
    body,
  });
}

export function setupUpdateTestFixtureEndpointError(
  fixtureId: TestFixtureId,
  message: string,
  { respondAfter }: { respondAfter?: Promise<void> } = {},
) {
  fetchMock.put(`path:/api/ee/test-fixture/${fixtureId}`, async () => {
    await respondAfter;
    return { status: 400, body: { message } };
  });
}

export function setupDeleteTestFixtureEndpoint(fixtureId: TestFixtureId) {
  fetchMock.delete(`path:/api/ee/test-fixture/${fixtureId}`, 204, {
    name: "delete-test-fixture",
  });
}

export function setupDeleteTestFixtureEndpointError(
  fixtureId: TestFixtureId,
  message: string,
) {
  fetchMock.delete(`path:/api/ee/test-fixture/${fixtureId}`, {
    status: 400,
    body: { message },
  });
}
