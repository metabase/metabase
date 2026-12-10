import fetchMock from "fetch-mock";

import type {
  DataTestId,
  DataTestType,
  RunTransformTestResponse,
} from "metabase-types/api";

type ResponseOpts = {
  delay?: number;
};

type GetResponseOpts = ResponseOpts & {
  repeat?: number;
};

type ErrorResponse = {
  status: number;
  body: unknown;
};

type MockDataTest = {
  id: DataTestId;
};

function getTestsPath(testType: DataTestType) {
  return `path:/api/ee/${testType}-test`;
}

export function setupListDataTestsEndpoint(
  testType: DataTestType,
  tests: readonly MockDataTest[],
  { delay }: ResponseOpts = {},
) {
  fetchMock.get(getTestsPath(testType), tests, { delay });
}

export function setupListDataTestsEndpointError(
  testType: DataTestType,
  message: string,
) {
  fetchMock.get(getTestsPath(testType), { status: 500, body: message });
}

export function setupGetDataTestEndpoint(
  testType: DataTestType,
  test: MockDataTest,
  { delay, repeat }: GetResponseOpts = {},
) {
  fetchMock.get(`${getTestsPath(testType)}/${test.id}`, test, {
    delay,
    repeat,
  });
}

export function setupGetDataTestEndpointWithResponse<T extends MockDataTest>(
  testType: DataTestType,
  testId: DataTestId,
  getTest: () => T,
) {
  fetchMock.get(`${getTestsPath(testType)}/${testId}`, () => getTest());
}

export function setupGetDataTestEndpointError(
  testType: DataTestType,
  testId: DataTestId,
  { status, body }: ErrorResponse,
) {
  fetchMock.get(`${getTestsPath(testType)}/${testId}`, { status, body });
}

export function setupRunDataTestEndpoint(
  testType: DataTestType,
  testId: DataTestId,
  response: RunTransformTestResponse,
) {
  fetchMock.post(`${getTestsPath(testType)}/${testId}/run`, {
    body: response,
  });
}

export function setupRunDataTestEndpointError(
  testType: DataTestType,
  testId: DataTestId,
  { status, body }: ErrorResponse,
) {
  fetchMock.post(`${getTestsPath(testType)}/${testId}/run`, { status, body });
}

export function setupCreateDataTestEndpoint(
  testType: DataTestType,
  test: MockDataTest,
) {
  fetchMock.post(getTestsPath(testType), test);
}

export function setupCreateDataTestEndpointError(
  testType: DataTestType,
  { status, body }: ErrorResponse,
) {
  fetchMock.post(getTestsPath(testType), { status, body });
}

export function setupUpdateDataTestEndpoint(
  testType: DataTestType,
  test: MockDataTest,
) {
  fetchMock.put(`${getTestsPath(testType)}/${test.id}`, test);
}

export function setupUpdateDataTestEndpointError(
  testType: DataTestType,
  testId: DataTestId,
  { status, body }: ErrorResponse,
) {
  fetchMock.put(`${getTestsPath(testType)}/${testId}`, { status, body });
}

export function setupDeleteDataTestEndpoint(
  testType: DataTestType,
  testId: DataTestId,
) {
  fetchMock.delete(`${getTestsPath(testType)}/${testId}`, 204);
}

export function setupDeleteDataTestEndpointError(
  testType: DataTestType,
  testId: DataTestId,
  { status, body }: ErrorResponse,
) {
  fetchMock.delete(`${getTestsPath(testType)}/${testId}`, { status, body });
}
