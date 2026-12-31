import fetchMock, { type CallLog, type UserRouteConfig } from "fetch-mock";

import type {
  CardQueryMetadata,
  Dataset,
  FieldId,
  FieldValue,
  NativeDatasetResponse,
  ParameterId,
  ParameterValues,
  TableExportFormat,
} from "metabase-types/api";
import type { MockDatasetOpts } from "metabase-types/api/mocks";
import { createMockDataset } from "metabase-types/api/mocks";
import { isObject, isUnknownArray } from "metabase-types/guards";

import type { MockResponse } from "./types";
import { parseRequestBody } from "./util";

export function setupAdhocQueryEndpoint(
  response: MockResponse<Dataset | Response>,
  options?: UserRouteConfig,
) {
  fetchMock.post("path:/api/dataset", response, options);
}

export function setupAdhocStatsQueryEndpoint(
  response: MockResponse<Dataset | Response>,
  options?: UserRouteConfig,
) {
  fetchMock.post("path:/api/dataset/stats", response, options);
}

export function setupAdhocPivotQueryEndpoint(
  response: MockResponse<Dataset | Response>,
) {
  fetchMock.post("path:/api/dataset/pivot", response, {
    name: "dataset-pivot-post",
  });
}

export function setupAdhocQueryDownloadEndpoint(
  type: TableExportFormat,
  response: MockResponse<Record<string, never> | Response | number> = {},
) {
  fetchMock.post(`path:/api/dataset/${type}`, response);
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
  fetchMock.removeRoute("dataset-post");
  fetchMock.post(
    "path:/api/dataset",
    (call) => getDataset(String(call.options.body)),
    { name: "dataset-post" },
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
    const body = parseRequestBody(call);
    const value = isObject(body) ? body.value : undefined;
    return (
      remappings.find(([remappedValue]) => remappedValue === value) ?? [value]
    );
  });
}

/** The first-stage filters of an ad-hoc query request body. */
export function getFirstStageFilters(query: unknown): unknown[] {
  if (
    !isObject(query) ||
    !("stages" in query) ||
    !isUnknownArray(query.stages)
  ) {
    return [];
  }

  const [stage] = query.stages;
  if (
    !isObject(stage) ||
    !("filters" in stage) ||
    !isUnknownArray(stage.filters)
  ) {
    return [];
  }

  return stage.filters;
}

/** Parses an ad-hoc dataset CallLog body as unknown and returns its first-stage filters. */
export function getCallFirstStageFilters(call: CallLog): unknown[] {
  const query: unknown = JSON.parse(String(call.options.body));
  return getFirstStageFilters(query);
}
