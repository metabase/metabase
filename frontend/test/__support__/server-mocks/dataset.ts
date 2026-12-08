import fetchMock, { type UserRouteConfig } from "fetch-mock";

import type {
  CardQueryMetadata,
  Dataset,
  FieldId,
  FieldValue,
  NativeDatasetResponse,
  ParameterId,
  ParameterValues,
} from "metabase-types/api";
import type { MockDatasetOpts } from "metabase-types/api/mocks";
import { createMockDataset } from "metabase-types/api/mocks";
import { isObject } from "metabase-types/guards";

import type { MockResponse } from "./types";
import { parseRequestBody } from "./util";

/**
 * Answers `POST /api/dataset` with `response`. A status code, or a status with
 * a body, makes the request fail.
 */
export function setupAdhocQueryEndpoint(
  response: MockResponse<
    Dataset | Response | number | { status: number; body: unknown }
  >,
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

/**
 * Answers the ad-hoc parameter values, search and remapping requests the way
 * the backend reads the values of `fieldId`. A request for another field, or
 * for a parameter that is not in `parameterIds`, gets no values, and its
 * remapping returns the value alone.
 */
export function setupFieldParameterValuesEndpoints({
  fieldId,
  parameterIds,
  values,
}: {
  fieldId: FieldId;
  parameterIds: ParameterId[];
  values: FieldValue[];
}) {
  const isRequestForField = (body: unknown) => {
    if (!isObject(body)) {
      return false;
    }
    const parameterId = isObject(body.parameter)
      ? body.parameter.id
      : undefined;
    return (
      parameterIds.some((id) => id === parameterId) &&
      Array.isArray(body.field_ids) &&
      body.field_ids.length === 1 &&
      body.field_ids[0] === fieldId
    );
  };
  fetchMock.post("path:/api/dataset/parameter/values", (call) => ({
    values: isRequestForField(parseRequestBody(call)) ? values : [],
    has_more_values: false,
  }));
  fetchMock.post("express:/api/dataset/parameter/search/:query", (call) => {
    const query = decodeURIComponent(
      call.expressParams?.query ?? "",
    ).toLowerCase();
    return {
      values: isRequestForField(parseRequestBody(call))
        ? values.filter((row) =>
            row.some((value) => String(value).toLowerCase().includes(query)),
          )
        : [],
      has_more_values: false,
    };
  });
  fetchMock.post("path:/api/dataset/parameter/remapping", (call) => {
    const body = parseRequestBody(call);
    const value = isObject(body) ? body.value : undefined;
    const remapping = isRequestForField(body)
      ? values.find(([rowValue]) => String(rowValue) === String(value))
      : undefined;
    return remapping ?? [value];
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

/**
 * Replaces the route of `setupCardDataset`. `getDataset` gets the JSON text of
 * the request body and returns the dataset to answer with.
 */
export function setupCardDatasetResponse(
  getDataset: (requestBody: string) => Dataset,
) {
  replaceCardDatasetEndpoint((call) => getDataset(String(call.options.body)));
}

/**
 * Replaces the route of `setupCardDataset` with `response`. A function gets
 * each request, so it can answer from the request body or return a promise
 * that the test resolves later.
 */
export function replaceCardDatasetEndpoint(
  response: MockResponse<Dataset | Response>,
) {
  fetchMock.removeRoute("dataset-post");
  fetchMock.post("path:/api/dataset", response, { name: "dataset-post" });
}

/** Answers `POST /api/dataset/:format`, the ad-hoc results download. */
export function setupAdhocQueryDownloadEndpoint(format: string) {
  fetchMock.post(`path:/api/dataset/${format}`, {});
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
    const body = parseRequestBody(call);
    const value = isObject(body) ? body.value : undefined;
    return (
      remappings.find(([remappedValue]) => remappedValue === value) ?? [value]
    );
  });
}
