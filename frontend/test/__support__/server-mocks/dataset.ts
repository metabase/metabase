import fetchMock, { type UserRouteConfig } from "fetch-mock";

import type {
  CardQueryMetadata,
  Dataset,
  FieldValue,
  NativeDatasetResponse,
  ParameterValues,
} from "metabase-types/api";
import type { MockDatasetOpts } from "metabase-types/api/mocks";
import { createMockDataset } from "metabase-types/api/mocks";
import { isObject } from "metabase-types/guards";

import type { MockResponse } from "./types";

export function setupAdhocQueryEndpoint(
  response: MockResponse<Dataset | Response>,
  options?: UserRouteConfig,
) {
  fetchMock.post("path:/api/dataset", response, options);
}

export function setupAdhocPivotQueryEndpoint(
  response: MockResponse<Dataset | Response>,
) {
  fetchMock.post("path:/api/dataset/pivot", response, {
    name: "dataset-pivot-post",
  });
}

export function setupAdhocQueryMetadataEndpoint(
  metadata: MockResponse<CardQueryMetadata>,
) {
  fetchMock.post(`path:/api/dataset/query_metadata`, metadata, {
    name: "dataset-query-metadata",
  });
}

export function setupParameterValuesEndpoints(
  response: MockResponse<ParameterValues>,
) {
  fetchMock.post("path:/api/dataset/parameter/values", response);
}

export function setupErrorParameterValuesEndpoints() {
  fetchMock.post("path:/api/dataset/parameter/values", 500);
}

export function setupParameterSearchValuesEndpoint(
  query: string,
  response: ParameterValues,
) {
  fetchMock.post({
    url: `path:/api/dataset/parameter/search/${encodeURIComponent(query)}`,
    response,
    name: `dataset-parameter-search-${query}`,
  });
}

export function setupCardDataset(
  args: {
    dataset?: MockDatasetOpts;
    status?: number;
  } = {},
) {
  const { dataset, status = 200 } = args;

  fetchMock.post(
    "path:/api/dataset",
    new Response(JSON.stringify(createMockDataset(dataset)), {
      status,
      headers: { "Content-Type": "application/json" },
    }),
    {
      name: "dataset-post",
    },
  );
}

export function setupNativeDatasetEndpoint(
  response: NativeDatasetResponse = { query: "SELECT 1", params: null },
) {
  fetchMock.post("path:/api/dataset/native", response);
}

/**
 * Like the real API, returns the remapped value for a known value, and the value alone otherwise.
 */
export function setupParameterRemappingEndpoint(remappings: FieldValue[]) {
  fetchMock.post("path:/api/dataset/parameter/remapping", (call) => {
    const body: unknown = JSON.parse(String(call.options.body));
    const value = isObject(body) ? body.value : undefined;
    return (
      remappings.find(([remappedValue]) => remappedValue === value) ?? [value]
    );
  });
}
